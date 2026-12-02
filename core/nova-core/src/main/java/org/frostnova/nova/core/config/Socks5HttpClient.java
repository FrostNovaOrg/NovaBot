package org.frostnova.nova.core.config;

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
import org.eclipse.jetty.http.HttpCookieStore;
import org.eclipse.jetty.io.ClientConnectionFactory;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.io.RetainableByteBuffer;
import org.eclipse.jetty.io.WriteFlusher;
import org.eclipse.jetty.util.Promise;
import org.slf4j.LoggerFactory;
import org.slf4j.Marker;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Jetty 的默认传输为 HTTP/1.1，每个实例持有自己的 SOCKS5 认证和连接池。 */
final class Socks5HttpClient extends HttpClient {
    final Socks5ProxySettings settings;
    private final Socks5Proxy proxy;
    private final TurboFilter wireLogFilter;
    private volatile boolean closed;

    Socks5HttpClient(Socks5ProxySettings settings) {
        this.settings = settings;
        proxy = new Socks5Proxy(settings.host(), settings.port()) {
            @Override
            public boolean matches(Origin origin) {
                // Jetty 默认会直连与代理同址的目标；这里所有目标都必须经 SOCKS5。
                return true;
            }

            @Override
            public ClientConnectionFactory newClientConnectionFactory(ClientConnectionFactory target) {
                var socks = super.newClientConnectionFactory(target);
                return (endPoint, context) -> {
                    // Jetty 会把建连结果包一层，用于轮试代理的多个 IP 地址。
                    Object result = context.get(Connection.PROMISE_CONTEXT_KEY);
                    while (result instanceof Promise.Wrapper<?> wrapper) result = wrapper.getWrapped();
                    if (result instanceof ConnectAttempt attempt) attempt.attach(endPoint);
                    var destination = (Destination) context.get(Destination.CONTEXT_KEY);
                    return socks.newConnection(Socks5Ipv6EndPoint.forTarget(endPoint, destination.getOrigin()), context);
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
        var attempt = new ConnectAttempt();
        var timer = getScheduler().schedule(() -> attempt.failed(new TimeoutException("connection timed out")),
                getConnectTimeout(), TimeUnit.MILLISECONDS);
        attempt.whenComplete((connection, failure) -> {
            timer.cancel();
            if (failure == null) {
                promise.succeeded(connection);
            } else {
                EndPoint endPoint = attempt.endPoint;
                if (endPoint != null) endPoint.close(failure);
                String stage = endPoint == null ? "Cannot connect to SOCKS5 proxy " : "SOCKS5 tunnel via ";
                promise.failed(new IOException(stage + proxy.getAddress().asString() + ": " + failure, failure));
            }
        });
        try {
            super.newConnection(destination, attempt);
        } catch (RuntimeException e) {
            attempt.failed(e);
        }
    }

    private static final class ConnectAttempt extends Promise.Completable<Connection> {
        private volatile EndPoint endPoint;

        void attach(EndPoint endPoint) throws IOException {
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

    @Override
    public void close() throws Exception {
        closed = true;
        try {
            super.close();
        } finally {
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
