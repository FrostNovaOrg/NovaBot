package org.frostnova.nova.core.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.eclipse.jetty.io.ByteArrayEndPoint;
import org.eclipse.jetty.io.Transport;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class Socks5ExchangeTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String PROXY = "proxy.invalid";
    private static final String DOMAIN = "Origin-For-Proxy.invalid";
    private static final String PASSWORD = "test-frame-password";
    private static final String URL = "http://" + DOMAIN + ":8088/dir/start";

    /** 只替换 DNS 和最底层的 TCP 连接；隧道、HTTP 编解码和池都使用正式客户端。 */
    private static class MemoryProxy extends ByteArrayEndPoint implements Transport {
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

        void compressedResponse(String encoding) throws IOException {
            byte[] bytes = Socks5RestTemplateTest.compressed(encoding);
            addInput("HTTP/1.1 200 OK\r\nContent-Encoding: " + encoding + "\r\nContent-Length: " + bytes.length + "\r\n\r\n");
            addInput(ByteBuffer.wrap(bytes));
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

    @Test
    void authenticatedExchangeKeepsPasswordOutOfDebugLog() throws Exception {
        Logger jetty = (Logger) LoggerFactory.getLogger("org.eclipse.jetty");
        boolean additive = jetty.isAdditive();
        Level previous = jetty.getLevel();
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        jetty.setAdditive(false);
        jetty.addAppender(logs);
        jetty.setLevel(Level.DEBUG);
        var transport = client("alice", PASSWORD);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var result = CompletableFuture.supplyAsync(() -> template.getForObject(URL, String.class));
            assertArrayEquals(new byte[]{5, 1, 2}, peer.frame());
            peer.reply((byte) 5, (byte) 2);
            var auth = ByteBuffer.wrap(peer.frame());
            assertEquals(1, auth.get());
            assertEquals("alice", readString(auth));
            assertTrue(PASSWORD.equals(readString(auth)), "wrong SOCKS5 password");
            assertFalse(auth.hasRemaining());
            peer.reply((byte) 1, (byte) 0);
            peer.assertDomain(DOMAIN, 8088);
            peer.connectReply(0);
            String request = peer.httpRequest("");
            assertTrue(request.startsWith("GET /dir/start HTTP/1.1\r\n"));
            assertFalse(request.toLowerCase(java.util.Locale.ROOT).contains("user-agent:"));
            assertTrue(request.contains("Accept-Encoding: gzip, deflate\r\n"));
            peer.compressedResponse("gzip");
            assertEquals("proxied", result.get(6, TimeUnit.SECONDS));
            assertEquals(List.of(PROXY + ":1080"), List.copyOf(peer.lookups));
        } finally {
            jetty.setLevel(previous);
            jetty.detachAppender(logs);
            jetty.setAdditive(additive);
            logs.stop();
        }
        assertTrue(logs.list.stream().anyMatch(event -> event.getLevel() == Level.DEBUG));
        var leaked = logs.list.stream().filter(event -> event.getFormattedMessage().contains(PASSWORD))
                .map(event -> event.getLoggerName() + " " + event.getMessage()).distinct().toList();
        assertTrue(leaked.isEmpty(), leaked::toString);
    }

    @Test
    void noAuthReplaysPostThroughSameTunnelAndKeepsExplicitHeaders() throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var headers = new HttpHeaders();
            headers.set(HttpHeaders.COOKIE, "caller=value");
            headers.set(HttpHeaders.USER_AGENT, "caller-agent");
            headers.set(HttpHeaders.REFERER, "https://example.invalid/");
            var request = new HttpEntity<>("body", headers);
            var result = CompletableFuture.supplyAsync(() -> template.exchange(URL, HttpMethod.POST, request, String.class));
            assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
            peer.reply((byte) 5, (byte) 0);
            peer.assertDomain(DOMAIN, 8088);
            peer.connectReply(0);
            String initial = peer.httpRequest("body");
            assertTrue(initial.startsWith("POST /dir/start HTTP/1.1"));
            peer.addInput("HTTP/1.1 307 Temporary Redirect\r\nLocation: end\r\nContent-Length: 0\r\nSet-Cookie: leaked=yes\r\n\r\n");
            String next = peer.httpRequest("body");
            assertTrue(next.startsWith("POST /dir/end HTTP/1.1"), next);
            assertTrue(next.contains("Cookie: caller=value\r\n"));
            assertTrue(next.contains("User-Agent: caller-agent\r\n"));
            assertTrue(next.contains("Referer: https://example.invalid/\r\n"));
            assertFalse(next.contains("leaked="));
            peer.compressedResponse("deflate");
            assertEquals("proxied", result.get(6, TimeUnit.SECONDS).getBody());
            assertEquals(List.of(PROXY + ":1080"), List.copyOf(peer.lookups));
        }
    }

    @Test
    void refusedProxyNamesTheFailedHop() throws Exception {
        var transport = client("alice", PASSWORD);
        var lookups = new ConcurrentLinkedQueue<String>();
        transport.setSocketAddressResolver((host, port, context, promise) -> {
            lookups.add(host);
            promise.failed(new ConnectException("refused"));
        });
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var failure = assertThrows(ResourceAccessException.class, () -> template.getForObject(URL, String.class));
            assertTrue(failure.getMessage().contains("connect to SOCKS5 proxy"));
            assertEquals(List.of(PROXY), List.copyOf(lookups));
        }
    }

    @Test
    void rejectedAccountsAtSameEndpointStayIsolated() throws Exception {
        var alice = client("alice", PASSWORD);
        var bob = client("乙", " 口令 ");
        var first = new MemoryProxy();
        var second = new MemoryProxy();
        first.install(alice);
        second.install(bob);
        try (var a = new Socks5RestTemplate(alice, TIMEOUT, TIMEOUT);
             var b = new Socks5RestTemplate(bob, TIMEOUT, TIMEOUT)) {
            var ra = CompletableFuture.supplyAsync(() -> a.getForObject(URL, String.class));
            var rb = CompletableFuture.supplyAsync(() -> b.getForObject(URL, String.class));
            rejectAccount(first, "alice", PASSWORD, ra);
            rejectAccount(second, "乙", " 口令 ", rb);
        }
    }

    private void rejectAccount(MemoryProxy peer, String user, String password, CompletableFuture<String> result)
            throws InterruptedException {
        assertArrayEquals(new byte[]{5, 1, 2}, peer.frame());
        peer.reply((byte) 5, (byte) 2);
        var auth = ByteBuffer.wrap(peer.frame());
        assertEquals(1, auth.get());
        assertEquals(user, readString(auth));
        assertTrue(password.equals(readString(auth)), "wrong SOCKS5 password");
        peer.reply((byte) 1, (byte) 1);
        var error = assertThrows(ExecutionException.class, () -> result.get(6, TimeUnit.SECONDS));
        assertTrue(error.getCause().getMessage().contains("authentication"));
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            assertFalse(cause.toString().contains(password));
        }
        assertEquals(List.of(PROXY + ":1080"), List.copyOf(peer.lookups));
    }

    @Test
    void rejectedConnectToProxyAddressAlsoRequiresTunnel() throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var result = CompletableFuture.supplyAsync(() -> template.getForObject("http://" + PROXY + ":1080", String.class));
            assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
            peer.reply((byte) 5, (byte) 0);
            peer.assertDomain(PROXY, 1080);
            peer.connectReply(4);
            var error = assertThrows(ExecutionException.class, () -> result.get(6, TimeUnit.SECONDS));
            assertTrue(error.getCause().getMessage().contains("SOCKS5 host unreachable"));
            assertEquals(List.of(PROXY + ":1080"), List.copyOf(peer.lookups));
        }
    }

    @Test
    void connectDeadlineIncludesWaitingForProxyHandshake() throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, Duration.ofSeconds(1), TIMEOUT)) {
            var result = CompletableFuture.supplyAsync(() -> template.getForObject(URL, String.class));
            assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
            var error = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
            assertTrue(error.getCause().getMessage().contains("SOCKS5"));
            assertTrue(error.getCause().getMessage().contains("timed out"));
            assertFalse(peer.isOpen());
        }
    }

    @Test
    void readDeadlineIncludesPartialResponseBody() throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, Duration.ofSeconds(2))) {
            var result = CompletableFuture.supplyAsync(() -> template.getForObject(URL, String.class));
            assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
            peer.reply((byte) 5, (byte) 0);
            peer.assertDomain(DOMAIN, 8088);
            peer.connectReply(0);
            peer.httpRequest("");
            peer.addInput("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\np");
            var error = assertThrows(ExecutionException.class, () -> result.get(6, TimeUnit.SECONDS));
            var failedRead = assertInstanceOf(org.springframework.web.client.RestClientException.class, error.getCause());
            assertInstanceOf(java.util.concurrent.TimeoutException.class, failedRead.getMostSpecificCause());
        }
    }

    @Test
    void redirectPolicyAllowsSameSchemeAndUpgrade() throws Exception {
        try (var transport = client(null, null)) {
            assertFalse(transport.isFollowRedirects(), "the template must see the original redirect response");
        }
        var http = URI.create("http://from.invalid/dir/a");
        var https = URI.create("https://from.invalid/dir/a");
        for (int status : new int[]{301, 302, 303, 307, 308}) {
            assertEquals(http.resolve("b"), ProxyRedirects.redirectTarget(http, status, "b"));
            assertEquals(https, ProxyRedirects.redirectTarget(http, status, https.toString()));
            assertEquals(https, ProxyRedirects.redirectTarget(https, status, https.toString()));
            assertNull(ProxyRedirects.redirectTarget(https, status, http.toString()));
        }
        assertNull(ProxyRedirects.redirectTarget(http, 304, https.toString()));
    }

    private static String readString(ByteBuffer buffer) {
        byte[] value = new byte[Byte.toUnsignedInt(buffer.get())];
        buffer.get(value);
        return new String(value, UTF_8);
    }

    private static Socks5HttpClient client(String user, String password) {
        return new Socks5HttpClient(new Socks5ProxySettings(PROXY, 1080, user, password));
    }
}
