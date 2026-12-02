package org.frostnova.nova.core.config;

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
    private boolean closed;

    Socks5RestTemplate(Socks5HttpClient client, Duration connectTimeout, Duration readTimeout) {
        if (connectTimeout.toMillis() < 1 || readTimeout.toMillis() < 1) {
            throw new IllegalArgumentException("SOCKS5 client timeouts must be at least one millisecond");
        }
        this.client = client;
        var factory = new JettyClientHttpRequestFactory(client);
        factory.setConnectTimeout(connectTimeout);
        client.setAddressResolutionTimeout(connectTimeout.toMillis());
        factory.setReadTimeout(readTimeout);
        client.setIdleTimeout(Math.max(client.getIdleTimeout(), readTimeout.toMillis()));
        setRequestFactory(factory);
        getInterceptors().add(new ProxyRedirects(client, readTimeout));
    }

    /** 为限时取图复用同一代理下的独立连接池，随主模板关闭。 */
    public synchronized RestTemplate withTimeout(Duration timeout) {
        if (closed) throw new IllegalStateException("SOCKS5 client is closed");
        return timedTemplates.computeIfAbsent(timeout, t -> RestTemplateConfig.buildProxyTemplate(client.settings, t, t));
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
