package org.frostnova.nova.adapter.qqbot;

import org.eclipse.jetty.websocket.api.Callback;
import org.eclipse.jetty.websocket.api.Session;
import org.frostnova.nova.core.config.RestTemplateConfig;
import org.frostnova.nova.core.config.Socks5ConnectException;
import org.frostnova.nova.core.config.Socks5ProxySettings;
import org.frostnova.nova.core.config.Socks5RestTemplate;
import org.frostnova.nova.core.config.Socks5WebSocketClient;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.ResponseErrorHandler;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.adapter.NativeWebSocketSession;
import org.springframework.web.socket.client.WebSocketClient;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * 经固定 SOCKS5 代理访问 QQ 开放平台的传输。限时与直连实现一致；代理失败不改为直连，目标域名交给代理解析。
 * <p>
 * 不注册为组件。创建方负责持有并在停用时关闭它，关闭会释放 HTTP 连接池和长连接客户端。
 */
final class Socks5QqBotTransport implements QqBotHttpTransport, QqBotWebSocketTransport, AutoCloseable {
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);
    static final Duration HANDSHAKE_TIMEOUT = Duration.ofSeconds(20);
    /** 长连接客户端自己按握手限时结束等待，这里只防它没有按时给出结果。 */
    private static final long HANDSHAKE_GRACE_MILLIS = 5_000;
    private static final String REQUEST_FAILED = "QQ 开放平台请求失败";
    private static final String HANDSHAKE_FAILED = "QQ 开放平台长连接握手失败";
    private static final String CLOSED = "SOCKS5 传输已关闭";

    /** 4xx、5xx 和未跟随的 3xx 都按普通回包交给调用方。 */
    private static final ResponseErrorHandler RESPONSES_AS_IS = new ResponseErrorHandler() {
        @Override
        public boolean hasError(ClientHttpResponse response) {
            return false;
        }

        @Override
        public void handleError(URI url, HttpMethod method, ClientHttpResponse response) {
            // hasError 恒为 false，不会走到这里。
        }
    };

    private final Socks5ProxySettings proxy;
    private final Duration connectTimeout;
    private final Duration requestTimeout;
    private final Duration handshakeTimeout;
    private final BiConsumer<Socks5RestTemplate, Duration> templateSetup;
    private final Socks5RestTemplate api;
    private final WebSocketClient gateway;
    private final Set<Socks5RestTemplate> uploads = ConcurrentHashMap.newKeySet();
    private final Set<GatewayConnection> connections = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    /**
     * @throws IOException 长连接客户端无法启动
     */
    Socks5QqBotTransport(Socks5ProxySettings proxy) throws IOException {
        this(proxy, CONNECT_TIMEOUT, REQUEST_TIMEOUT, HANDSHAKE_TIMEOUT, (template, timeout) -> { },
                Socks5WebSocketClient::new);
    }

    /**
     * templateSetup 在每个新建的 HTTP 模板设置完成后调用，参数是模板和它的整次限时；
     * 测试用它替换模板最底层的请求工厂。
     */
    Socks5QqBotTransport(Socks5ProxySettings proxy, Duration connectTimeout, Duration requestTimeout,
                         Duration handshakeTimeout, BiConsumer<Socks5RestTemplate, Duration> templateSetup,
                         GatewayClients gatewayClients) throws IOException {
        this.proxy = Objects.requireNonNull(proxy);
        this.connectTimeout = connectTimeout;
        this.requestTimeout = requestTimeout;
        this.handshakeTimeout = handshakeTimeout;
        this.templateSetup = templateSetup;
        this.api = template(requestTimeout);
        try {
            this.gateway = gatewayClients.open(proxy, handshakeTimeout);
        } catch (Exception e) {
            release(api);
            throw new IOException("SOCKS5 长连接客户端启动失败", masked(e));
        }
    }

    /** 建立长连接客户端。缺省使用核心的 {@link Socks5WebSocketClient}。 */
    @FunctionalInterface
    interface GatewayClients {
        WebSocketClient open(Socks5ProxySettings proxy, Duration handshakeTimeout) throws Exception;
    }

    @Override
    public Response send(String method, URI uri, Map<String, String> headers, String body)
            throws IOException, InterruptedException {
        var fields = new HttpHeaders();
        headers.forEach(fields::add);
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        return exchange(api, HttpMethod.valueOf(method), uri, fields, bytes);
    }

    @Override
    public Response send(HttpRequest request) throws IOException, InterruptedException {
        Duration timeout = request.timeout().orElse(requestTimeout);
        if (timeout.toMillis() < 1) timeout = Duration.ofMillis(1);
        var fields = new HttpHeaders();
        request.headers().map().forEach((name, values) -> values.forEach(value -> fields.add(name, value)));
        byte[] body = body(request, timeout);
        if (closed) throw new ConnectException(CLOSED);
        // 整次限时逐请求不同。单独开一个模板，用完即关，关闭也会中止仍在进行的请求。
        Socks5RestTemplate template = template(timeout);
        uploads.add(template);
        try {
            if (closed) throw new ConnectException(CLOSED);
            return exchange(template, HttpMethod.valueOf(request.method()), request.uri(), fields, body);
        } finally {
            uploads.remove(template);
            release(template);
        }
    }

    private Socks5RestTemplate template(Duration timeout) {
        Socks5RestTemplate template = RestTemplateConfig.buildProxyTemplate(proxy, connectTimeout, timeout, false);
        template.setErrorHandler(RESPONSES_AS_IS);
        templateSetup.accept(template, timeout);
        return template;
    }

    private Response exchange(Socks5RestTemplate template, HttpMethod method, URI uri, HttpHeaders headers, byte[] body)
            throws IOException, InterruptedException {
        if (closed) throw new ConnectException(CLOSED);
        try {
            // 回包读完才返回；整次限时覆盖排队、建连、发送和读取回包。
            return template.execute(uri, method, request -> {
                request.getHeaders().addAll(headers);
                if (body.length > 0) request.getBody().write(body);
            }, reply -> new Response(reply.getStatusCode().value(),
                    new String(reply.getBody().readAllBytes(), StandardCharsets.UTF_8)));
        } catch (ResourceAccessException e) {
            throw failure(e);
        } catch (RuntimeException e) {
            if (closed) throw new ConnectException(CLOSED);
            throw e;
        }
    }

    /**
     * 上层只看抛出的异常本身：未向目标发出任何字节的失败抛 {@link Socks5ConnectException}，
     * 已发出后的超时抛 {@link HttpTimeoutException}，其余抛普通 {@link IOException}。
     */
    private IOException failure(ResourceAccessException error) throws InterruptedException {
        boolean interrupted = false;
        boolean timedOut = false;
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        for (Throwable t = error; t != null && seen.add(t); t = t.getCause()) {
            if (t instanceof Socks5ConnectException connect) {
                return masked(connect) == null ? new ConnectException("经 SOCKS5 代理建立连接失败") : connect;
            }
            interrupted |= t instanceof InterruptedException || t instanceof ClosedByInterruptException;
            timedOut |= t instanceof TimeoutException || t instanceof SocketTimeoutException
                    || t instanceof HttpTimeoutException;
        }
        // Spring 在等待被中断时会重新设置中断标记。
        if (Thread.interrupted() || interrupted) {
            throw new InterruptedException("QQ 开放平台请求已中断");
        }
        if (timedOut) {
            return new HttpTimeoutException("QQ 开放平台请求超时");
        }
        // 外层异常的说明里带完整地址，分片上传的签名地址不应随异常传出。
        return new IOException(REQUEST_FAILED, masked(error.getCause()));
    }

    private static byte[] body(HttpRequest request, Duration timeout) throws IOException, InterruptedException {
        var publisher = request.bodyPublisher().orElse(null);
        if (publisher == null) return new byte[0];
        var collected = new CompletableFuture<byte[]>();
        publisher.subscribe(new Flow.Subscriber<>() {
            private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                bytes.write(chunk, 0, chunk.length);
            }

            @Override
            public void onError(Throwable failure) {
                collected.completeExceptionally(failure);
            }

            @Override
            public void onComplete() {
                collected.complete(bytes.toByteArray());
            }
        });
        byte[] bytes;
        try {
            bytes = collected.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException e) {
            throw new IOException("读取请求体失败");
        }
        long declared = publisher.contentLength();
        if (declared >= 0 && declared != bytes.length) {
            throw new IOException("请求体长度与声明不符");
        }
        return bytes;
    }

    @Override
    public Connection connect(URI uri, Listener listener) throws IOException, InterruptedException {
        if (closed) throw new IOException(HANDSHAKE_FAILED, new ConnectException(CLOSED));
        var events = new GatewayEvents(listener);
        CompletableFuture<WebSocketSession> opening;
        try {
            opening = gateway.execute(events, null, uri);
        } catch (RuntimeException e) {
            events.discard();
            throw new IOException(HANDSHAKE_FAILED, masked(e));
        }
        WebSocketSession session;
        // 握手没成功时只抛异常，不再回调上层；客户端在握手失败时也会向处理器报错。
        try {
            session = opening.get(handshakeTimeout.toMillis() + HANDSHAKE_GRACE_MILLIS, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            events.discard();
            throw new IOException(HANDSHAKE_FAILED, masked(e.getCause()));
        } catch (TimeoutException e) {
            events.discard();
            opening.cancel(false);
            throw new IOException(HANDSHAKE_FAILED, e);
        } catch (InterruptedException e) {
            events.discard();
            // 长连接客户端在取消时断开可能刚建好的会话。
            opening.cancel(false);
            throw e;
        }
        Session socket = session instanceof NativeWebSocketSession wrapper ? wrapper.getNativeSession(Session.class) : null;
        if (socket == null) {
            events.discard();
            session.close();
            throw new IOException(HANDSHAKE_FAILED);
        }
        // 客户端先回调建立再交出会话；这里再标一次，不依赖二者的先后。
        events.establish();
        var connection = new GatewayConnection(socket, events);
        connections.add(connection);
        if (closed) {
            connection.close();
            throw new IOException(HANDSHAKE_FAILED, new ConnectException(CLOSED));
        }
        return connection;
    }

    /**
     * 把收到的整条文本和连接的结束转给上层。只转握手成功之后的事件；连接结束只通知一次；
     * 握手失败或调用方主动关闭后不再通知。
     */
    private static final class GatewayEvents extends AbstractWebSocketHandler {
        private final Listener listener;
        private final AtomicBoolean ended = new AtomicBoolean();
        private volatile boolean established;
        private volatile boolean discarded;

        GatewayEvents(Listener listener) {
            this.listener = listener;
        }

        @Override
        public void afterConnectionEstablished(WebSocketSession session) {
            establish();
        }

        void establish() {
            established = true;
        }

        @Override
        protected void handleTextMessage(WebSocketSession session, TextMessage message) {
            if (established && !discarded && !ended.get()) {
                listener.onText(message.getPayload());
            }
        }

        @Override
        public void handleTransportError(WebSocketSession session, Throwable exception) {
            fail();
        }

        @Override
        public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
            // 1006 是本地对未收到关闭帧的断开所报的码，不是对端发来的关闭码。
            if (status.getCode() == CloseStatus.NO_CLOSE_FRAME.getCode()) {
                fail();
            } else if (end()) {
                listener.onClose(status.getCode());
            }
        }

        void fail() {
            if (end()) {
                listener.onFailure();
            }
        }

        void discard() {
            discarded = true;
        }

        private boolean end() {
            return established && !discarded && ended.compareAndSet(false, true);
        }
    }

    private final class GatewayConnection implements Connection {
        private final Session socket;
        private final GatewayEvents events;
        private CompletableFuture<?> sent = CompletableFuture.completedFuture(null);

        GatewayConnection(Session socket, GatewayEvents events) {
            this.socket = socket;
            this.events = events;
        }

        @Override
        public synchronized CompletionStage<?> send(String text) {
            // 同一时刻只有一条文本在途，前一条发完才发下一条。
            sent = sent.thenCompose(ignored -> {
                var done = new Callback.Completable();
                try {
                    socket.sendText(text, done);
                } catch (RuntimeException e) {
                    done.fail(e);
                }
                return done;
            });
            return sent;
        }

        /** 立即断开，不发关闭帧，也不等对端回应。 */
        @Override
        public void close() {
            events.discard();
            connections.remove(this);
            socket.disconnect();
        }

        /** 传输整体关闭时断开，并让上层按连接中断处理。 */
        void abort() {
            connections.remove(this);
            events.fail();
            socket.disconnect();
        }
    }

    /** 中止进行中的请求和长连接，释放连接池与长连接客户端。重复调用无效果。 */
    @Override
    public void close() throws IOException {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        IOException failure = null;
        for (GatewayConnection connection : connections) {
            try {
                connection.abort();
            } catch (RuntimeException e) {
                failure = collect(failure, e);
            }
        }
        for (Socks5RestTemplate template : uploads) {
            failure = collect(failure, release(template));
        }
        failure = collect(failure, release(api));
        if (gateway instanceof AutoCloseable resource) {
            try {
                resource.close();
            } catch (Exception e) {
                failure = collect(failure, e);
            }
        }
        if (failure != null) throw failure;
    }

    private static Exception release(AutoCloseable resource) {
        try {
            resource.close();
            return null;
        } catch (Exception e) {
            return e;
        }
    }

    private IOException collect(IOException failure, Exception error) {
        if (error == null) return failure;
        IOException result = failure == null ? new IOException("释放 SOCKS5 传输失败") : failure;
        Throwable safe = masked(error);
        if (safe != null) result.addSuppressed(safe);
        return result;
    }

    /** 异常链里出现代理口令时丢掉整条链，返回 null。 */
    private <T extends Throwable> T masked(T error) {
        String password = proxy.password();
        if (password == null || error == null) return error;
        var pending = new ArrayDeque<Throwable>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        pending.add(error);
        while (!pending.isEmpty()) {
            Throwable t = pending.remove();
            if (!seen.add(t)) continue;
            if (String.valueOf(t).contains(password)) return null;
            if (t.getCause() != null) pending.add(t.getCause());
            Collections.addAll(pending, t.getSuppressed());
        }
        return error;
    }

    @Override
    public String toString() {
        return "Socks5QqBotTransport[proxy=" + proxy.host() + ":" + proxy.port() + "]";
    }
}
