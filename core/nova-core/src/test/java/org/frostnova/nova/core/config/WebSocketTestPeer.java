package org.frostnova.nova.core.config;

import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

final class WebSocketTestPeer extends MemorySocks5Peer {
    static final String DOMAIN = "Remote-Only.invalid";
    static final URI URI_WS = URI.create("ws://" + DOMAIN + "/gateway?a=b%2Fc");
    static final Socks5ProxySettings PROXY = new Socks5ProxySettings("proxy.invalid", 1080, null, null);
    static final Duration TIMEOUT = Duration.ofSeconds(12);

    final CompletableFuture<Void> disconnected = new CompletableFuture<>();

    @Override
    public void onClose(Throwable cause) {
        super.onClose(cause);
        // TCP 端点由 selector 向当前协议连接转发物理断开事件。
        if (getConnection() != null) getConnection().onClose(cause);
        disconnected.complete(null);
    }

    static class Handler extends AbstractWebSocketHandler {
        volatile WebSocketSession established;
        final LinkedBlockingQueue<WebSocketMessage<?>> messages = new LinkedBlockingQueue<>();
        final CompletableFuture<CloseStatus> closed = new CompletableFuture<>();

        @Override
        public void afterConnectionEstablished(WebSocketSession session) {
            established = session;
        }

        @Override
        public void handleMessage(WebSocketSession session, WebSocketMessage<?> message) {
            messages.add(message);
        }

        @Override
        public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
            closed.complete(status);
        }

        WebSocketMessage<?> message() throws InterruptedException {
            var message = messages.poll(6, SECONDS);
            assertNotNull(message, "missing message");
            assertTrue(message.isLast(), "handler received a fragment");
            return message;
        }
    }

    static void greeting(MemorySocks5Peer peer) throws InterruptedException {
        assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
        peer.reply((byte) 5, (byte) 0);
    }

    static void tunnel(MemorySocks5Peer peer, URI uri) throws InterruptedException {
        greeting(peer);
        int defaultPort = "wss".equals(uri.getScheme()) ? 443 : 80;
        peer.assertDomain(uri.getHost(), uri.getPort() < 0 ? defaultPort : uri.getPort());
        peer.connectReply(0);
    }

    static void assertIpTarget(MemorySocks5Peer peer, String literal, int port) throws Exception {
        byte[] address = InetAddress.getByName(literal).getAddress();
        if (literal.startsWith("[") && address.length == 4) {
            address = ByteBuffer.allocate(16).putLong(0).putInt(0xffff).put(address).array();
        }
        var expected = ByteBuffer.allocate(6 + address.length);
        int family = address.length == 4 ? 1 : 4;
        expected.put(new byte[]{5, 1, 0, (byte) family}).put(address).putShort((short) port);
        assertArrayEquals(expected.array(), peer.frame());
    }

    static String switchingProtocols(String request) throws Exception {
        String key = request.lines().filter(line -> line.regionMatches(true, 0, "Sec-WebSocket-Key:", 0, 18))
                .findFirst().orElseThrow().substring(18).trim();
        byte[] hash = MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(US_ASCII));
        return "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + Base64.getEncoder().encodeToString(hash) + "\r\n\r\n";
    }

    static String failure(CompletableFuture<?> future) {
        var error = assertThrows(ExecutionException.class, () -> future.get(8, SECONDS));
        var stack = new StringWriter();
        error.printStackTrace(new PrintWriter(stack));
        return stack.toString();
    }

    static String readHeaders(InputStream input) throws IOException {
        var reader = new BufferedReader(new InputStreamReader(input, US_ASCII));
        var request = new StringBuilder();
        for (String line; (line = reader.readLine()) != null && !line.isEmpty();) {
            request.append(line).append("\r\n");
        }
        return request.toString();
    }
}
