package org.frostnova.nova.core.config;

import org.eclipse.jetty.io.ByteArrayEndPoint;
import org.eclipse.jetty.io.Transport;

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
class MemorySocks5Peer extends ByteArrayEndPoint implements Transport {
    final ConcurrentLinkedQueue<String> lookups = new ConcurrentLinkedQueue<>();

    void install(Socks5HttpClient client) {
        // 这个端点代表一条 TCP 连接。上一条响应归还连接池后，下一跳才可在同一条上发送。
        client.setMaxConnectionsPerDestination(1);
        client.setSocketAddressResolver((host, port, context, promise) -> {
            lookups.add(host + ":" + port);
            context.put(Transport.CONTEXT_KEY, this);
            promise.succeeded(List.of(InetSocketAddress.createUnresolved(host, port)));
        });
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

    byte[] frame() throws InterruptedException {
        ByteBuffer output = waitForOutput(6, TimeUnit.SECONDS);
        assertNotNull(output, "expected client output");
        assertTrue(output.hasRemaining(), "connection closed before expected client output");
        byte[] bytes = new byte[output.remaining()];
        output.get(bytes);
        return bytes;
    }

    void reply(byte... bytes) {
        addInput(ByteBuffer.wrap(bytes));
    }

    String httpRequest(String body) throws InterruptedException {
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

    static void greeting(MemorySocks5Peer peer) throws InterruptedException {
        assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
        peer.reply((byte) 5, (byte) 0);
    }

    static void tunnel(MemorySocks5Peer peer, URI uri) throws InterruptedException {
        greeting(peer);
        int defaultPort = ("wss".equals(uri.getScheme()) || "https".equals(uri.getScheme())) ? 443 : 80;
        peer.assertDomain(uri.getHost(), uri.getPort() < 0 ? defaultPort : uri.getPort());
        peer.connectReply(0);
    }

    void connectReply(int status) {
        reply((byte) 5, (byte) status, (byte) 0, (byte) 1, (byte) 127, (byte) 0, (byte) 0, (byte) 1,
                (byte) 0, (byte) 0);
    }

    void assertDomain(String expectedHost, int expectedPort) throws InterruptedException {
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
