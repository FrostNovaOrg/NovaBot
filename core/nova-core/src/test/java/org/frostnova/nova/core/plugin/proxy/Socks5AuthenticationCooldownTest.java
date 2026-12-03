package org.frostnova.nova.core.plugin.proxy;

import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.io.Transport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.frostnova.nova.core.plugin.proxy.Socks5ConnectException.Stage.*;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(OutputCaptureExtension.class)
class Socks5AuthenticationCooldownTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(6);
    private static final String URL = "http://origin.invalid/test";
    private static final Socks5ProxySettings PROXY =
            new Socks5ProxySettings("gateway.invalid", 1080, "sample", "sample-proxy-password");

    private final AtomicLong nanos = new AtomicLong();
    private final Socks5AuthenticationCooldown cooldown = new Socks5AuthenticationCooldown(nanos::get);

    @AfterEach
    void clearSharedAccount() {
        Socks5AuthenticationCooldown.SHARED.authenticated(new Socks5AuthenticationCooldown.Account(PROXY));
    }

    @Test
    @DisplayName("口令错误时多个客户端密集重试，代理只收到一次认证，避免账号被封")
    void repeatedRequestsShareOneAuthenticationAttempt() throws Exception {
        int authentications = 0;
        for (int i = 0; i < 12; i++) {
            var peer = rejectingPeer();
            try (var template = Socks5RestTemplate.buildProxyTemplate(PROXY, TIMEOUT, TIMEOUT)) {
                peer.install((HttpClient) ReflectionTestUtils.getField(template, "client"));
                var failure = failedRequest(template);
                assertEquals(PROXY_AUTHENTICATION, failure.getStage());
                assertFalse(failure.isTimedOut());
                var received = peer.takeOutput();
                if (received.hasRemaining()) {
                    assertEquals(0x05010201, received.getInt(), "greeting followed by username/password frame");
                    authentications++;
                }
            }
        }
        assertEquals(1, authentications, "authentication frames received for 12 requests");
    }

    @Test
    @DisplayName("HTTP 口令被拒后，长连接即使更换口令也不会尝试连接代理或直连目标")
    void cooledWebSocketNeverDialsProxyOrOrigin() throws Exception {
        var peer = rejectingPeer();
        String message;
        try (var template = Socks5RestTemplate.buildProxyTemplate(PROXY, TIMEOUT, TIMEOUT)) {
            peer.install((HttpClient) ReflectionTestUtils.getField(template, "client"));
            message = failedRequest(template).getMessage();
        }
        var updated = new Socks5ProxySettings(PROXY.host(), PROXY.port(), PROXY.username(), "changed-password");
        try (var socket = new Socks5WebSocketClient(updated, TIMEOUT)) {
            var unopened = new MemorySocks5Peer();
            unopened.install((HttpClient) ReflectionTestUtils.getField(socket, "http"));
            var result = socket.execute(new WebSocketTestPeer.Handler(), "ws://origin.invalid/gateway");
            var failure = assertThrows(ExecutionException.class, () -> result.get(6, SECONDS));
            var rejection = assertInstanceOf(Socks5ConnectException.class, failure.getCause());
            assertEquals(PROXY_AUTHENTICATION, rejection.getStage());
            assertFalse(rejection.isTimedOut());
            assertEquals(message, rejection.getMessage());
            assertTrue(unopened.requestedAddresses().isEmpty());
            assertFalse(unopened.takeOutput().hasRemaining());
        }
    }

    @Test
    @DisplayName("冷却到期仅放行一条探测，再拒按 30 至 300 秒退避，避免客户端同时涌入")
    void expiredCooldownAdmitsOneProbeAndDoublesToFiveMinutes() throws Exception {
        reject(PROXY);
        for (int seconds : new int[]{30, 60, 120, 240, 300, 300}) {
            nanos.addAndGet(SECONDS.toNanos(seconds) - 1);
            blocked(PROXY);
            nanos.incrementAndGet();
            var peer = new MemorySocks5Peer();
            try (var template = template(PROXY, peer)) {
                var probe = CompletableFuture.supplyAsync(() -> failedRequest(template));
                assertArrayEquals(new byte[]{5, 1, 2}, peer.frame());
                peer.reply((byte) 5, (byte) 2);
                assertEquals(1, peer.frame()[0]);
                blocked(PROXY);
                // 两字节的认证答复也可能分开到达。
                peer.reply((byte) 1);
                peer.reply((byte) 9);
                assertEquals(PROXY_AUTHENTICATION, probe.get(6, SECONDS).getStage());
            }
        }
    }

    @Test
    @DisplayName("首批并发认证先后被拒绝时，只进入一次 30 秒冷却")
    void concurrentRefusalsDoNotDoubleTheFirstCooldown() throws Exception {
        var peer = new MemorySocks5Peer();
        try (var template = template(PROXY, peer)) {
            var outstanding = CompletableFuture.supplyAsync(() -> failedRequest(template));
            assertArrayEquals(new byte[]{5, 1, 2}, peer.frame());
            peer.reply((byte) 5, (byte) 2);
            assertEquals(1, peer.frame()[0]);
            reject(PROXY);
            peer.reply((byte) 1, (byte) 1);
            assertEquals(PROXY_AUTHENTICATION, outstanding.get(6, SECONDS).getStage());
        }
        nanos.addAndGet(SECONDS.toNanos(30));
        succeeds(PROXY);
    }

    @Test
    @DisplayName("同址多 IP 的代理一旦拒绝口令，该次请求也不会转向下个 IP 再去认证")
    void explicitRefusalStopsAddressRetries() throws Exception {
        var peer = rejectingPeer();
        var dials = new AtomicInteger();
        var client = new Socks5HttpClient(PROXY, cooldown);
        client.setSocketAddressResolver((host, port, context, promise) -> {
            context.put(Transport.CONTEXT_KEY, new Transport() {
                @Override
                public void connect(SocketAddress address, Map<String, Object> attempt) {
                    dials.incrementAndGet();
                    peer.connect(address, attempt);
                }
            });
            promise.succeeded(List.of(InetSocketAddress.createUnresolved("first.invalid", port),
                    InetSocketAddress.createUnresolved("second.invalid", port)));
        });
        try (var template = new Socks5RestTemplate(client, TIMEOUT, TIMEOUT)) {
            assertEquals(PROXY_AUTHENTICATION, failedRequest(template).getStage());
            assertEquals(1, dials.get());
        }
    }

    @Test
    @DisplayName("认证恢复后即清零，即使目标拒绝 CONNECT，后续请求也能连通且下次从 30 秒起等")
    void successfulAuthenticationResetsBackoffBeforeTargetConnect() throws Exception {
        reject(PROXY);
        nanos.addAndGet(SECONDS.toNanos(30));
        reject(PROXY);
        nanos.addAndGet(SECONDS.toNanos(60));
        var peer = new MemorySocks5Peer();
        peer.reply((byte) 5, (byte) 2);
        peer.reply((byte) 1, (byte) 0);
        peer.connectReply(4);
        try (var template = template(PROXY, peer)) {
            assertEquals(TARGET_CONNECT, failedRequest(template).getStage());
        }
        reject(PROXY);
        nanos.addAndGet(SECONDS.toNanos(30));
        succeeds(PROXY);
    }

    @Test
    @DisplayName("一个账号冷却时，更换主机、端口或用户名的代理和免认证代理仍能发出请求")
    void otherProxiesAndAnonymousConnectionsRemainUsable() throws Exception {
        reject(PROXY);
        succeeds(new Socks5ProxySettings("other.invalid", PROXY.port(), PROXY.username(), PROXY.password()));
        succeeds(new Socks5ProxySettings(PROXY.host(), 1081, PROXY.username(), PROXY.password()));
        succeeds(new Socks5ProxySettings(PROXY.host(), PROXY.port(), "other", PROXY.password()));
        succeeds(new Socks5ProxySettings(PROXY.host(), PROXY.port(), null, null));
        blocked(PROXY);
    }

    @ParameterizedTest
    @ValueSource(strings = {"offline", "timeout", "method", "version"})
    @DisplayName("到期后连不上代理、认证超时或协商出错时，下一请求仍可立即尝试")
    void otherFailuresReleaseProbeWithoutStartingCooldown(String kind) throws Exception {
        reject(PROXY);
        nanos.addAndGet(SECONDS.toNanos(30));
        var client = new Socks5HttpClient(PROXY, cooldown);
        var peer = new MemorySocks5Peer();
        peer.install(client);
        if (kind.equals("offline")) {
            client.setSocketAddressResolver((host, port, context, promise) -> promise.failed(new ConnectException()));
        } else {
            peer.reply((byte) 5, kind.equals("method") ? (byte) 255 : (byte) 2);
            if (kind.equals("version")) peer.reply((byte) 3, (byte) 1);
        }
        var connectTimeout = kind.equals("timeout") ? Duration.ofSeconds(1) : TIMEOUT;
        try (var template = new Socks5RestTemplate(client, connectTimeout, TIMEOUT)) {
            var failure = failedRequest(template);
            assertEquals(kind.equals("offline") ? PROXY_CONNECT : PROXY_AUTHENTICATION, failure.getStage());
            assertEquals(kind.equals("timeout"), failure.isTimedOut());
        }
        succeeds(PROXY);
    }

    @Test
    @DisplayName("探测客户端在解析代理地址时关闭，其他客户端也能接手探测")
    void closingProbeDuringLookupAllowsAnotherClientToRecover() throws Exception {
        reject(PROXY);
        nanos.addAndGet(SECONDS.toNanos(30));
        var resolving = new CompletableFuture<Void>();
        try (var client = new Socks5HttpClient(PROXY, cooldown)) {
            client.setSocketAddressResolver((host, port, context, promise) -> resolving.complete(null));
            client.start();
            client.newRequest(URL).send(result -> {});
            resolving.get(6, SECONDS);
            blocked(PROXY);
        }
        succeeds(PROXY);
    }

    @Test
    @DisplayName("冷却日志只在拒绝时写代理地址和秒数，日志与完整报错都不暴露口令")
    void cooldownDiagnosticsOmitPasswords(CapturedOutput output) throws Exception {
        var first = reject(PROXY);
        var cached = blocked(PROXY);
        assertEquals(first.getMessage(), cached.getMessage());
        for (var failure : List.of(first, cached)) {
            var trace = new StringWriter();
            failure.printStackTrace(new PrintWriter(trace));
            assertFalse(trace.toString().contains(PROXY.password()));
        }
        nanos.addAndGet(SECONDS.toNanos(30));
        reject(PROXY);
        var lines = output.getAll().lines().filter(line -> line.contains("冷却")).toList();
        assertEquals(2, lines.size());
        assertTrue(lines.stream().allMatch(line -> line.contains("gateway.invalid:1080")));
        assertTrue(lines.get(0).contains("30 秒"));
        assertTrue(lines.get(1).contains("60 秒"));
        assertFalse(output.getAll().contains(PROXY.password()));
    }

    private Socks5RestTemplate template(Socks5ProxySettings settings, MemorySocks5Peer peer) {
        var client = new Socks5HttpClient(settings, cooldown);
        peer.install(client);
        return new Socks5RestTemplate(client, TIMEOUT, TIMEOUT);
    }

    private static MemorySocks5Peer rejectingPeer() {
        var peer = new MemorySocks5Peer();
        peer.reply((byte) 5, (byte) 2);
        peer.reply((byte) 1, (byte) 1);
        return peer;
    }

    private Socks5ConnectException reject(Socks5ProxySettings settings) throws Exception {
        var peer = rejectingPeer();
        try (var template = template(settings, peer)) {
            var failure = failedRequest(template);
            assertEquals(PROXY_AUTHENTICATION, failure.getStage());
            assertFalse(failure.isTimedOut());
            assertEquals(0x05010201, peer.takeOutput().getInt());
            return failure;
        }
    }

    private Socks5ConnectException blocked(Socks5ProxySettings settings) throws Exception {
        var peer = rejectingPeer();
        try (var template = template(settings, peer)) {
            var failure = failedRequest(template);
            assertEquals(PROXY_AUTHENTICATION, failure.getStage());
            assertFalse(failure.isTimedOut());
            assertTrue(peer.requestedAddresses().isEmpty());
            assertFalse(peer.takeOutput().hasRemaining());
            return failure;
        }
    }

    private void succeeds(Socks5ProxySettings settings) throws Exception {
        var peer = new MemorySocks5Peer();
        try (var template = template(settings, peer)) {
            var result = CompletableFuture.supplyAsync(() -> template.getForObject(URL, String.class));
            if (settings.username() == null) {
                MemorySocks5Peer.greeting(peer);
            } else {
                assertArrayEquals(new byte[]{5, 1, 2}, peer.frame());
                peer.reply((byte) 5, (byte) 2);
                assertEquals(1, peer.frame()[0]);
                peer.reply((byte) 1, (byte) 0);
            }
            peer.assertDomain("origin.invalid", 80);
            peer.connectReply(0);
            assertTrue(peer.httpRequest("").startsWith("GET /test "));
            peer.addInput("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok");
            assertEquals("ok", result.get(6, SECONDS));
            assertEquals(List.of(settings.host() + ":" + settings.port()), peer.requestedAddresses());
        }
    }

    private static Socks5ConnectException failedRequest(Socks5RestTemplate template) {
        var error = assertThrows(ResourceAccessException.class, () -> template.getForObject(URL, String.class));
        return assertInstanceOf(Socks5ConnectException.class, error.getCause());
    }
}
