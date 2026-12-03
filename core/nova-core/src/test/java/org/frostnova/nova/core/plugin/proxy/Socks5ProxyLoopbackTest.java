package org.frostnova.nova.core.plugin.proxy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.frostnova.nova.core.alert.LoopbackPort;
import org.frostnova.nova.core.properties.LogProperties;
import org.frostnova.nova.core.util.HttpUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.ResourceAccessException;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.frostnova.nova.core.plugin.proxy.Socks5ConnectException.Stage.*;
import static org.junit.jupiter.api.Assertions.*;

class Socks5ProxyLoopbackTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final String DOMAIN = "Remote-Only.invalid";
    private static final String REMOTE = "http://" + DOMAIN + ":8088";
    private static final String PASSWORD = "test-proxy-password";
    private final ConcurrentLinkedQueue<HttpExchange> requests = new ConcurrentLinkedQueue<>();
    private final CountDownLatch releaseResponse = new CountDownLatch(1);
    private HttpServer origin;

    @BeforeEach
    void startOrigin() throws IOException {
        LoopbackPort.assumeAllowed();
        origin = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin.createContext("/", this::respond);
        origin.start();
    }

    private void respond(HttpExchange exchange) throws IOException {
        requests.add(exchange);
        try (exchange) {
            exchange.getResponseHeaders().add("Set-Cookie", "stored=forbidden; Path=/");
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/redirect")) {
                exchange.getResponseHeaders().set("Location", "/gzip");
                exchange.sendResponseHeaders(302, -1);
                return;
            }
            if (path.equals("/slow")) {
                try {
                    releaseResponse.await(15, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            byte[] body = "proxied".getBytes(UTF_8);
            if (path.equals("/gzip") || path.equals("/deflate")) {
                String encoding = path.substring(1);
                body = Socks5RestTemplateTest.compressed(encoding);
                exchange.getResponseHeaders().set("Content-Encoding", encoding);
            }
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    @AfterEach
    void stopOrigin() {
        releaseResponse.countDown();
        if (origin != null) origin.stop(0);
    }

    @Test
    void noAuthSendsOriginalDomainAndCallerHeaders() throws Exception {
        try (var proxy = proxy(Map.of(), 0); var template = template(proxy.port(), null, null)) {
            var http = new HttpUtil(null, template, new LogProperties());
            assertEquals("proxied", http.get(REMOTE + "/plain", Map.of(
                    "Cookie", "caller=value", "Referer", "https://example.invalid/page", "User-Agent", "test-agent")));
            assertEquals("proxied", http.get(REMOTE + "/redirect"));
            assertEquals("proxied", http.get(REMOTE + "/deflate"));

            assertFalse(proxy.targets.isEmpty());
            assertTrue(proxy.greetings.stream().allMatch(List.of(0)::equals));
            var expected = new FakeSocks5Proxy.Target(3, DOMAIN, 8088);
            assertTrue(proxy.targets.stream().allMatch(expected::equals));
            assertTrue(proxy.users.isEmpty());
            var seen = List.copyOf(requests);
            assertEquals(4, seen.size());
            var first = seen.get(0).getRequestHeaders();
            assertEquals(List.of("caller=value"), first.get(HttpHeaders.COOKIE));
            assertEquals(List.of("test-agent"), first.get(HttpHeaders.USER_AGENT));
            assertEquals(List.of("https://example.invalid/page"), first.get(HttpHeaders.REFERER));
            for (var request : seen) assertEquals("HTTP/1.1", request.getProtocol());
            assertNull(seen.get(1).getRequestHeaders().get(HttpHeaders.COOKIE));
            assertNull(seen.get(1).getRequestHeaders().get(HttpHeaders.USER_AGENT));

            assertArrayEquals("proxied".getBytes(UTF_8), http.getBytes(REMOTE, Map.of(), TIMEOUT.plusSeconds(1)));
            assertEquals(5, requests.size());
        }
    }

    @Test
    void clientsAtSameProxyUseSeparateAccountsAndPools() throws Exception {
        try (var proxy = proxy(Map.of("alice", PASSWORD, "乙", " 测试 "), 0);
             var first = template(proxy.port(), "alice", PASSWORD);
             var second = template(proxy.port(), "乙", " 测试 ")) {
            assertEquals("proxied", first.getForObject(REMOTE, String.class));
            assertEquals("proxied", second.getForObject(REMOTE, String.class));
            assertEquals(List.of(List.of(2), List.of(2)), List.copyOf(proxy.greetings));
            assertEquals(List.of("alice", "乙"), List.copyOf(proxy.users));
            assertEquals(2, proxy.targets.size());
        }
    }

    @Test
    void refusedCredentialsFailBeforeConnect() throws Exception {
        try (var proxy = proxy(Map.of("alice", "different"), 0);
             var template = template(proxy.port(), "alice", PASSWORD)) {
            assertFailure(template, PROXY_AUTHENTICATION, "authentication");
            assertEquals(List.of("alice"), List.copyOf(proxy.users));
            assertTrue(proxy.targets.isEmpty());
        }
    }

    @Test
    void unreachableTargetDoesNotFallBackToDirect() throws Exception {
        try (var proxy = proxy(Map.of(), 4); var template = template(proxy.port(), null, null)) {
            assertFailure(template, TARGET_CONNECT, "host unreachable");
            assertEquals(1, proxy.targets.size());
        }
    }

    @Test
    void refusedProxyDoesNotFallBackToDirect() throws Exception {
        LoopbackPort.assumePortOneRefused();
        try (var template = template(1, "alice", PASSWORD)) {
            assertFailure(template, PROXY_CONNECT, "connect to SOCKS5 proxy");
        }
    }

    private void assertFailure(Socks5RestTemplate template, Socks5ConnectException.Stage stage, String detail) {
        // 直连一定能到这个服务，即使代理失败也必须保持零个请求。
        String reachable = "http://127.0.0.1:" + origin.getAddress().getPort();
        var failure = assertThrows(ResourceAccessException.class, () -> template.getForObject(reachable, String.class));
        assertEquals(stage, assertInstanceOf(Socks5ConnectException.class, failure.getCause()).getStage());
        assertTrue(failure.getMessage().contains(detail), failure::getMessage);
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            assertFalse(cause.toString().contains(PASSWORD));
        }
        assertTrue(requests.isEmpty());
    }

    @Test
    void readDeadlineExpiresWhileOriginIsSilent() throws Exception {
        try (var proxy = proxy(Map.of(), 0); var template = Socks5RestTemplate.buildProxyTemplate(
                new Socks5ProxySettings("127.0.0.1", proxy.port(), null, null), TIMEOUT, Duration.ofSeconds(2))) {
            assertThrows(ResourceAccessException.class, () -> template.getForObject(REMOTE + "/slow", String.class));
            assertEquals(1, requests.size());
        } finally {
            releaseResponse.countDown();
        }
    }

    private FakeSocks5Proxy proxy(Map<String, String> accounts, int reply) throws IOException {
        return new FakeSocks5Proxy(origin.getAddress(), accounts, reply);
    }

    private Socks5RestTemplate template(int port, String user, String password) {
        return Socks5RestTemplate.buildProxyTemplate(new Socks5ProxySettings("127.0.0.1", port, user, password),
                TIMEOUT, TIMEOUT);
    }
}
