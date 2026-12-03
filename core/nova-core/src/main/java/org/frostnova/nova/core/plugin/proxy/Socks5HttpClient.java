package org.frostnova.nova.core.plugin.proxy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.turbo.TurboFilter;
import ch.qos.logback.core.spi.FilterReply;
import org.eclipse.jetty.client.Connection;
import org.eclipse.jetty.client.Destination;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.client.Origin;
import org.eclipse.jetty.client.Request;
import org.eclipse.jetty.client.Socks5;
import org.eclipse.jetty.client.Socks5Proxy;
import org.eclipse.jetty.client.transport.HttpClientTransportOverHTTP;
import org.eclipse.jetty.client.transport.HttpConversation;
import org.eclipse.jetty.client.transport.HttpRequest;
import org.eclipse.jetty.http.HttpCookieStore;
import org.eclipse.jetty.io.ClientConnectionFactory;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.io.NegotiatingClientConnection;
import org.eclipse.jetty.io.RetainableByteBuffer;
import org.eclipse.jetty.io.WriteFlusher;
import org.eclipse.jetty.io.ssl.SslConnection;
import org.eclipse.jetty.io.ssl.SslHandshakeListener;
import org.eclipse.jetty.util.Promise;
import org.frostnova.nova.core.plugin.proxy.Socks5ConnectException.Stage;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;

import java.io.IOException;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.channels.AsynchronousCloseException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Jetty 的默认传输为 HTTP/1.1，每个实例持有自己的 SOCKS5 认证和连接池。 */
final class Socks5HttpClient extends HttpClient {
    final Socks5ProxySettings settings;
    private final Socks5AuthenticationCooldown cooldown;
    private final Socks5AuthenticationCooldown.Account account;
    private final Set<ConnectAttempt> connecting = ConcurrentHashMap.newKeySet();
    private final TurboFilter wireLogFilter;
    private long requestTimeoutMillis = Long.MAX_VALUE;
    private volatile boolean closed;

    Socks5HttpClient(Socks5ProxySettings settings) {
        this(settings, Socks5AuthenticationCooldown.SHARED);
    }

    Socks5HttpClient(Socks5ProxySettings settings, Socks5AuthenticationCooldown cooldown) {
        super(new HttpClientTransportOverHTTP() {
            @Override
            public void connect(SocketAddress address, Map<String, Object> context) {
                // Jetty 轮试代理的下一个 IP 时重新从拨号开始。
                var result = new AddressAttempt(context);
                if (!result.attempt.allowConnection()) return;
                result.attempt.endPoint = null;
                // 一个 IP 的协议错误和端点关闭可能同时到。只转交一次结果，
                // 旧端点的回调也应继续使用自己的建连上下文。
                var addressContext = new ConcurrentHashMap<>(context);
                addressContext.put(Connection.PROMISE_CONTEXT_KEY, result);
                super.connect(address, addressContext);
            }
        });
        this.settings = settings;
        this.cooldown = cooldown;
        account = settings.username() == null ? null : new Socks5AuthenticationCooldown.Account(settings);
        var proxy = new Socks5Proxy(settings.host(), settings.port()) {
            @Override
            public boolean matches(Origin origin) {
                // Jetty 默认会直连与代理同址的目标；这里所有目标都必须经 SOCKS5。
                return true;
            }

            @Override
            public ClientConnectionFactory newClientConnectionFactory(ClientConnectionFactory target) {
                var socks = super.newClientConnectionFactory((endPoint, context) -> {
                    if (endPoint instanceof SslConnection.SslEndPoint tls) {
                        return new TargetTlsHandshake(tls, getExecutor(), target, context);
                    }
                    return target.newConnection(endPoint, context);
                });
                return (endPoint, context) -> {
                    var destination = (Destination) context.get(Destination.CONTEXT_KEY);
                    var result = (AddressAttempt) context.get(Connection.PROMISE_CONTEXT_KEY);
                    var tunnel = new Socks5TunnelEndPoint(endPoint, destination.getOrigin(), result,
                            result.attempt::authenticationReply);
                    result.attempt.attach(tunnel);
                    return socks.newConnection(tunnel, context);
                };
            }
        };
        if (settings.username() != null) {
            proxy.removeAuthenticationFactory(Socks5.NoAuthenticationFactory.METHOD);
            proxy.putAuthenticationFactory(new Socks5.UsernamePasswordAuthenticationFactory(
                    settings.username(), settings.password(), StandardCharsets.UTF_8));
            wireLogFilter = new CredentialFrameFilter();
        } else {
            wireLogFilter = null;
        }
        getProxyConfiguration().addProxy(proxy);
        setHttpCookieStore(new HttpCookieStore.Empty());
        setUserAgentField(null);
        setFollowRedirects(false);
    }

    @Override
    protected void doStart() throws Exception {
        if (closed) throw new IllegalStateException("SOCKS5 client is closed");
        super.doStart();
        // Spring 侧统一处理 gzip / deflate，避免 Jetty 再加 Accept-Encoding 或重复解压。
        getContentDecoderFactories().clear();
        if (wireLogFilter != null && LoggerFactory.getILoggerFactory() instanceof LoggerContext context) {
            wireLogFilter.setContext(context);
            wireLogFilter.start();
            context.addTurboFilter(wireLogFilter);
        }
    }

    void setRequestTimeoutMillis(long timeout) {
        requestTimeoutMillis = timeout;
    }

    @Override
    public Request newRequest(URI uri) {
        return new ProxyRequest(uri);
    }

    private final class ProxyRequest extends HttpRequest {
        private Throwable queuedFailure;

        ProxyRequest(URI uri) {
            super(Socks5HttpClient.this, new HttpConversation(), uri);
        }

        @Override
        public Request timeout(long timeout, TimeUnit unit) {
            return super.timeout(Math.min(unit.toMillis(timeout), requestTimeoutMillis), TimeUnit.MILLISECONDS);
        }

        @Override
        public CompletableFuture<Boolean> abort(Throwable failure) {
            if (failure instanceof Socks5ConnectException || Socks5ConnectException.isTimeout(failure)) {
                failure = classifyAbort(failure);
            }
            return super.abort(failure);
        }

        private synchronized Throwable classifyAbort(Throwable failure) {
            // 请求和连接的两个计时器可同时到期。只有仍能从队列取回、且从未分到连接的
            // 请求可报告为未发送；取回也阻止另一条刚建好的连接在此刻发送它。
            if (queuedFailure != null) return queuedFailure;
            var exchange = getConversation().getExchanges().peekLast();
            if (exchange != null && getConnection() == null && exchange.getHttpDestination().remove(exchange)) {
                queuedFailure = failure instanceof Socks5ConnectException ? failure
                        : new Socks5ConnectException(pendingStage(exchange.getHttpDestination()), settings, failure);
                return queuedFailure;
            }
            return failure instanceof Socks5ConnectException ? new IOException(failure.getMessage()) : failure;
        }
    }

    @Override
    public Origin createOrigin(Request request, Origin.Protocol protocol) {
        Origin origin = super.createOrigin(request, protocol);
        // Jetty 默认把池键里的主机名转成小写；CONNECT 的域名取自这个池键。
        if (origin.getAddress().getHost().equals(request.getHost())) return origin;
        return new Origin(origin.getScheme(), new Origin.Address(request.getHost(), origin.getAddress().getPort()),
                origin.getTag(), protocol, origin.getTransport());
    }

    @Override
    public void newConnection(Destination destination, Promise<Connection> promise) {
        // Jetty 的 TCP connectTimeout 在 TCP 接通后就停止。到隧道（含 TLS）可用之前共用一份限时。
        var attempt = new ConnectAttempt(destination);
        connecting.add(attempt);
        attempt.whenComplete((connection, failure) -> {
            if (account != null) cooldown.finished(account, attempt);
            try {
                if (failure == null) {
                    promise.succeeded(connection);
                } else {
                    var classified = failure instanceof Socks5ConnectException refusal ? refusal
                            : new Socks5ConnectException(attempt.stage(), settings, failure);
                    EndPoint endPoint = attempt.endPoint;
                    if (endPoint != null) endPoint.close(classified);
                    promise.failed(classified);
                }
            } finally {
                connecting.remove(attempt);
            }
        });
        try {
            if (!attempt.allowConnection()) return;
            var timer = getScheduler().schedule(() -> attempt.failed(new TimeoutException("connection timed out")),
                    getConnectTimeout(), TimeUnit.MILLISECONDS);
            attempt.whenComplete((connection, failure) -> timer.cancel());
            super.newConnection(destination, attempt);
        } catch (RuntimeException e) {
            attempt.failed(e);
        }
    }

    // 同一目标的排队请求尚未分到具体连接。仅当在建连接的环节一致时才报告该环节。
    private Stage pendingStage(Destination destination) {
        Stage stage = null;
        for (var attempt : connecting) {
            if (attempt.destination != destination) continue;
            Stage current = attempt.stage();
            if (stage != null && stage != current) return Stage.WAITING_FOR_CONNECTION;
            stage = current;
        }
        return stage == null ? Stage.WAITING_FOR_CONNECTION : stage;
    }

    private static final class AddressAttempt extends Promise.Completable<Connection> {
        private final ConnectAttempt attempt;

        @SuppressWarnings("unchecked")
        AddressAttempt(Map<String, Object> context) {
            var addressPromise = (Promise<Connection>) context.get(Connection.PROMISE_CONTEXT_KEY);
            Promise<?> wrapped = addressPromise;
            while (wrapped instanceof Promise.Wrapper<?> wrapper) wrapped = wrapper.getWrapped();
            attempt = (ConnectAttempt) wrapped;
            Promise.completeWith(addressPromise, this);
        }
    }

    private final class ConnectAttempt extends Promise.Completable<Connection> {
        private final Destination destination;
        private volatile Socks5TunnelEndPoint endPoint;

        ConnectAttempt(Destination destination) {
            this.destination = destination;
        }

        boolean allowConnection() {
            if (isDone()) return false;
            if (account == null) return true;
            if (closed) {
                failed(new AsynchronousCloseException());
                return false;
            }
            if (cooldown.allow(account, this)) return true;
            // 与 Jetty 对 RFC 1929 拒绝应答的诊断一致。
            failed(new Socks5ConnectException(Stage.PROXY_AUTHENTICATION, settings,
                    new IOException("SOCK5 username/password authentication failure")));
            return false;
        }

        void authenticationReply(int status) {
            if (isDone()) return;
            if (status == 0) cooldown.authenticated(account);
            else cooldown.rejected(account, this);
        }

        Stage stage() {
            var tunnel = endPoint;
            return tunnel == null ? Stage.PROXY_CONNECT : tunnel.stage();
        }

        void attach(Socks5TunnelEndPoint endPoint) throws IOException {
            this.endPoint = endPoint;
            if (isDone()) {
                endPoint.close();
                throw new SocketTimeoutException("SOCKS5 connection timed out");
            }
        }

        @Override
        public void succeeded(Connection connection) {
            if (!complete(connection)) connection.close();
        }
    }

    /** TLS 校验完成后才交给 HTTP 连接池，以免把发送请求与 TLS 握手算在同一阶段。 */
    private static final class TargetTlsHandshake extends NegotiatingClientConnection implements SslHandshakeListener {
        TargetTlsHandshake(SslConnection.SslEndPoint tls, Executor executor, ClientConnectionFactory target,
                           Map<String, Object> context) {
            super(tls, executor, tls.getSslConnection().getSSLEngine(), target, context);
            tls.getSslConnection().addHandshakeListener(this);
        }

        @Override
        public void handshakeSucceeded(Event event) {
            completed("http/1.1");
        }
    }

    @Override
    public void close() throws Exception {
        closed = true;
        try {
            super.close();
        } finally {
            // DNS 尚未返回时，停止客户端也会停掉建连计时器。释放该连接占用的认证探测。
            if (account != null) connecting.forEach(attempt -> attempt.failed(new AsynchronousCloseException()));
            if (wireLogFilter != null && wireLogFilter.getContext() instanceof LoggerContext context) {
                context.getTurboFilterList().remove(wireLogFilter);
                wireLogFilter.stop();
            }
        }
    }

    /** Jetty 在 DEBUG 级别会打印写出的字节和追加到缓冲区的字节，二者都可能含认证帧。 */
    private static final class CredentialFrameFilter extends TurboFilter {
        @Override
        public FilterReply decide(Marker marker, Logger logger, Level level, String format, Object[] args, Throwable t) {
            if (level != Level.DEBUG) return FilterReply.NEUTRAL;
            String name = logger.getName();
            return name.equals(WriteFlusher.class.getName()) || name.equals(RetainableByteBuffer.DynamicCapacity.class.getName())
                    ? FilterReply.DENY : FilterReply.NEUTRAL;
        }
    }
}
