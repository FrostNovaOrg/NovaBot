package org.frostnova.nova.core.plugin.proxy;

import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.io.ByteArrayEndPoint;
import org.eclipse.jetty.io.Transport;
import org.eclipse.jetty.util.SocketAddressResolver;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

/** 只替换 DNS 和最底层的 TCP 连接。隧道、HTTP 编解码和池都使用正式客户端。 */
public class MemorySocks5Peer extends ByteArrayEndPoint implements Transport {
    final ConcurrentLinkedQueue<String> lookups = new ConcurrentLinkedQueue<>();

    public void install(HttpClient client) {
        // 这个端点代表一条 TCP 连接。上一条响应归还连接池后，下一跳才可在同一条上发送。
        client.setMaxConnectionsPerDestination(1);
        resolveWith(client, (host, port, context, promise) -> {
            lookups.add(host + ":" + port);
            context.put(Transport.CONTEXT_KEY, this);
            promise.succeeded(List.of(InetSocketAddress.createUnresolved(host, port)));
        });
    }

    /** 插件的长连接客户端构造时已启动，在两次请求之间替换解析器，保留其代理与握手配置。 */
    public static void resolveWith(HttpClient client, SocketAddressResolver resolver) {
        if (client.isStarted()) {
            ReflectionTestUtils.setField(client, null, resolver, SocketAddressResolver.class);
        } else {
            client.setSocketAddressResolver(resolver);
        }
    }

    public List<String> requestedAddresses() {
        return List.copyOf(lookups);
    }

    /** 上一次口令被拒后，下一客户端应在解析地址前失败。随后解除该账号的冷却，供恢复用例建连。 */
    public static void assertAuthenticationCooling(HttpClient client, Runnable request) {
        var peer = new MemorySocks5Peer();
        peer.install(client);
        try {
            request.run();
            assertTrue(peer.requestedAddresses().isEmpty(), "unexpected connection during authentication cooldown");
        } finally {
            var settings = ((Socks5HttpClient) client).settings;
            Socks5AuthenticationCooldown.SHARED.authenticated(new Socks5AuthenticationCooldown.Account(settings));
        }
    }

    @Override
    public void connect(SocketAddress address, Map<String, Object> context) {
        try {
            var connection = newConnection(this, context);
            setConnection(connection);
            connection.onOpen();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public byte[] frame() throws InterruptedException {
        ByteBuffer output = waitForOutput(6, TimeUnit.SECONDS);
        assertNotNull(output, "expected client output");
        assertTrue(output.hasRemaining(), "connection closed before expected client output");
        byte[] bytes = new byte[output.remaining()];
        output.get(bytes);
        return bytes;
    }

    public void reply(byte... bytes) {
        addInput(ByteBuffer.wrap(bytes));
    }

    public String httpRequest(String body) throws InterruptedException {
        StringBuilder request = new StringBuilder();
        while (!request.toString().contains("\r\n\r\n" + body)) {
            request.append(new String(frame(), US_ASCII));
        }
        return request.toString();
    }

    static void assertPossiblyDelivered(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            assertFalse(cause instanceof Socks5ConnectException, "a delivered request could be sent twice");
        }
    }

    public static void greeting(MemorySocks5Peer peer) throws InterruptedException {
        assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
        peer.reply((byte) 5, (byte) 0);
    }

    public static void tunnel(MemorySocks5Peer peer, URI uri) throws InterruptedException {
        greeting(peer);
        int defaultPort = ("wss".equals(uri.getScheme()) || "https".equals(uri.getScheme())) ? 443 : 80;
        peer.assertDomain(uri.getHost(), uri.getPort() < 0 ? defaultPort : uri.getPort());
        peer.connectReply(0);
    }

    public void connectReply(int status) {
        reply((byte) 5, (byte) status, (byte) 0, (byte) 1, (byte) 127, (byte) 0, (byte) 0, (byte) 1,
                (byte) 0, (byte) 0);
    }

    public void assertDomain(String expectedHost, int expectedPort) throws InterruptedException {
        var connect = ByteBuffer.wrap(frame());
        assertEquals(5, connect.get());
        assertEquals(1, connect.get());
        assertEquals(0, connect.get());
        assertEquals(3, connect.get());
        byte[] host = new byte[Byte.toUnsignedInt(connect.get())];
        connect.get(host);
        assertEquals(expectedHost, new String(host, US_ASCII));
        assertEquals(expectedPort, Short.toUnsignedInt(connect.getShort()));
        assertFalse(connect.hasRemaining());
    }
}
