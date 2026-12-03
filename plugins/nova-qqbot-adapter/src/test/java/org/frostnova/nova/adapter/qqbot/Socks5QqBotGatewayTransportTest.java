package org.frostnova.nova.adapter.qqbot;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.frostnova.nova.core.plugin.proxy.Socks5ConnectException;
import org.frostnova.nova.core.plugin.proxy.Socks5ProxySettings;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.client.WebSocketClient;

import java.io.EOFException;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 走 SOCKS5 代理的网关长连接。
 * <p>
 * 核心的长连接客户端换成替身：替身记下握手请求、由用例决定握手结果，再按 Spring 的 Jetty 适配器那样
 * 把整条文本、关闭和传输错误交给传输登记的处理器。会话底下的 Jetty 会话也是替身，记下发出的文本和断开。
 */
class Socks5QqBotGatewayTransportTest {
    private static final String PROXY_PASSWORD = "fixture-proxy-pass";
    private static final Socks5ProxySettings PROXY =
            new Socks5ProxySettings("proxy.invalid", 1080, "fixture-proxy-user", PROXY_PASSWORD);
    private static final URI GATEWAY = URI.create("wss://gateway.example.invalid/websocket?compress=0");

    private final GatewayStandIn gateway = new GatewayStandIn();
    private final Events events = new Events();

    private Socks5QqBotTransport transport() throws IOException {
        return new Socks5QqBotTransport(PROXY, Socks5QqBotTransport.CONNECT_TIMEOUT,
                Socks5QqBotTransport.REQUEST_TIMEOUT, Socks5QqBotTransport.HANDSHAKE_TIMEOUT,
                (template, timeout) -> template.setRequestFactory((uri, method) -> {
                    throw new AssertionError("长连接用例不发 HTTP 请求");
                }), (proxy, handshake) -> {
                    gateway.handshakeTimeout = handshake;
                    return gateway;
                });
    }

    private QqBotWebSocketTransport.Connection open(Socks5QqBotTransport transport, Peer peer) throws Exception {
        gateway.accept = peer.spring;
        return transport.connect(GATEWAY, events);
    }

    @Test
    @DisplayName("经代理握手：地址原样、不加请求头，握手限时 20 秒")
    void handshakeGoesThroughProxyClientUnchanged() throws Exception {
        var peer = new Peer();
        try (var transport = transport()) {
            open(transport, peer);
            assertEquals(GATEWAY, gateway.uri);
            assertNull(gateway.headers);
            assertEquals(Duration.ofSeconds(20), gateway.handshakeTimeout);
        }
    }

    @Test
    @DisplayName("收到的文本按到达顺序整条交给上层；不接收分片，由客户端拼成整条")
    void textArrivesWholeAndInOrder() throws Exception {
        var peer = new Peer();
        String large = "{\"op\":0,\"d\":\"" + "群".repeat(200_000) + "\"}";
        try (var transport = transport()) {
            open(transport, peer);
            assertFalse(gateway.handler.supportsPartialMessages(), "按分片交出，上层会拿到被截断的 JSON");

            gateway.handler.handleMessage(peer.spring, new TextMessage("{\"op\":10}"));
            gateway.handler.handleMessage(peer.spring, new TextMessage(large));
            gateway.handler.handleMessage(peer.spring, new TextMessage("{\"op\":11}"));

            assertEquals(List.of("{\"op\":10}", large, "{\"op\":11}"), events.texts);
            assertEquals(List.of(), events.endings);
        }
    }

    @Test
    @DisplayName("发出的文本按调用顺序一条条发，前一条发完才发下一条；发完或失败时结束")
    void sendsAreSequentialAndCompleteWithTheWire() throws Exception {
        var peer = new Peer();
        try (var transport = transport()) {
            var connection = open(transport, peer);
            CompletionStage<?> first = connection.send("identify");
            CompletionStage<?> second = connection.send("heartbeat 1");
            CompletionStage<?> third = connection.send("heartbeat 2");

            assertEquals(List.of("identify"), peer.written, "同一时刻只能有一条在途");
            assertFalse(first.toCompletableFuture().isDone());

            peer.pending.remove(0).succeed();
            assertTrue(first.toCompletableFuture().isDone());
            assertEquals(List.of("identify", "heartbeat 1"), peer.written);
            assertFalse(second.toCompletableFuture().isDone());

            peer.pending.remove(0).succeed();
            assertEquals(List.of("identify", "heartbeat 1", "heartbeat 2"), peer.written);
            var failure = new ClosedChannelException();
            peer.pending.remove(0).fail(failure);
            var error = assertThrows(ExecutionException.class, () -> third.toCompletableFuture().get(1, TimeUnit.SECONDS));
            assertSame(failure, error.getCause());
        }
    }

    @Test
    @DisplayName("对端发来关闭帧：上层收到关闭码，只收到一次")
    void peerCloseReportsCodeOnce() throws Exception {
        var peer = new Peer();
        try (var transport = transport()) {
            open(transport, peer);
            gateway.handler.afterConnectionClosed(peer.spring, new CloseStatus(4009, "session timed out"));
            gateway.handler.handleTransportError(peer.spring, new EOFException());
            gateway.handler.handleMessage(peer.spring, new TextMessage("late"));

            assertEquals(List.of("close 4009"), events.endings);
            assertEquals(List.of(), events.texts);
        }
    }

    @Test
    @DisplayName("连接异常中断：上层收到一次连接失败，据此重连")
    void transportErrorReportsFailureOnce() throws Exception {
        var peer = new Peer();
        try (var transport = transport()) {
            open(transport, peer);
            gateway.handler.handleTransportError(peer.spring, new EOFException("reset by proxy"));
            gateway.handler.afterConnectionClosed(peer.spring, CloseStatus.NO_CLOSE_FRAME);

            assertEquals(List.of("failure"), events.endings);
        }
    }

    @Test
    @DisplayName("没有关闭帧的断开（1006）按连接失败通知，不当成对端关闭")
    void dropWithoutCloseFrameIsFailure() throws Exception {
        var peer = new Peer();
        try (var transport = transport()) {
            open(transport, peer);
            gateway.handler.afterConnectionClosed(peer.spring, CloseStatus.NO_CLOSE_FRAME);

            assertEquals(List.of("failure"), events.endings);
        }
    }

    @Test
    @DisplayName("上层关闭连接：立即断开，不发关闭帧，之后不再回调")
    void closeDisconnectsAtOnceWithoutCallbacks() throws Exception {
        var peer = new Peer();
        try (var transport = transport()) {
            var connection = open(transport, peer);
            connection.close();

            assertEquals(1, peer.disconnects.get());
            assertEquals(0, peer.closeFrames.get(), "发关闭帧要等对端回应，最长 5 秒");
            gateway.handler.handleMessage(peer.spring, new TextMessage("late"));
            gateway.handler.afterConnectionClosed(peer.spring, CloseStatus.NO_CLOSE_FRAME);
            assertEquals(List.of(), events.texts);
            assertEquals(List.of(), events.endings);
        }
    }

    @Test
    @DisplayName("关闭整个传输：断开在用的长连接并通知上层，关闭长连接客户端")
    void closingTransportEndsLiveConnections() throws Exception {
        var peer = new Peer();
        var transport = transport();
        open(transport, peer);
        transport.close();

        assertEquals(1, peer.disconnects.get());
        assertEquals(List.of("failure"), events.endings);
        assertEquals(1, gateway.closes.get());
        var later = assertThrows(IOException.class, () -> transport.connect(GATEWAY, events));
        assertEquals("QQ 开放平台长连接握手失败", later.getMessage());
    }

    @Test
    @DisplayName("握手失败只抛 IOException、代理环节的失败留在 cause 里，不再另报一次连接失败，口令不进报错")
    void handshakeFailureKeepsProxyCause() throws Exception {
        Socks5ConnectException refused = realConnectFailure();
        try (var transport = transport()) {
            gateway.refuse = refused;
            var error = assertThrows(IOException.class, () -> transport.connect(GATEWAY, events));
            assertSame(refused, error.getCause());
            assertFalse(Socks5QqBotTransportTest.trace(error).contains(PROXY_PASSWORD));
            assertEquals(List.of(), events.endings, "握手失败时客户端也向处理器报错，不该再转给上层");
        }
    }

    @Test
    @DisplayName("握手失败原因里带口令时，抛出的异常不带这条异常链")
    void handshakeFailureNeverCarriesPassword() throws Exception {
        try (var transport = transport()) {
            gateway.refuse = new IOException("proxy said " + PROXY_PASSWORD);
            var error = assertThrows(IOException.class, () -> transport.connect(GATEWAY, events));
            assertFalse(Socks5QqBotTransportTest.trace(error).contains(PROXY_PASSWORD));
        }
    }

    @Test
    @DisplayName("等待握手时被中断：抛 InterruptedException，并取消握手")
    void interruptedHandshakeIsCancelled() throws Exception {
        try (var transport = transport()) {
            Thread.currentThread().interrupt();
            assertThrows(InterruptedException.class, () -> transport.connect(GATEWAY, events));
            assertTrue(gateway.opening.isCancelled());
            assertFalse(Thread.interrupted());
        }
    }

    // ---- 夹具 ----

    private static Socks5ConnectException realConnectFailure() throws IOException {
        try (var transport = new Socks5QqBotTransport(new Socks5ProxySettings("127.0.0.1", 1,
                "fixture-proxy-user", PROXY_PASSWORD))) {
            return assertThrows(Socks5ConnectException.class, () -> transport.send("GET",
                    URI.create("https://api.bot.qq.com/gateway/bot"), Map.of(), null));
        }
    }

    private static final class Events implements QqBotWebSocketTransport.Listener {
        final List<String> texts = new CopyOnWriteArrayList<>();
        final List<String> endings = new CopyOnWriteArrayList<>();

        @Override
        public void onText(String text) {
            texts.add(text);
        }

        @Override
        public void onClose(int code) {
            endings.add("close " + code);
        }

        @Override
        public void onFailure() {
            endings.add("failure");
        }
    }

    /**
     * 顶替核心的长连接客户端：记下握手请求，握手结果由用例给出。
     * 握手成功时先回调建立、再交出会话；握手失败时先向处理器报错，再让握手结果失败。
     * 两样都没给时握手一直不结束。
     */
    private static final class GatewayStandIn implements WebSocketClient, AutoCloseable {
        final CompletableFuture<WebSocketSession> opening = new CompletableFuture<>();
        final AtomicInteger closes = new AtomicInteger();
        volatile WebSocketSession accept;
        volatile Throwable refuse;
        volatile WebSocketHandler handler;
        volatile URI uri;
        volatile WebSocketHttpHeaders headers;
        volatile Duration handshakeTimeout;

        @Override
        public CompletableFuture<WebSocketSession> execute(WebSocketHandler handler, String uriTemplate,
                                                           Object... uriVariables) {
            throw new AssertionError("传输应按 URI 握手");
        }

        @Override
        public CompletableFuture<WebSocketSession> execute(WebSocketHandler handler, WebSocketHttpHeaders headers,
                                                           URI uri) {
            this.handler = handler;
            this.headers = headers;
            this.uri = uri;
            try {
                if (accept != null) {
                    handler.afterConnectionEstablished(accept);
                    opening.complete(accept);
                } else if (refuse != null) {
                    handler.handleTransportError(null, refuse);
                    handler.afterConnectionClosed(null, CloseStatus.NO_CLOSE_FRAME);
                    opening.completeExceptionally(refuse);
                }
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            return opening;
        }

        @Override
        public void close() {
            closes.incrementAndGet();
        }
    }

    /** 已握手的会话：Spring 会话和它底下的 Jetty 会话，记下发出的文本、关闭帧和断开。 */
    private static final class Peer {
        final List<String> written = new CopyOnWriteArrayList<>();
        final List<Callback> pending = new CopyOnWriteArrayList<>();
        final AtomicInteger disconnects = new AtomicInteger();
        final AtomicInteger closeFrames = new AtomicInteger();
        final Session jetty = (Session) Proxy.newProxyInstance(Session.class.getClassLoader(),
                new Class<?>[]{Session.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "sendText" -> {
                        written.add((String) args[0]);
                        pending.add((Callback) args[1]);
                        yield null;
                    }
                    case "disconnect" -> {
                        disconnects.incrementAndGet();
                        yield null;
                    }
                    case "close" -> {
                        closeFrames.incrementAndGet();
                        yield null;
                    }
                    case "isOpen" -> disconnects.get() == 0;
                    case "toString" -> "jetty session stand-in";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        final NativeWebSocketSession spring = (NativeWebSocketSession) Proxy.newProxyInstance(
                NativeWebSocketSession.class.getClassLoader(), new Class<?>[]{NativeWebSocketSession.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getNativeSession" -> args == null || ((Class<?>) args[0]).isInstance(jetty) ? jetty : null;
                    case "close" -> {
                        closeFrames.incrementAndGet();
                        yield null;
                    }
                    case "isOpen" -> disconnects.get() == 0;
                    case "getId" -> "peer";
                    case "toString" -> "spring session stand-in";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
