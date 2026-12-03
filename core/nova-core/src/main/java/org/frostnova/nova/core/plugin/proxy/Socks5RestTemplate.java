package org.frostnova.nova.core.plugin.proxy;

import org.eclipse.jetty.util.ExceptionUtil;
import org.springframework.http.client.JettyClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** 走固定 SOCKS5 代理的模板。关闭时一并释放限时请求用到的连接池。 */
public final class Socks5RestTemplate extends RestTemplate implements AutoCloseable {
    private final Socks5HttpClient client;
    private final Map<Duration, Socks5RestTemplate> timedTemplates = new HashMap<>();
    private final boolean followRedirects;
    private boolean closed;

    Socks5RestTemplate(Socks5HttpClient client, Duration connectTimeout, Duration readTimeout) {
        this(client, connectTimeout, readTimeout, true);
    }

    Socks5RestTemplate(Socks5HttpClient client, Duration connectTimeout, Duration readTimeout, boolean followRedirects) {
        this.followRedirects = followRedirects;
        if (connectTimeout.toMillis() < 1 || readTimeout.toMillis() < 1) {
            throw new IllegalArgumentException("SOCKS5 client timeouts must be at least one millisecond");
        }
        this.client = client;
        // 预签名上传可能要求省略 Content-Type，保留调用方的选择。
        client.setDefaultRequestContentType(null);
        var factory = new JettyClientHttpRequestFactory(client);
        factory.setConnectTimeout(connectTimeout);
        client.setAddressResolutionTimeout(connectTimeout.toMillis());
        // Jetty 的逐请求限时也管响应体。让 Spring 等待这个结果，避免它的独立计时器
        // 在排队建连时先返回普通读超时，留下仍有机会发送的请求。
        client.setRequestTimeoutMillis(readTimeout.toMillis());
        factory.setReadTimeout(Long.MAX_VALUE);
        client.setIdleTimeout(Math.max(client.getIdleTimeout(), readTimeout.toMillis()));
        setRequestFactory(factory);
        getInterceptors().add(new ProxyRedirects(client, readTimeout, followRedirects));
    }

    /**
     * 经指定 SOCKS5 代理发送请求。连接限时与整次请求的读限时均至少为一毫秒。
     * 返回的模板可直接传给 HttpUtil，由调用方在停用时关闭。
     */
    public static Socks5RestTemplate buildProxyTemplate(Socks5ProxySettings proxy,
                                                       Duration connectTimeout, Duration readTimeout) {
        return buildProxyTemplate(proxy, connectTimeout, readTimeout, true);
    }

    /** followRedirects 为 false 时，调用方直接收到原站的跳转响应。 */
    public static Socks5RestTemplate buildProxyTemplate(Socks5ProxySettings proxy, Duration connectTimeout,
                                                       Duration readTimeout, boolean followRedirects) {
        return new Socks5RestTemplate(new Socks5HttpClient(proxy), connectTimeout, readTimeout, followRedirects);
    }

    /** 为限时取图复用同一代理下的独立连接池，随主模板关闭。 */
    public synchronized RestTemplate withTimeout(Duration timeout) {
        if (closed) throw new IllegalStateException("SOCKS5 client is closed");
        return timedTemplates.computeIfAbsent(timeout,
                t -> buildProxyTemplate(client.settings, t, t, followRedirects));
    }

    @Override
    public synchronized void close() throws Exception {
        if (closed) return;
        closed = true;
        var failures = new ExceptionUtil.MultiException();
        timedTemplates.values().forEach(template -> failures.callAndCatch(template::close));
        timedTemplates.clear();
        failures.callAndCatch(client::close);
        failures.ifExceptionThrow();
    }
}
