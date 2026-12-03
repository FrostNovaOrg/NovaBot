package org.frostnova.nova.core.plugin.proxy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.eclipse.jetty.client.Result;
import org.eclipse.jetty.io.ClientConnector;
import org.eclipse.jetty.io.Transport;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.Promise;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;

import java.io.EOFException;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.frostnova.nova.core.plugin.proxy.MemorySocks5Peer.assertPossiblyDelivered;
import static org.frostnova.nova.core.plugin.proxy.Socks5ConnectException.Stage.*;
import static org.junit.jupiter.api.Assertions.*;

class Socks5ExchangeTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final String PROXY = "proxy.invalid";
    private static final String DOMAIN = "Origin-For-Proxy.invalid";
    private static final String PASSWORD = "test-frame-password";
    private static final String URL = "http://" + DOMAIN + ":8088/dir/start";

    private static class MemoryProxy extends MemorySocks5Peer {
        void compressedResponse(String encoding) throws IOException {
            byte[] bytes = Socks5RestTemplateTest.compressed(encoding);
            addInput("HTTP/1.1 200 OK\r\nContent-Encoding: " + encoding + "\r\nContent-Length: " + bytes.length + "\r\n\r\n");
            addInput(ByteBuffer.wrap(bytes));
        }
    }

    /** 每建一条 TCP 连接就给出一个新的内存端点，供跳到另一目标时另开隧道。 */
    private static class MemoryTunnels implements Transport {
        final java.util.concurrent.BlockingQueue<MemoryProxy> opened = new java.util.concurrent.LinkedBlockingQueue<>();

        void install(Socks5HttpClient client) {
            client.setMaxConnectionsPerDestination(1);
            client.setSocketAddressResolver((host, port, context, promise) -> {
                context.put(Transport.CONTEXT_KEY, this);
                promise.succeeded(List.of(InetSocketAddress.createUnresolved(host, port)));
            });
        }

        @Override
        public void connect(SocketAddress address, Map<String, Object> context) {
            var peer = new MemoryProxy();
            peer.connect(address, context);
            opened.add(peer);
        }

        /** 取下一条新隧道，完成免认证握手，核对 CONNECT 的目标后放行。 */
        MemoryProxy tunnelTo(String host, int port, int connectReply) throws InterruptedException {
            MemoryProxy peer = opened.poll(6, TimeUnit.SECONDS);
            assertNotNull(peer, "expected a new tunnel to " + host + ":" + port);
            assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
            peer.reply((byte) 5, (byte) 0);
            peer.assertDomain(host, port);
            peer.connectReply(connectReply);
            return peer;
        }
    }

    private static HttpHeaders callerCredentials() {
        var headers = new HttpHeaders();
        headers.set(HttpHeaders.COOKIE, "session=caller-cookie");
        headers.set(HttpHeaders.AUTHORIZATION, "Bearer caller-token");
        headers.set("X-Caller", "kept");
        return headers;
    }

    private static boolean carriesCredentials(String request) {
        String lower = request.toLowerCase(Locale.ROOT);
        return lower.contains("caller-cookie") || lower.contains("caller-token")
                || lower.contains("\r\ncookie:") || lower.contains("\r\nauthorization:");
    }

    @Test
    void uploadWithoutContentTypeOmitsHeader() throws Exception {
        assertEquals(List.of(), uploadContentTypes(null));
    }

    @Test
    void uploadWithExplicitContentTypeSendsItOnce() throws Exception {
        String contentType = "image/png; profile=Original";
        assertEquals(List.of(contentType), uploadContentTypes(contentType));
    }

    private static List<String> uploadContentTypes(String contentType) throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var uri = URI.create(URL);
            var result = CompletableFuture.supplyAsync(() -> template.execute(uri, HttpMethod.PUT, request -> {
                if (contentType != null) request.getHeaders().set(HttpHeaders.CONTENT_TYPE, contentType);
                request.getBody().write("chunk".getBytes(UTF_8));
            }, response -> response.getStatusCode().value()));
            MemorySocks5Peer.tunnel(peer, uri);
            String request = peer.httpRequest("chunk");
            peer.addInput("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
            assertEquals(200, result.get(6, TimeUnit.SECONDS));
            return request.lines().takeWhile(line -> !line.isEmpty())
                    .filter(line -> line.toLowerCase(Locale.ROOT).startsWith("content-type:"))
                    .map(line -> line.substring("Content-Type:".length()).trim())
                    .toList();
        }
    }

    /** 首跳回 302 指向 location；返回下一跳经新隧道发出的原始请求。 */
    private static String followCrossTunnelRedirect(String location, String nextHost, int nextPort) throws Exception {
        var transport = client(null, null);
        var tunnels = new MemoryTunnels();
        tunnels.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var entity = new HttpEntity<Void>(callerCredentials());
            var result = CompletableFuture.supplyAsync(() -> template.exchange(URL, HttpMethod.GET, entity, String.class));
            var first = tunnels.tunnelTo(DOMAIN, 8088, 0);
            String initial = first.httpRequest("");
            assertTrue(initial.contains("Cookie: session=caller-cookie\r\n"), initial);
            assertTrue(initial.contains("Authorization: Bearer caller-token\r\n"), initial);
            first.addInput("HTTP/1.1 302 Found\r\nLocation: " + location + "\r\nContent-Length: 0\r\n\r\n");
            var second = tunnels.tunnelTo(nextHost, nextPort, 0);
            String next = second.httpRequest("");
            second.addInput("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
            assertEquals("ok", result.get(6, TimeUnit.SECONDS).getBody());
            return next;
        }
    }

    @Test
    @DisplayName("同端口跳到别的主机时，登录 Cookie 和授权头都留在原站")
    void redirectToAnotherHostDropsCallerCredentials() throws Exception {
        String next = followCrossTunnelRedirect("http://other-site.invalid:8088/landing", "other-site.invalid", 8088);
        assertTrue(next.startsWith("GET /landing HTTP/1.1\r\n"), next);
        assertTrue(next.contains("X-Caller: kept\r\n"), next);
        assertFalse(carriesCredentials(next), next);
    }

    @Test
    void redirectToAnotherPortOnSameHostDropsCallerCredentials() throws Exception {
        String next = followCrossTunnelRedirect("http://" + DOMAIN + ":8089/landing", DOMAIN, 8089);
        assertTrue(next.startsWith("GET /landing HTTP/1.1\r\n"), next);
        assertTrue(next.contains("X-Caller: kept\r\n"), next);
        assertFalse(carriesCredentials(next), next);
    }

    @Test
    void redirectToSameOriginWithOtherHostCaseKeepsCallerCredentials() throws Exception {
        String lower = DOMAIN.toLowerCase(Locale.ROOT);
        String next = followCrossTunnelRedirect("http://" + lower + ":8088/landing", lower, 8088);
        assertTrue(next.startsWith("GET /landing HTTP/1.1\r\n"), next);
        assertTrue(next.contains("Cookie: session=caller-cookie\r\n"), next);
        assertTrue(next.contains("Authorization: Bearer caller-token\r\n"), next);
    }

    @Test
    @DisplayName("首跳携带凭据后，HTTPS 跳转不复用凭据，建连失败也不能表示首跳未发送")
    void redirectFromHttpToHttpsOnSameHostDropsCallerCredentials() throws Exception {
        var transport = client(null, null);
        var tunnels = new MemoryTunnels();
        tunnels.install(transport);
        // 下一跳在隧道里先做 TLS，线上读不到明文请求头；这里看客户端交给连接的请求。
        var queued = new ConcurrentLinkedQueue<org.eclipse.jetty.client.Request>();
        transport.getRequestListeners().addQueuedListener(queued::add);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var entity = new HttpEntity<Void>(callerCredentials());
            var result = CompletableFuture.supplyAsync(() -> template.exchange(URL, HttpMethod.GET, entity, String.class));
            var first = tunnels.tunnelTo(DOMAIN, 8088, 0);
            first.httpRequest("");
            first.addInput("HTTP/1.1 302 Found\r\nLocation: https://" + DOMAIN + ":8088/landing\r\nContent-Length: 0\r\n\r\n");
            // 拒绝第二条隧道，请求就此结束，不必完成 TLS 握手。
            tunnels.tunnelTo(DOMAIN, 8088, 4);
            var error = assertThrows(ExecutionException.class, () -> result.get(6, TimeUnit.SECONDS));
            assertTrue(error.getCause().getMessage().contains("SOCKS5 host unreachable"), error::toString);
            assertPossiblyDelivered(error);
        }
        var hops = List.copyOf(queued);
        assertEquals(2, hops.size());
        assertEquals("http", hops.get(0).getScheme());
        assertEquals("session=caller-cookie", hops.get(0).getHeaders().get(HttpHeaders.COOKIE));
        var next = hops.get(1);
        assertEquals("https", next.getScheme());
        assertEquals(DOMAIN, next.getHost());
        assertEquals(8088, next.getPort());
        assertEquals("kept", next.getHeaders().get("X-Caller"));
        assertNull(next.getHeaders().get(HttpHeaders.COOKIE));
        assertNull(next.getHeaders().get(HttpHeaders.AUTHORIZATION));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("禁止跳转的主模板和限时模板都交还首个 307，不重发带授权的 POST")
    void noRedirectReturnsFirstResponseWithoutReplayingCredentials(boolean timed) throws Exception {
        var settings = new Socks5ProxySettings(PROXY, 1080, null, null);
        try (var root = Socks5RestTemplate.buildProxyTemplate(settings, TIMEOUT, TIMEOUT, false)) {
            var template = timed ? root.withTimeout(TIMEOUT.minusSeconds(1)) : root;
            // 在公开入口建出的池上替换 TCP，子模板也要使用它自己的池。
            var peer = new MemoryProxy();
            var transport = (Socks5HttpClient) ReflectionTestUtils.getField(template, "client");
            peer.install(transport);
            var entity = new HttpEntity<>("message", callerCredentials());
            var result = CompletableFuture.supplyAsync(() -> template.exchange(URL, HttpMethod.POST, entity, String.class));
            MemorySocks5Peer.tunnel(peer, URI.create(URL));
            String request = peer.httpRequest("message");
            assertTrue(request.contains("Authorization: Bearer caller-token"));
            assertFalse(request.toLowerCase(Locale.ROOT).contains("user-agent:"));
            assertTrue(request.contains("Accept-Encoding: gzip, deflate"));
            byte[] body = Socks5RestTemplateTest.compressed("gzip");
            peer.addInput("HTTP/1.1 307 Temporary Redirect\r\nLocation: /landing\r\nX-Site: first\r\n"
                    + "Set-Cookie: stored=forbidden; Path=/\r\nContent-Encoding: gzip\r\nContent-Length: " + body.length + "\r\n\r\n");
            peer.addInput(ByteBuffer.wrap(body));
            var response = result.get(6, TimeUnit.SECONDS);
            assertEquals(307, response.getStatusCode().value());
            assertEquals(URI.create("/landing"), response.getHeaders().getLocation());
            assertEquals("first", response.getHeaders().getFirst("X-Site"));
            assertEquals("proxied", response.getBody());
            assertFalse(peer.takeOutput().hasRemaining(), "redirect replayed the caller's credentials");
            var explicit = CompletableFuture.supplyAsync(() -> template.getForObject(URL, String.class));
            String next = peer.httpRequest("");
            assertTrue(next.startsWith("GET /dir/start "));
            assertFalse(next.toLowerCase(Locale.ROOT).contains("\r\ncookie:"));
            peer.addInput("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
            assertEquals("ok", explicit.get(6, TimeUnit.SECONDS));
            assertEquals(List.of(PROXY + ":1080"), List.copyOf(peer.lookups));
        }
    }

    @Test
    void redirectLoopStopsAfterFourHopsAndReturnsLastRedirect() throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var result = CompletableFuture.supplyAsync(() -> template.exchange(URL, HttpMethod.GET, HttpEntity.EMPTY, String.class));
            assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
            peer.reply((byte) 5, (byte) 0);
            peer.assertDomain(DOMAIN, 8088);
            peer.connectReply(0);
            // 与 JDK 17 HttpClient 的 Redirect.NORMAL 相同：首个请求加 4 次跳转，第 5 个 302 原样交回。
            for (int request = 1; request <= 5; request++) {
                assertTrue(peer.httpRequest("").startsWith("GET /dir/start HTTP/1.1\r\n"), "request " + request);
                peer.addInput("HTTP/1.1 302 Found\r\nLocation: /dir/start\r\nContent-Length: 0\r\n\r\n");
            }
            var response = result.get(6, TimeUnit.SECONDS);
            assertEquals(302, response.getStatusCode().value());
            assertEquals(URI.create("/dir/start"), response.getHeaders().getLocation());
            assertEquals(0, peer.takeOutput().remaining(), "no request after the redirect limit");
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
            assertFalse(request.toLowerCase(Locale.ROOT).contains("user-agent:"));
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

    @ParameterizedTest
    @ValueSource(strings = {"dns", "refused", "timeout"})
    @DisplayName("代理解析、拨号或等待连接失败时，未发出的消息能被识别")
    void refusedProxyNamesTheFailedHop(String kind) throws Exception {
        var transport = client("alice", PASSWORD);
        var lookups = new ConcurrentLinkedQueue<String>();
        transport.setSocketAddressResolver((host, port, context, promise) -> {
            lookups.add(host);
            if (kind.equals("dns")) {
                promise.failed(new UnknownHostException(host));
                return;
            }
            context.put(Transport.CONTEXT_KEY, new Transport() {
                @Override
                public void connect(SocketAddress address, Map<String, Object> attempt) {
                    var socket = (Promise<?>) attempt.get(ClientConnector.CONNECTION_PROMISE_CONTEXT_KEY);
                    socket.failed(kind.equals("timeout") ? new SocketTimeoutException("connect timed out")
                            : new ConnectException("refused"));
                }
            });
            promise.succeeded(List.of(InetSocketAddress.createUnresolved(host, port)));
        });
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var failure = assertThrows(ResourceAccessException.class, () -> template.postForObject(URL, "message", String.class));
            var connection = assertInstanceOf(Socks5ConnectException.class, failure.getCause());
            assertEquals(PROXY_CONNECT, connection.getStage());
            assertEquals(kind.equals("timeout"), connection.isTimedOut());
            assertTrue(failure.getMessage().contains("connect to SOCKS5 proxy"));
            assertEquals(List.of(PROXY), List.copyOf(lookups));
        }
    }

    @Test
    @DisplayName("认证失败能识别为请求未发送，异常链也不暴露各自的代理口令")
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
        } finally {
            for (var transport : List.of(alice, bob)) {
                Socks5AuthenticationCooldown.SHARED.authenticated(new Socks5AuthenticationCooldown.Account(transport.settings));
            }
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
        var failure = assertInstanceOf(Socks5ConnectException.class, error.getCause().getCause());
        assertEquals(PROXY_AUTHENTICATION, failure.getStage());
        assertTrue(error.getCause().getMessage().contains("authentication"));
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            assertFalse(cause.toString().contains(password));
        }
        assertEquals(List.of(PROXY + ":1080"), List.copyOf(peer.lookups));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4, 5, 6, 7, 8, 99})
    @DisplayName("代理回绝 CONNECT 的所有状态都属于目标建连失败，目标与代理同址也不直连")
    void rejectedConnectToProxyAddressAlsoRequiresTunnel(int status) throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var result = CompletableFuture.supplyAsync(() -> template.getForObject("http://" + PROXY + ":1080", String.class));
            assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
            peer.reply((byte) 5, (byte) 0);
            peer.assertDomain(PROXY, 1080);
            peer.connectReply(status);
            var error = assertThrows(ExecutionException.class, () -> result.get(6, TimeUnit.SECONDS));
            var failure = assertInstanceOf(Socks5ConnectException.class, error.getCause().getCause());
            assertEquals(TARGET_CONNECT, failure.getStage());
            assertFalse(failure.isTimedOut(), "the status came from the proxy");
            assertEquals(List.of(PROXY + ":1080"), List.copyOf(peer.lookups));
        }
    }

    @Test
    @DisplayName("代理不回协商结果耗尽连接限时时，请求可以按未发送处理")
    void connectDeadlineIncludesWaitingForProxyHandshake() throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, Duration.ofSeconds(1), TIMEOUT)) {
            var result = CompletableFuture.supplyAsync(() -> template.getForObject(URL, String.class));
            assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
            var error = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
            assertTrue(error.getCause().getMessage().contains("SOCKS5"));
            var failure = assertInstanceOf(Socks5ConnectException.class, error.getCause().getCause());
            assertEquals(PROXY_AUTHENTICATION, failure.getStage());
            assertTrue(failure.isTimedOut());
            assertTrue(error.getCause().getMessage().contains("timed out"));
            assertFalse(peer.isOpen());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("底层错误或附带的诊断含有代理口令时，打印异常也不会泄露口令")
    void proxyPasswordStaysOutOfNestedFailures(boolean suppressed) throws Exception {
        var transport = client("alice", PASSWORD);
        transport.setSocketAddressResolver((host, port, context, promise) -> {
            var detail = new IOException("resolver failed");
            if (suppressed) detail.addSuppressed(new IOException(PASSWORD));
            else detail.initCause(new IOException(PASSWORD));
            promise.failed(new IOException("proxy lookup failed", detail));
        });
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var error = assertThrows(ResourceAccessException.class, () -> template.getForObject(URL, String.class));
            var trace = new StringWriter();
            error.printStackTrace(new PrintWriter(trace));
            assertFalse(trace.toString().contains(PASSWORD), "proxy password in exception chain");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {255, 0})
    @DisplayName("代理拒绝所有认证方式或选择未提供的方式时，请求应当归为认证失败")
    void refusedAuthenticationMethodPreventsDelivery(int method) throws Exception {
        var transport = client("alice", PASSWORD);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var result = CompletableFuture.supplyAsync(() -> template.postForObject(URL, "message", String.class));
            assertArrayEquals(new byte[]{5, 1, 2}, peer.frame());
            peer.reply((byte) 5, (byte) method);
            var error = assertThrows(ExecutionException.class, () -> result.get(6, TimeUnit.SECONDS));
            var failure = assertInstanceOf(Socks5ConnectException.class, error.getCause().getCause());
            assertEquals(PROXY_AUTHENTICATION, failure.getStage());
        }
    }

    @Test
    @DisplayName("等长的请求和连接限时在等待 CONNECT 答复时到期，不能误报为可能送达")
    void requestDeadlineDuringConnectStillPreventsDelivery() throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        Duration timeout = Duration.ofSeconds(1);
        try (var template = new Socks5RestTemplate(transport, timeout, timeout)) {
            var result = CompletableFuture.supplyAsync(() -> template.postForObject(URL, "message", String.class));
            MemorySocks5Peer.greeting(peer);
            peer.assertDomain(DOMAIN, 8088);
            var error = assertThrows(ExecutionException.class, () -> result.get(6, TimeUnit.SECONDS));
            var failure = assertInstanceOf(Socks5ConnectException.class, error.getCause().getCause());
            assertTrue(failure.isTimedOut());
            assertEquals(TARGET_CONNECT, failure.getStage());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("代理在选择认证方式或答复 CONNECT 时断线，能及时报告当前环节")
    void proxyResetBeforeTunnelReportsCurrentStage(boolean afterGreeting) throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var result = CompletableFuture.supplyAsync(() -> template.getForObject(URL, String.class));
            assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
            if (afterGreeting) {
                peer.reply((byte) 5, (byte) 0);
                peer.assertDomain(DOMAIN, 8088);
            }
            peer.close(new SocketException("connection reset"));
            var error = assertThrows(ExecutionException.class, () -> result.get(6, TimeUnit.SECONDS));
            var failure = assertInstanceOf(Socks5ConnectException.class, error.getCause().getCause());
            assertEquals(afterGreeting ? TARGET_CONNECT : PROXY_AUTHENTICATION, failure.getStage());
            assertFalse(failure.isTimedOut());
        }
    }

    @Test
    @DisplayName("轮试代理地址时，最后一次拨号失败不会沿用上一个 IP 的认证环节")
    void proxyAddressRetryReportsTheLastAddressStage() throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        var first = InetSocketAddress.createUnresolved("first.invalid", 1080);
        var second = InetSocketAddress.createUnresolved("second.invalid", 1080);
        var attempts = new ConcurrentLinkedQueue<SocketAddress>();
        transport.setSocketAddressResolver((host, port, context, promise) -> {
            context.put(Transport.CONTEXT_KEY, new Transport() {
                @Override
                public void connect(SocketAddress address, Map<String, Object> attempt) {
                    attempts.add(address);
                    if (address.equals(first)) peer.connect(address, attempt);
                    else ((Promise<?>) attempt.get(ClientConnector.CONNECTION_PROMISE_CONTEXT_KEY))
                            .failed(new ConnectException("refused"));
                }
            });
            promise.succeeded(List.of(first, second));
        });
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var result = CompletableFuture.supplyAsync(() -> template.postForObject(URL, "message", String.class));
            assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
            peer.reply((byte) 5, (byte) 255);
            var error = assertThrows(ExecutionException.class, () -> result.get(6, TimeUnit.SECONDS));
            var failure = assertInstanceOf(Socks5ConnectException.class, error.getCause().getCause());
            assertEquals(PROXY_CONNECT, failure.getStage());
            assertEquals(List.of(first, second), List.copyOf(attempts));
        }
    }

    @Test
    @DisplayName("代理协商和 CONNECT 各自未超时，合计超时时仍能确定 POST 未发送")
    void negotiationAndTargetConnectShareOneDeadline() throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, Duration.ofSeconds(6), Duration.ofSeconds(15))) {
            var result = CompletableFuture.supplyAsync(() -> template.postForObject(URL, "message", String.class));
            assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
            transport.getScheduler().schedule(() -> peer.reply((byte) 5, (byte) 0), 4, TimeUnit.SECONDS);
            peer.assertDomain(DOMAIN, 8088);
            var reply = transport.getScheduler().schedule(() -> peer.connectReply(0), 4, TimeUnit.SECONDS);
            try {
                var error = assertThrows(ExecutionException.class, () -> result.get(8, TimeUnit.SECONDS));
                var failure = assertInstanceOf(Socks5ConnectException.class, error.getCause().getCause());
                assertEquals(TARGET_CONNECT, failure.getStage());
                assertTrue(failure.isTimedOut());
                assertFalse(peer.isOpen());
            } finally {
                reply.cancel();
            }
        }
    }

    @Test
    @DisplayName("CONNECT 已成功但 HTTPS 服务不回握手时，连接限时仍保护尚未发送的消息")
    void connectDeadlineIncludesTargetTls() throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, Duration.ofSeconds(1), TIMEOUT)) {
            var uri = URI.create("https://" + DOMAIN);
            var result = CompletableFuture.supplyAsync(() -> template.postForObject(uri, "message", String.class));
            MemorySocks5Peer.tunnel(peer, uri);
            assertEquals(22, peer.frame()[0]); // ClientHello
            var error = assertThrows(ExecutionException.class, () -> result.get(6, TimeUnit.SECONDS));
            var failure = assertInstanceOf(Socks5ConnectException.class, error.getCause().getCause());
            assertEquals(TARGET_TLS, failure.getStage());
            assertTrue(failure.isTimedOut());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("首用或复用隧道上已收到 POST 后断开，不能提示调用方重发")
    void disconnectAfterPostIsNotAConnectFailure(boolean reused) throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var first = CompletableFuture.supplyAsync(() -> template.postForObject(URL, "message", String.class));
            MemorySocks5Peer.tunnel(peer, URI.create(URL));
            assertTrue(peer.httpRequest("message").startsWith("POST "));
            if (reused) {
                peer.addInput("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
                assertEquals("ok", first.get(6, TimeUnit.SECONDS));
                first = CompletableFuture.supplyAsync(() -> template.postForObject(URL, "message", String.class));
                assertTrue(peer.httpRequest("message").startsWith("POST "));
            }
            peer.addInputEOF();
            var pending = first;
            var failure = assertThrows(ExecutionException.class, () -> pending.get(6, TimeUnit.SECONDS));
            assertInstanceOf(ResourceAccessException.class, failure.getCause());
            assertPossiblyDelivered(failure);
            assertEquals(List.of(PROXY + ":1080"), List.copyOf(peer.lookups));
        }
    }

    @Test
    @DisplayName("从池中取出的旧连接第一次写就失败时，仍须保留送达不确定状态")
    void stalePooledSocketWriteIsNotAConnectFailure() throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy() {
            volatile boolean stale;
            final CompletableFuture<Void> attempted = new CompletableFuture<>();

            @Override
            public void write(Callback callback, ByteBuffer... buffers) {
                if (stale) {
                    attempted.complete(null);
                    callback.failed(new EOFException("stale connection"));
                } else {
                    super.write(callback, buffers);
                }
            }
        };
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, TIMEOUT)) {
            var first = CompletableFuture.supplyAsync(() -> template.getForObject(URL, String.class));
            MemorySocks5Peer.tunnel(peer, URI.create(URL));
            peer.httpRequest("");
            peer.addInput("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
            assertEquals("ok", first.get(6, TimeUnit.SECONDS));
            peer.stale = true;
            var failure = assertThrows(ResourceAccessException.class, () -> template.postForObject(URL, "message", String.class));
            assertPossiblyDelivered(failure);
            assertTrue(peer.attempted.isDone());
            assertEquals(List.of(PROXY + ":1080"), List.copyOf(peer.lookups));
        }
    }

    @Test
    @DisplayName("池已满时排队超时的 POST 确实未发出，释放连接后也不会补发")
    void queuedTimeoutRemovesTheUnsentPost() throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, Duration.ofSeconds(1))) {
            transport.start();
            var first = new CompletableFuture<Result>();
            transport.newRequest(URL).send(first::complete);
            MemorySocks5Peer.tunnel(peer, URI.create(URL));
            peer.httpRequest("");
            var error = assertThrows(ResourceAccessException.class, () -> template.postForObject(URL, "message", String.class));
            var failure = assertInstanceOf(Socks5ConnectException.class, error.getCause());
            assertEquals(WAITING_FOR_CONNECTION, failure.getStage());
            assertTrue(failure.isTimedOut());
            peer.addInput("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n");
            assertTrue(first.get(6, TimeUnit.SECONDS).isSucceeded());
            assertFalse(peer.takeOutput().hasRemaining());
            assertEquals(List.of(PROXY + ":1080"), List.copyOf(peer.lookups));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("两种跳转策略在收到部分响应体后都保留读超时，避免重发")
    void readDeadlineIncludesPartialResponseBody(boolean followRedirects) throws Exception {
        var transport = client(null, null);
        var peer = new MemoryProxy();
        peer.install(transport);
        try (var template = new Socks5RestTemplate(transport, TIMEOUT, Duration.ofSeconds(2), followRedirects)) {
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
            assertPossiblyDelivered(error);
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
