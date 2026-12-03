package org.frostnova.nova.core.plugin.proxy;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.ResourceAccessException;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.frostnova.nova.core.plugin.proxy.WebSocketTestPeer.*;
import static org.junit.jupiter.api.Assertions.*;

class Socks5WebSocketTlsTest {
    private static KeyStore trust;
    private static SSLContext server;
    private final WebSocketTestPeer peer = new WebSocketTestPeer();
    private final Socks5HttpClient http = new Socks5HttpClient(PROXY);
    private final Handler handler = new Handler();

    @BeforeAll
    static void serverCertificate(@TempDir Path dir) throws Exception {
        String passphrase = "test-keystore";
        var store = dir.resolve("server.p12");
        var keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
        var process = new ProcessBuilder(keytool, "-genkeypair", "-noprompt", "-alias", "gateway",
                "-keyalg", "EC", "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", passphrase,
                "-dname", "CN=" + DOMAIN, "-ext", "SAN=dns:" + DOMAIN + ",ip:2001:db8::9,ip:192.0.2.17",
                "-validity", "2").inheritIO().start();
        assertTrue(process.waitFor(30, SECONDS));
        assertEquals(0, process.exitValue());
        var keys = KeyStore.getInstance(store.toFile(), passphrase.toCharArray());
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys, passphrase.toCharArray());
        server = SSLContext.getInstance("TLS");
        server.init(managers.getKeyManagers(), null, null);
        trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("gateway", keys.getCertificate("gateway"));
    }

    private Socks5WebSocketClient client() throws Exception {
        peer.install(http);
        return new Socks5WebSocketClient(http, TIMEOUT, Socks5WebSocketClient.DEFAULT_MAX_MESSAGE_BYTES);
    }

    @ParameterizedTest
    @ValueSource(strings = {DOMAIN, "[2001:db8::9]", "[::ffff:192.0.2.17]"})
    @DisplayName("证书匹配目标域名或 IP 时可在代理隧道内完成加密升级")
    void trustedCertificateForTargetAllowsEncryptedUpgrade(String host) throws Exception {
        try (var client = client()) {
            http.getSslContextFactory().reload(ssl -> ssl.setTrustStore(trust));
            var uri = URI.create("wss://" + host + "/gateway");
            var opening = client.execute(handler, null, uri);
            if (host.startsWith("[")) {
                greeting(peer);
                assertIpTarget(peer, host, 443);
                peer.connectReply(0);
            } else {
                tunnel(peer, uri);
            }
            try (var socket = tlsServer(peer)) {
                socket.startHandshake();
                String request = readHeaders(socket.getInputStream());
                assertTrue(request.startsWith("GET /gateway HTTP/1.1"));
                socket.getOutputStream().write(switchingProtocols(request).getBytes(US_ASCII));
                var session = opening.get(6, SECONDS);
                assertTrue(session.isOpen());
                assertEquals(1024 * 1024, session.getBinaryMessageSizeLimit());
                assertEquals(1024 * 1024, session.getTextMessageSizeLimit());
                socket.getOutputStream().write(new byte[]{(byte) 0x81, 2, 'o', 'k'});
                assertEquals("ok", handler.message().getPayload());
                socket.getOutputStream().write(new byte[]{(byte) 0x88, 2, 3, (byte) 232});
                assertEquals(1000, handler.closed.get(6, SECONDS).getCode());
            }
            assertEquals(List.of("proxy.invalid:1080"), List.copyOf(peer.lookups));
        }
    }

    @Test
    @DisplayName("默认信任库拒绝未知证书")
    void defaultTrustRejectsUnknownCertificate() throws Exception {
        try (var client = client()) {
            assertRejected(client, DOMAIN, "PKIX");
        }
    }

    @Test
    @DisplayName("证书受信任仍须匹配真实网关的主机名")
    void trustedCertificateCannotAuthenticateDifferentTarget() throws Exception {
        try (var client = client()) {
            http.getSslContextFactory().reload(ssl -> ssl.setTrustStore(trust));
            assertRejected(client, "wrong-host.invalid", "subject alternative");
        }
    }

    @Test
    @DisplayName("HTTPS 模板拒绝未知证书时能识别为消息未发送，并保留证书错误")
    void httpsTemplateReportsTlsFailureBeforePost() throws Exception {
        peer.install(http);
        try (var template = new Socks5RestTemplate(http, TIMEOUT, TIMEOUT)) {
            var uri = URI.create("https://" + DOMAIN + ":443/message");
            var opening = CompletableFuture.supplyAsync(() -> template.postForObject(uri, "message", String.class));
            tunnel(peer, uri);
            try (var socket = tlsServer(peer)) {
                assertThrows(IOException.class, socket::startHandshake);
                var failure = assertThrows(ExecutionException.class, () -> opening.get(6, SECONDS));
                assertTlsFailure(assertInstanceOf(ResourceAccessException.class, failure.getCause()).getCause());
            }
        }
    }

    private static void assertTlsFailure(Throwable failure) {
        var connect = assertInstanceOf(Socks5ConnectException.class, failure);
        assertEquals(Socks5ConnectException.Stage.TARGET_TLS, connect.getStage());
        assertFalse(connect.isTimedOut());
        assertInstanceOf(SSLHandshakeException.class, connect.getCause());
    }

    private void assertRejected(Socks5WebSocketClient client, String host, String detail) throws Exception {
        var uri = URI.create("wss://" + host + "/gateway");
        var opening = client.execute(handler, null, uri);
        tunnel(peer, uri);
        try (var socket = tlsServer(peer)) {
            assertThrows(IOException.class, socket::startHandshake);
            var failed = assertThrows(ExecutionException.class, () -> opening.get(6, SECONDS));
            assertTlsFailure(failed.getCause());
            String error = failure(opening);
            assertTrue(error.contains("SSLHandshakeException"), error);
            assertTrue(error.contains(detail), error);
            assertNull(handler.established);
        }
        assertEquals(List.of("proxy.invalid:1080"), List.copyOf(peer.lookups));
    }

    /** JSSE 的服务端直接读写隧道中的 TLS 记录。 */
    private SSLSocket tlsServer(WebSocketTestPeer peer) throws IOException {
        var socket = new Socket() {
            @Override
            public boolean isConnected() {
                return true;
            }

            @Override
            public InputStream getInputStream() {
                return new InputStream() {
                    ByteBuffer current = ByteBuffer.allocate(0);

                    @Override
                    public int read(byte[] dst, int offset, int length) throws IOException {
                        if (!current.hasRemaining()) {
                            try {
                                current = peer.waitForOutput(6, SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new InterruptedIOException();
                            }
                            if (current == null) throw new SocketTimeoutException("missing TLS record");
                            if (!current.hasRemaining()) return -1;
                        }
                        int count = Math.min(length, current.remaining());
                        current.get(dst, offset, count);
                        return count;
                    }

                    @Override
                    public int read() throws IOException {
                        byte[] one = new byte[1];
                        return read(one) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
                    }
                };
            }

            @Override
            public OutputStream getOutputStream() {
                return new OutputStream() {
                    @Override
                    public void write(byte[] source, int offset, int length) {
                        peer.reply(Arrays.copyOfRange(source, offset, offset + length));
                    }

                    @Override
                    public void write(int value) {
                        peer.reply((byte) value);
                    }
                };
            }
        };
        var tls = (SSLSocket) server.getSocketFactory().createSocket(socket, "client.invalid", 1, true);
        tls.setUseClientMode(false);
        return tls;
    }
}
