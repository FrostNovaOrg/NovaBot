package org.frostnova.nova.core.plugin.proxy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import org.eclipse.jetty.io.ClientConnector;
import org.eclipse.jetty.io.Transport;
import org.eclipse.jetty.util.Promise;
import org.eclipse.jetty.util.component.LifeCycle;
import org.eclipse.jetty.websocket.api.exceptions.UpgradeException;
import org.eclipse.jetty.websocket.core.WebSocketConnection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.jetty.JettyWebSocketSession;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.frostnova.nova.core.plugin.proxy.Socks5ConnectException.Stage.*;
import static org.frostnova.nova.core.plugin.proxy.WebSocketTestPeer.*;
import static org.junit.jupiter.api.Assertions.*;

class Socks5WebSocketClientTest {
    private static final int LIMIT = 256 * 1024;
    private final WebSocketTestPeer peer = new WebSocketTestPeer();
    private final Socks5HttpClient http = new Socks5HttpClient(PROXY);
    private final Handler handler = new Handler();

    private Socks5WebSocketClient client(Duration timeout, int limit) throws Exception {
        peer.install(http);
        return new Socks5WebSocketClient(http, timeout, limit);
    }

    private WebSocketSession open(Socks5WebSocketClient client) throws Exception {
        var result = client.execute(handler, null, URI_WS);
        tunnel(peer, URI_WS);
        peer.addInput(switchingProtocols(peer.httpRequest("")));
        var session = result.get(6, SECONDS);
        assertSame(session, handler.established);
        return session;
    }

    @Test
    @DisplayName("只在代理侧可解析的域名能握手，房间的请求头逐值保留")
    void remoteDnsAndCallerHeadersReachTheUpgradeRequest() throws Exception {
        try (var client = client(TIMEOUT, LIMIT)) {
            var headers = new WebSocketHttpHeaders();
            headers.setOrigin("https://live.invalid");
            headers.set("User-Agent", "caller/1");
            headers.set("Cookie", "room=abc; channel=xyz");
            headers.set("Authorization", "Bearer caller-token");
            headers.set("Cache-Control", "no-store");
            headers.add("X-Room", "first");
            headers.add("X-Room", "second");
            var result = client.execute(handler, headers, URI_WS);
            tunnel(peer, URI_WS);
            String request = peer.httpRequest("");
            assertTrue(request.startsWith("GET /gateway?a=b%2Fc HTTP/1.1\r\n"));
            for (var entry : headers.headerSet()) {
                for (String value : entry.getValue()) assertTrue(request.contains(entry.getKey() + ": " + value + "\r\n"));
            }
            assertFalse(request.toLowerCase(Locale.ROOT).contains("sec-websocket-extensions:"));
            peer.addInput(switchingProtocols(request));
            assertTrue(result.get(6, SECONDS).isOpen());
            assertEquals(List.of("proxy.invalid:1080"), List.copyOf(peer.lookups));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.17", "[2001:db8::9]", "[::ffff:192.0.2.17]"})
    @DisplayName("IP 目标的地址族与端口正确，默认握手不附带客户端标识或扩展")
    void ipLiteralReachesProxyWithoutInventedHeaders(String literal) throws Exception {
        try (var client = client(TIMEOUT, LIMIT)) {
            var result = client.execute(handler, "ws://" + literal + ":8081/{room}", "test");
            greeting(peer);
            assertIpTarget(peer, literal, 8081);
            peer.connectReply(0);
            String request = peer.httpRequest("");
            assertTrue(request.contains("Host: " + literal + ":8081\r\n"));
            assertFalse(request.toLowerCase(Locale.ROOT).contains("user-agent:"));
            assertFalse(request.toLowerCase(Locale.ROOT).contains("sec-websocket-extensions:"));
            peer.addInput(switchingProtocols(request));
            assertTrue(result.get(6, SECONDS).isOpen());
        }
    }

    @Test
    @DisplayName("目标与代理同址，CONNECT 被拒也不能绕过隧道")
    void rejectedTunnelNeverRetriesDirectEvenForProxyItself() throws Exception {
        try (var client = client(TIMEOUT, LIMIT)) {
            var result = client.execute(handler, "ws://proxy.invalid:1080/");
            greeting(peer);
            peer.assertDomain("proxy.invalid", 1080);
            peer.connectReply(4);
            var error = assertThrows(ExecutionException.class, () -> result.get(6, SECONDS));
            var failure = assertInstanceOf(Socks5ConnectException.class, error.getCause());
            assertEquals(TARGET_CONNECT, failure.getStage());
            assertTrue(failure.getMessage().contains("SOCKS5 host unreachable"));
            assertEquals(List.of("proxy.invalid:1080"), List.copyOf(peer.lookups));
            assertNull(handler.established);
        }
    }

    @Test
    @DisplayName("代理拒接时报告代理地址，只有一次向代理拨号")
    void failedProxyConnectionNeverLooksUpReachableOrigin() throws Exception {
        var attempts = new ArrayList<SocketAddress>();
        var refusing = new Transport() {
            @Override
            public void connect(SocketAddress address, Map<String, Object> context) {
                attempts.add(address);
                var connection = (Promise<?>) context.get(ClientConnector.CONNECTION_PROMISE_CONTEXT_KEY);
                connection.failed(new ConnectException("proxy offline"));
            }
        };
        http.setSocketAddressResolver((host, port, context, promise) -> {
            context.put(Transport.CONTEXT_KEY, refusing);
            promise.succeeded(List.of(InetSocketAddress.createUnresolved(host, port)));
        });
        try (var client = new Socks5WebSocketClient(http, TIMEOUT, LIMIT)) {
            var result = client.execute(handler, "ws://127.0.0.1:8080/");
            var error = assertThrows(ExecutionException.class, () -> result.get(6, SECONDS));
            var failure = assertInstanceOf(Socks5ConnectException.class, error.getCause());
            assertEquals(PROXY_CONNECT, failure.getStage());
            assertTrue(failure.getMessage().contains("connect to SOCKS5 proxy"));
            assertEquals(List.of(InetSocketAddress.createUnresolved("proxy.invalid", 1080)), attempts);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 302, 401, 503})
    @DisplayName("网关拒绝升级时返回原状态码，避免跳转或重复握手")
    void nonSwitchingStatusNeverRetriesOrRedirects(int status) throws Exception {
        try (var client = client(TIMEOUT, LIMIT)) {
            var result = client.execute(handler, null, URI_WS);
            tunnel(peer, URI_WS);
            peer.httpRequest("");
            peer.addInput("HTTP/1.1 " + status + " Rejected\r\nLocation: ws://elsewhere.invalid/\r\n"
                    + "Content-Length: 0\r\n\r\n");
            var error = assertThrows(ExecutionException.class, () -> result.get(6, SECONDS));
            assertEquals(status, assertInstanceOf(UpgradeException.class, error.getCause()).getResponseStatusCode());
            assertNull(handler.established);
            assertFalse(peer.takeOutput().hasRemaining(), "second request on same tunnel");
            assertEquals(List.of("proxy.invalid:1080"), List.copyOf(peer.lookups));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("已发升级请求遇到断流或重置时，诊断指出正在等待升级响应")
    void disconnectBeforeSwitchingProtocolsNamesUpgrade(boolean reset) throws Exception {
        try (var client = client(TIMEOUT, LIMIT)) {
            var opening = client.execute(handler, null, URI_WS);
            tunnel(peer, URI_WS);
            assertTrue(peer.httpRequest("").contains("Upgrade: websocket"));
            if (reset) peer.close(new SocketException("connection reset"));
            else peer.addInputEOF();
            var failure = assertThrows(ExecutionException.class, () -> opening.get(6, SECONDS));
            assertTrue(failure.getCause().toString().contains("WebSocket upgrade"), failure::toString);
            assertPossiblyDelivered(failure);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SOCKS5", "TLS", "upgrade"})
    @DisplayName("代理、TLS 或升级沉默时，握手限时能关闭底层连接")
    void stalledHandshakeClosesTheTransport(String stage) throws Exception {
        try (var client = client(Duration.ofSeconds(2), LIMIT)) {
            var uri = "TLS".equals(stage) ? URI.create("wss://" + DOMAIN) : URI_WS;
            var result = client.execute(handler, null, uri);
            if ("SOCKS5".equals(stage)) {
                assertArrayEquals(new byte[]{5, 1, 0}, peer.frame());
            } else {
                tunnel(peer, uri);
                if ("TLS".equals(stage)) assertEquals(22, peer.frame()[0]); // ClientHello
                else peer.httpRequest("");
            }
            var failure = assertThrows(ExecutionException.class, () -> result.get(6, SECONDS)).getCause();
            if ("upgrade".equals(stage)) {
                assertTrue(failure.toString().contains("WebSocket upgrade"), failure::toString);
                assertPossiblyDelivered(failure);
            } else {
                var connection = assertInstanceOf(Socks5ConnectException.class, failure);
                assertTrue(connection.isTimedOut());
                assertEquals(stage.equals("TLS") ? TARGET_TLS : PROXY_AUTHENTICATION, connection.getStage());
            }
            String error = failure.toString().toLowerCase(Locale.ROOT);
            assertTrue(error.contains("timeout") || error.contains("timed out"));
            peer.disconnected.get(5, SECONDS);
            assertFalse(peer.isOpen());
            assertNull(handler.established);
        }
    }

    @Test
    @DisplayName("收到 TLS ClientHello 后代理断线，握手失败应及时报告 TLS 环节")
    void transportResetDuringTlsFailsTheHandshake() throws Exception {
        try (var client = client(TIMEOUT, LIMIT)) {
            var uri = URI.create("wss://" + DOMAIN);
            var opening = client.execute(handler, null, uri);
            tunnel(peer, uri);
            assertEquals(22, peer.frame()[0]);
            peer.close(new SocketException("connection reset"));
            var error = assertThrows(ExecutionException.class, () -> opening.get(6, SECONDS));
            var failure = assertInstanceOf(Socks5ConnectException.class, error.getCause());
            assertEquals(TARGET_TLS, failure.getStage());
            assertFalse(failure.isTimedOut());
        }
    }

    @Test
    @DisplayName("隧道耗时会扣减剩余升级时间，避免逐段重置限时")
    void slowTunnelAndUpgradeShareOneDeadline() throws Exception {
        try (var client = client(Duration.ofSeconds(6), LIMIT)) {
            var result = client.execute(handler, null, URI_WS);
            greeting(peer);
            peer.assertDomain(DOMAIN, 80);
            // 两段各用四秒，各自小于握手限时，合计超过限时。
            http.getScheduler().schedule(() -> peer.connectReply(0), 4, SECONDS);
            String response = switchingProtocols(peer.httpRequest(""));
            var reply = http.getScheduler().schedule(() -> peer.addInput(response), 4, SECONDS);
            try {
                assertThrows(ExecutionException.class, () -> result.get(8, SECONDS));
                peer.disconnected.get(5, SECONDS);
                assertNull(handler.established);
            } finally {
                reply.cancel();
            }
        }
    }

    @Test
    @DisplayName("网关心跳周期可以超过传输层和会话层的默认空闲时限")
    void longHeartbeatIntervalHasNoIdleDeadlineAtEitherLayer() throws Exception {
        try (var client = client(TIMEOUT, LIMIT)) {
            var session = (JettyWebSocketSession) open(client);
            assertEquals(Duration.ZERO, session.getNativeSession().getIdleTimeout());
            assertEquals(0, http.getIdleTimeout());
            assertEquals(0, peer.getIdleTimeout(), "upgraded connection still has an idle deadline");
            peer.reply((byte) 0x81, (byte) 2, (byte) 'o', (byte) 'k');
            assertEquals("ok", handler.message().getPayload());
        }
    }

    private static void serverFrame(WebSocketTestPeer peer, int first, byte[] payload) {
        var frame = ByteBuffer.allocate(payload.length + 10).put((byte) first);
        if (payload.length < 126) frame.put((byte) payload.length);
        else if (payload.length <= 65535) frame.put((byte) 126).putShort((short) payload.length);
        else frame.put((byte) 127).putLong(payload.length);
        peer.addInput(frame.put(payload).flip());
    }

    private static byte[] clientPayload(WebSocketTestPeer peer, int first) throws Exception {
        var frame = ByteBuffer.wrap(peer.frame());
        assertEquals(first, Byte.toUnsignedInt(frame.get()));
        int length = Byte.toUnsignedInt(frame.get());
        assertTrue((length & 128) != 0, "client frame is unmasked");
        byte[] mask = new byte[4];
        frame.get(mask);
        byte[] payload = new byte[length & 127];
        for (int i = 0; i < payload.length; ++i) payload[i] = (byte) (frame.get() ^ mask[i % 4]);
        assertFalse(frame.hasRemaining());
        return payload;
    }

    @Test
    @DisplayName("跨帧字符与大二进制消息完整交付，两类消息都可发回")
    void fragmentedTextAndLargeBinaryArriveWholeAndBothCanBeSent() throws Exception {
        try (var client = client(TIMEOUT, LIMIT)) {
            var session = open(client);
            byte[] text = "弹幕网关".getBytes(UTF_8);
            serverFrame(peer, 1, Arrays.copyOfRange(text, 0, 2));
            serverFrame(peer, 128, Arrays.copyOfRange(text, 2, text.length));
            assertEquals("弹幕网关", handler.message().getPayload());

            byte[] binary = new byte[180_000];
            for (int i = 0; i < binary.length; ++i) binary[i] = (byte) i;
            serverFrame(peer, 2, Arrays.copyOfRange(binary, 0, 90_000));
            serverFrame(peer, 128, Arrays.copyOfRange(binary, 90_000, binary.length));
            assertEquals(ByteBuffer.wrap(binary), handler.message().getPayload());

            session.sendMessage(new TextMessage("弹幕网关"));
            assertArrayEquals(text, clientPayload(peer, 129));
            session.sendMessage(new BinaryMessage(new byte[]{0, -1, 3}));
            assertArrayEquals(new byte[]{0, -1, 3}, clientPayload(peer, 130));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    @DisplayName("各帧分别合法而整条消息超限时，处理器收到关闭码")
    void oversizedFragmentedMessageClosesWith1009(int opcode) throws Exception {
        try (var client = client(TIMEOUT, 64)) {
            var session = open(client);
            byte[] part = opcode == 1 ? "界".repeat(11).getBytes(UTF_8) : new byte[33];
            serverFrame(peer, opcode, part);
            serverFrame(peer, 128, part);
            assertEquals(1009, handler.closed.get(6, SECONDS).getCode());
            assertFalse(session.isOpen());
            assertTrue(handler.messages.isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("代理断流和连接重置都会通知处理器")
    void tunnelEofOrResetNotifiesHandlerWith1006(boolean reset) throws Exception {
        try (var client = client(TIMEOUT, LIMIT)) {
            var session = open(client);
            if (reset) peer.close(new SocketException("connection reset"));
            else peer.addInputEOF();
            assertEquals(1006, handler.closed.get(6, SECONDS).getCode());
            assertFalse(session.isOpen());
            assertDoesNotThrow(() -> session.close());
        }
    }

    @Test
    @DisplayName("网关自定义的关闭码与原因原样传给处理器")
    void peerCloseRetainsCodeAndReason() throws Exception {
        try (var client = client(TIMEOUT, LIMIT)) {
            open(client);
            serverFrame(peer, 136, new byte[]{15, (byte) 0xa1, 'b', 'y', 'e'});
            var close = handler.closed.get(6, SECONDS);
            assertEquals(4001, close.getCode());
            assertEquals("bye", close.getReason());
        }
    }

    @Test
    @DisplayName("空关闭帧也要通知处理器，并区分缺少状态码与异常断流")
    void emptyPeerCloseReportsNoStatusCode() throws Exception {
        try (var client = client(TIMEOUT, LIMIT)) {
            open(client);
            serverFrame(peer, 136, new byte[0]);
            assertEquals(1005, handler.closed.get(6, SECONDS).getCode());
        }
    }

    @Test
    @DisplayName("调用方取消在途升级时释放已建立的隧道")
    void cancelledUpgradeClosesItsTunnel() throws Exception {
        try (var client = client(TIMEOUT, LIMIT)) {
            var opening = client.execute(handler, null, URI_WS);
            tunnel(peer, URI_WS);
            peer.httpRequest("");
            assertTrue(opening.cancel(false));
            peer.disconnected.get(6, SECONDS);
            assertNull(handler.established);
        }
    }

    @Test
    @DisplayName("对端忽略关闭帧时，本端能结束会话")
    void silentPeerCannotKeepLocallyClosedSessionAlive() throws Exception {
        try (var client = client(TIMEOUT, LIMIT)) {
            var session = open(client);
            session.close();
            assertEquals(1000, ByteBuffer.wrap(clientPayload(peer, 136)).getShort());
            assertEquals(1006, handler.closed.get(10, SECONDS).getCode());
            assertFalse(peer.isOpen());
        }
    }

    @Test
    @DisplayName("客户端停用时，在途升级的调用方能结束等待")
    void closingClientAbortsOutstandingUpgrade() throws Exception {
        var client = client(TIMEOUT, LIMIT);
        CompletableFuture<WebSocketSession> opening;
        try (client) {
            opening = client.execute(handler, null, URI_WS);
            tunnel(peer, URI_WS);
            peer.httpRequest("");
        }
        assertThrows(ExecutionException.class, () -> opening.get(6, SECONDS));
        assertFalse(peer.isOpen());
        assertNull(handler.established);
    }

    @Test
    @DisplayName("十六个房间共用线程池，关闭单个房间与整体停用各自生效")
    void sixteenConnectionsShareExecutorAndCloseIndependently() throws Exception {
        int count = 16;
        var endpoints = new LinkedBlockingQueue<WebSocketTestPeer>();
        http.setSocketAddressResolver((host, port, context, promise) -> {
            var endpoint = new WebSocketTestPeer();
            endpoints.add(endpoint);
            context.put(Transport.CONTEXT_KEY, endpoint);
            promise.succeeded(List.of(InetSocketAddress.createUnresolved(host, port)));
        });
        var handlers = new Handler[count];
        var byRoom = new WebSocketTestPeer[count];
        var openings = new ArrayList<CompletableFuture<WebSocketSession>>();
        var client = new Socks5WebSocketClient(http, TIMEOUT, LIMIT);
        var pool = (LifeCycle) http.getExecutor();
        try (client) {
            for (int i = 0; i < count; i++) {
                handlers[i] = new Handler();
                openings.add(client.execute(handlers[i], "ws://" + DOMAIN + "/{room}", i));
            }
            for (int i = 0; i < count; i++) {
                var endpoint = endpoints.poll(6, SECONDS);
                assertNotNull(endpoint);
                tunnel(endpoint, URI_WS);
                String request = endpoint.httpRequest("");
                String path = request.split(" ", 3)[1];
                int room = Integer.parseInt(path.substring(1));
                byRoom[room] = endpoint;
                endpoint.addInput(switchingProtocols(request));
                openings.get(room).get(6, SECONDS);
                assertSame(pool, ((WebSocketConnection) endpoint.getConnection()).getExecutor());
            }

            openings.get(0).join().close();
            var close = clientPayload(byRoom[0], 136);
            assertEquals(1000, ByteBuffer.wrap(close).getShort());
            serverFrame(byRoom[0], 136, close);
            assertEquals(1000, handlers[0].closed.get(6, SECONDS).getCode());
            for (int i = 1; i < count; i++) {
                serverFrame(byRoom[i], 129, Integer.toString(i).getBytes(US_ASCII));
                assertEquals(Integer.toString(i), handlers[i].message().getPayload());
            }
        }
        for (int i = 1; i < count; i++) {
            assertEquals(1001, handlers[i].closed.get(6, SECONDS).getCode());
            assertFalse(byRoom[i].isOpen());
        }
        assertTrue(pool.isStopped());
        assertTrue(http.isStopped());
        assertTrue(client.execute(handler, null, URI_WS).isCompletedExceptionally());
        client.close();
    }

    @Test
    @DisplayName("同址不同账号独立认证，调试日志和失败诊断都不泄露口令")
    void accountsAtSameProxyStaySeparateAndPasswordsStayOutOfDiagnostics() throws Exception {
        var first = new Socks5ProxySettings(PROXY.host(), PROXY.port(), "alice", "test-first-password");
        var second = new Socks5ProxySettings(PROXY.host(), PROXY.port(), "bob", "test-other-password");
        var a = new Socks5HttpClient(first);
        var b = new Socks5HttpClient(second);
        var otherPeer = new WebSocketTestPeer();
        peer.install(a);
        otherPeer.install(b);

        var jetty = (Logger) LoggerFactory.getLogger("org.eclipse.jetty");
        boolean additive = jetty.isAdditive();
        var level = jetty.getLevel();
        var logs = new ListAppender<ILoggingEvent>() {
            @Override
            protected void append(ILoggingEvent event) {
                event.prepareForDeferredProcessing();
                super.append(event);
            }
        };
        logs.start();
        jetty.setAdditive(false);
        jetty.addAppender(logs);
        jetty.setLevel(Level.DEBUG);
        try (var one = new Socks5WebSocketClient(a, TIMEOUT, LIMIT);
             var two = new Socks5WebSocketClient(b, TIMEOUT, LIMIT)) {
            var accepted = one.execute(handler, null, URI_WS);
            var rejected = two.execute(new Handler(), null, URI_WS);
            authenticate(peer, first);
            authenticate(otherPeer, second);
            otherPeer.reply((byte) 1, (byte) 1);
            var failed = assertThrows(ExecutionException.class, () -> rejected.get(6, SECONDS));
            assertEquals(PROXY_AUTHENTICATION, assertInstanceOf(Socks5ConnectException.class, failed.getCause()).getStage());
            String error = failure(rejected);
            assertTrue(error.contains("authentication"));
            peer.reply((byte) 1, (byte) 0);
            peer.assertDomain(DOMAIN, 80);
            peer.connectReply(0);
            peer.addInput(switchingProtocols(peer.httpRequest("")));
            var session = accepted.get(6, SECONDS);
            for (String password : List.of(first.password(), second.password())) {
                for (Object diagnostic : List.of(first, second, a, b, one, two, session, error)) {
                    assertFalse(diagnostic.toString().contains(password), "SOCKS5 password in diagnostic");
                }
            }
            assertEquals(List.of("proxy.invalid:1080"), List.copyOf(otherPeer.lookups));
        } finally {
            jetty.setLevel(level);
            jetty.detachAppender(logs);
            jetty.setAdditive(additive);
            logs.stop();
        }
        assertTrue(logs.list.stream().anyMatch(event -> event.getLevel() == Level.DEBUG));
        for (var event : logs.list) {
            String message = event.getFormattedMessage();
            if (event.getThrowableProxy() != null) message += ThrowableProxyUtil.asString(event.getThrowableProxy());
            assertFalse(message.contains(first.password()) || message.contains(second.password()), event.getLoggerName());
        }
    }

    private static void authenticate(WebSocketTestPeer peer, Socks5ProxySettings settings) throws Exception {
        assertArrayEquals(new byte[]{5, 1, 2}, peer.frame());
        peer.reply((byte) 5, (byte) 2);
        var frame = ByteBuffer.wrap(peer.frame());
        assertEquals(1, frame.get());
        assertEquals(settings.username(), authField(frame));
        assertTrue(settings.password().equals(authField(frame)), "wrong credentials for this tunnel");
        assertFalse(frame.hasRemaining());
    }

    private static String authField(ByteBuffer frame) {
        byte[] bytes = new byte[Byte.toUnsignedInt(frame.get())];
        frame.get(bytes);
        return new String(bytes, UTF_8);
    }
}
