package org.frostnova.nova.core.plugin.proxy;

import org.eclipse.jetty.client.ProxyAuthenticationProtocolHandler;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.client.Response;
import org.eclipse.jetty.client.WWWAuthenticationProtocolHandler;
import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.client.ClientUpgradeRequest;
import org.eclipse.jetty.websocket.client.JettyUpgradeListener;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.jetty.JettyWebSocketHandlerAdapter;
import org.springframework.web.socket.adapter.jetty.JettyWebSocketSession;
import org.springframework.web.socket.client.WebSocketClient;
import org.springframework.web.socket.handler.WebSocketHandlerDecorator;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.EOFException;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * 经固定 SOCKS5 代理建立长连接。一个实例可供多个处理器共用，使用完毕由创建方关闭。
 * 握手限时至少一毫秒，覆盖代理协商、TLS 和 HTTP 升级。已建立的连接没有空闲时限。
 * 收到的分片会合为整条消息，文本与二进制消息的缺省接收上限均为 1 MiB。
 */
public final class Socks5WebSocketClient implements WebSocketClient, AutoCloseable {
    public static final int DEFAULT_MAX_MESSAGE_BYTES = 1024 * 1024;
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);
    private static final Pattern IPV6_AUTHORITY = Pattern.compile("(?i)^(wss?://)(\\[[^]]+])");

    private final Socks5HttpClient http;
    private final org.eclipse.jetty.websocket.client.WebSocketClient client;
    private final long timeoutMillis;

    public Socks5WebSocketClient(Socks5ProxySettings proxy, Duration handshakeTimeout) throws Exception {
        this(proxy, handshakeTimeout, DEFAULT_MAX_MESSAGE_BYTES);
    }

    /** maxMessageBytes 限制一条消息的总字节数，文本按 UTF-8 计。 */
    public Socks5WebSocketClient(Socks5ProxySettings proxy, Duration handshakeTimeout, int maxMessageBytes) throws Exception {
        this(new Socks5HttpClient(proxy), handshakeTimeout, maxMessageBytes);
    }

    Socks5WebSocketClient(Socks5HttpClient http, Duration handshakeTimeout, int maxMessageBytes) throws Exception {
        this.timeoutMillis = handshakeTimeout.toMillis();
        if (timeoutMillis < 1 || maxMessageBytes < 1) {
            throw new IllegalArgumentException("Handshake timeout in milliseconds and message size must be positive");
        }
        this.http = http;
        http.setAddressResolutionTimeout(timeoutMillis);
        http.setConnectTimeout(timeoutMillis);
        client = new org.eclipse.jetty.websocket.client.WebSocketClient(http);
        // 同时关闭 WebSocket 和底层 HTTP 的空闲计时，心跳间隔由应用层决定。
        client.setIdleTimeout(Duration.ZERO);
        client.setMaxBinaryMessageSize(maxMessageBytes);
        client.setMaxTextMessageSize(maxMessageBytes);
        client.setStopTimeout(CLOSE_TIMEOUT.toMillis());
        try {
            client.start();
            // 401/407 和其他拒绝升级的状态一样直接交给握手请求。
            http.getProtocolHandlers().remove(WWWAuthenticationProtocolHandler.NAME);
            http.getProtocolHandlers().remove(ProxyAuthenticationProtocolHandler.NAME);
        } catch (Exception e) {
            try {
                close();
            } catch (Exception suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    @Override
    public CompletableFuture<WebSocketSession> execute(WebSocketHandler handler, String uriTemplate, Object... uriVariables) {
        // Spring 的模板解析器不接受带点分十进制尾段的 IPv6。保留方括号中的字面量，
        // 让 Spring 照常展开端口、路径和查询参数。
        var literal = IPV6_AUTHORITY.matcher(uriTemplate);
        var builder = literal.find()
                ? UriComponentsBuilder.fromUriString(literal.replaceFirst("$1{host}")).host(literal.group(2))
                : UriComponentsBuilder.fromUriString(uriTemplate);
        URI uri = builder.buildAndExpand(uriVariables).encode().toUri();
        return execute(handler, null, uri);
    }

    @Override
    public CompletableFuture<WebSocketSession> execute(WebSocketHandler handler, WebSocketHttpHeaders headers, URI uri) {
        var session = new ClientSession();
        var request = new ClientUpgradeRequest(uri);
        // 从请求入队起计时，覆盖 TCP、代理协商、TLS 和 HTTP 升级。
        request.setTimeout(timeoutMillis, TimeUnit.MILLISECONDS);
        var handshake = new UpgradeHandshake(headers == null ? HttpHeaders.EMPTY : HttpHeaders.copyOf(headers));
        try {
            var opening = client.connect(session.adapter(handler), request, handshake);
            CompletableFuture<WebSocketSession> result = opening.handle((connected, error) -> {
                Throwable failure = handshake.finish(error);
                if (failure != null) throw new CompletionException(failure);
                return session;
            });
            result.whenComplete((connected, error) -> {
                if (result.isCancelled()) {
                    opening.cancel(false);
                    // 取消可能正赶上协议升级完成、Spring 会话已经建立。
                    var upgraded = session.getNativeSession(Session.class);
                    if (upgraded != null) upgraded.disconnect();
                }
            });
            return result;
        } catch (IOException | IllegalStateException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private static final class UpgradeHandshake implements JettyUpgradeListener, Connection.Listener {
        private final HttpHeaders headers;
        private final AtomicReference<Request> waiting = new AtomicReference<>();

        UpgradeHandshake(HttpHeaders headers) {
            this.headers = headers;
        }

        @Override
        public void onHandshakeRequest(Request upgrade) {
            upgrade.headers(fields -> headers.forEach((name, values) -> {
                fields.remove(name);
                values.forEach(value -> fields.add(name, value));
            }));
            upgrade.onRequestBegin(request -> {
                var connection = (Connection) request.getConnection();
                waiting.set(request);
                connection.addEventListener(this);
                if (!connection.getEndPoint().isOpen()) onClosed(connection);
            });
        }

        @Override
        public void onClosed(Connection connection) {
            // 端点在读就绪前被重置时，主动结束等待 101 的请求。
            connection.removeEventListener(this);
            Request request = waiting.get();
            if (request != null) request.abort(new EOFException("Connection closed during WebSocket upgrade"));
        }

        @Override
        public void onHandshakeResponse(Request request, Response response) {
            detach();
        }

        Throwable finish(Throwable failure) {
            if (!detach() || failure == null) return failure;
            if (Socks5ConnectException.isTimeout(failure)) return new IOException("WebSocket upgrade timed out", failure);
            if (failure instanceof IOException) return new IOException("Connection lost during WebSocket upgrade", failure);
            return failure;
        }

        private boolean detach() {
            Request request = waiting.getAndSet(null);
            if (request == null) return false;
            ((Connection) request.getConnection()).removeEventListener(this);
            return true;
        }
    }

    private final class ClientSession extends JettyWebSocketSession {
        private final CompletableFuture<Void> closed = new CompletableFuture<>();

        ClientSession() {
            super(Map.of());
        }

        JettyWebSocketHandlerAdapter adapter(WebSocketHandler handler) {
            var callbacks = new WebSocketHandlerDecorator(handler) {
                @Override
                public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
                    closed.complete(null);
                    super.afterConnectionClosed(session, status);
                }
            };
            return new JettyWebSocketHandlerAdapter(callbacks, this);
        }

        @Override
        protected void closeInternal(CloseStatus status) throws IOException {
            if (!isOpen()) return;
            // 对端不回关闭帧时也要释放隧道。只在主动关闭时启动这只计时器。
            var deadline = http.getScheduler().schedule(getNativeSession()::disconnect,
                    CLOSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            closed.thenRun(deadline::cancel);
            super.closeInternal(status);
        }
    }

    /** 关闭此实例建立的全部会话并释放线程和代理连接。 */
    @Override
    public void close() throws Exception {
        // Jetty 管理底层客户端的启停，close 还会释放 SOCKS5 认证帧的日志过滤器。
        try (http) {
            client.close();
        }
    }
}
