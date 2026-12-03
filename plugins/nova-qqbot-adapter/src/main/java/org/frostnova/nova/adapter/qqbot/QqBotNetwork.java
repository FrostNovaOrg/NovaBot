package org.frostnova.nova.adapter.qqbot;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.plugin.health.HealthStatus;
import org.frostnova.nova.core.plugin.proxy.Socks5ConnectException;
import org.frostnova.nova.core.plugin.proxy.Socks5ProxySettings;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * 去 QQ 开放平台的传输：按设置选用直连或经 SOCKS5 代理，设置在启动时读取一次。
 * 取令牌、接口请求、分片上传和网关长连接都经这里；发图前下载图片另走 {@link QqBotImageDownloader} 的直连客户端。
 * <p>
 * 启用代理时只持有代理传输，代理失败不改为直连；代理设置不完整或不合法时不持有任何传输，一切请求在发出前失败。
 * 本组件持有代理传输，停机时关闭它。
 */
@Slf4j
@NovaComponent
final class QqBotNetwork implements QqBotHttpTransport, QqBotWebSocketTransport {
    static final HealthStatus INVALID = HealthStatus.down("QQ 官方机器人代理设置不完整或不合法",
            "请在「服务」中核对 QQ 官方机器人代理的主机和端口，用户名与口令须同时填写或同时留空，保存后重启。",
            "unconfigured");
    static final HealthStatus UNAVAILABLE = HealthStatus.down("QQ 官方机器人代理无法启动",
            "请查看工程日志，处理后重启 NovaBot。", "unreachable");
    private static final String BLOCKED = "QQ 官方机器人代理不可用，未联网";

    private final QqBotHttpTransport http;
    private final QqBotWebSocketTransport gateway;
    private final Socks5QqBotTransport proxy;
    private final String endpoint;
    private final HealthStatus configurationProblem;
    private volatile HealthStatus proxyFailure;

    @Autowired
    QqBotNetwork(QqBotProxyProperties settings) {
        this(settings, Socks5QqBotTransport::new);
    }

    QqBotNetwork(QqBotProxyProperties settings, ProxyTransports proxies) {
        if (!settings.isEnabled()) {
            var direct = new JdkQqBotHttpTransport();
            http = direct;
            gateway = direct;
            proxy = null;
            endpoint = null;
            configurationProblem = null;
            return;
        }

        Socks5ProxySettings route = route(settings);
        Socks5QqBotTransport opened = null;
        HealthStatus problem = route == null ? INVALID : null;
        if (route != null) {
            try {
                opened = proxies.open(route);
            } catch (IOException | RuntimeException e) {
                if (mentions(e, route.password())) {
                    log.error("{}。{}", UNAVAILABLE.summary(), UNAVAILABLE.advice());
                } else {
                    log.error("{}。{}", UNAVAILABLE.summary(), UNAVAILABLE.advice(), e);
                }
                problem = UNAVAILABLE;
            }
        }
        proxy = opened;
        http = opened;
        gateway = opened;
        configurationProblem = problem;
        endpoint = route == null ? null : endpoint(route);
        if (opened != null) {
            log.info("QQ 官方机器人经 SOCKS5 代理 {} 访问开放平台（{}），发图前下载图片仍直连",
                    endpoint, route.username() == null ? "免认证" : "使用账号认证");
        }
    }

    /** 建立代理传输。缺省按开放平台的限时新建 {@link Socks5QqBotTransport}。 */
    @FunctionalInterface
    interface ProxyTransports {
        Socks5QqBotTransport open(Socks5ProxySettings proxy) throws IOException;
    }

    private static Socks5ProxySettings route(QqBotProxyProperties settings) {
        try {
            return new Socks5ProxySettings(settings.getHost(), Integer.parseInt(settings.getPort()),
                    settings.getUsername(), settings.getPassword());
        } catch (IllegalArgumentException | NullPointerException invalid) {
            // 非法的主机可能含有误粘贴的账号口令，不把原值或异常写进日志。
            log.error("{}。{}", INVALID.summary(), INVALID.advice());
            return null;
        }
    }

    /** 异常链（含附带的异常）里是否出现口令。 */
    private static boolean mentions(Throwable error, String password) {
        if (password == null) return false;
        var pending = new ArrayDeque<Throwable>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        pending.add(error);
        while (!pending.isEmpty()) {
            Throwable t = pending.remove();
            if (!seen.add(t)) continue;
            if (String.valueOf(t).contains(password)) return true;
            if (t.getCause() != null) pending.add(t.getCause());
            Collections.addAll(pending, t.getSuppressed());
        }
        return false;
    }

    private static String endpoint(Socks5ProxySettings route) {
        String host = route.host();
        return (host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host) + ":" + route.port();
    }

    @Override
    public Response send(String method, URI uri, Map<String, String> headers, String body)
            throws IOException, InterruptedException {
        QqBotHttpTransport target = http();
        try {
            Response response = target.send(method, uri, headers, body);
            proxyFailure = null;
            return response;
        } catch (IOException | RuntimeException e) {
            observe(e);
            throw e;
        }
    }

    @Override
    public Response send(HttpRequest request) throws IOException, InterruptedException {
        QqBotHttpTransport target = http();
        try {
            Response response = target.send(request);
            proxyFailure = null;
            return response;
        } catch (IOException | RuntimeException e) {
            observe(e);
            throw e;
        }
    }

    @Override
    public Connection connect(URI uri, Listener listener) throws IOException, InterruptedException {
        if (gateway == null) throw new IOException("QQ 开放平台长连接握手失败", new ConnectException(BLOCKED));
        try {
            Connection connection = gateway.connect(uri, listener);
            proxyFailure = null;
            return connection;
        } catch (IOException | RuntimeException e) {
            observe(e);
            throw e;
        }
    }

    private QqBotHttpTransport http() throws ConnectException {
        // 设置有问题时没有可用的传输，按没发出处理。
        if (http == null) throw new ConnectException(BLOCKED);
        return http;
    }

    private void observe(Exception error) {
        if (proxy != null) proxyFailure = proxyFailure(error);
    }

    /** 代理设置不完整、不合法或代理传输无法启动时返回原因；没启用代理或设置可用时返回 null。 */
    HealthStatus configurationProblem() {
        return configurationProblem;
    }

    /** 最近一次请求或握手在代理环节失败时返回该环节的说明；之后有请求成功或不在代理环节失败时清除。 */
    HealthStatus proxyProblem() {
        return configurationProblem != null ? configurationProblem : proxyFailure;
    }

    /** 从异常链提取代理故障环节，不向控制台传递原始异常。 */
    private HealthStatus proxyFailure(Throwable error) {
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        for (Throwable cause = error; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (!(cause instanceof Socks5ConnectException failure)) continue;
            String timeout = failure.isTimedOut() ? "（超时）" : "";
            return switch (failure.getStage()) {
                case PROXY_CONNECT -> HealthStatus.down("连不上代理 " + endpoint + timeout,
                        "请检查代理主机和端口，并确认 NovaBot 能连到代理服务。", "unreachable");
                case PROXY_AUTHENTICATION -> HealthStatus.down(failure.isTimedOut() ? "等待代理认证超时" : "代理拒绝了用户名或口令",
                        "请核对代理的认证方式、用户名和口令，修改设置后重启。", "unreachable");
                case TARGET_CONNECT -> HealthStatus.down("代理连不上 QQ 开放平台" + timeout,
                        "请检查代理服务器能否解析并连接 QQ 开放平台的域名。", "unreachable");
                case TARGET_TLS -> HealthStatus.down("经代理与 QQ 开放平台的 TLS 握手失败" + timeout,
                        "请检查代理出口的网络、系统时间和目标证书。", "unreachable");
                case WAITING_FOR_CONNECTION -> HealthStatus.down(failure.isTimedOut() ? "等待代理连接超时" : "等待代理连接失败",
                        "请检查代理的响应速度和并发连接数。", "unreachable");
            };
        }
        return null;
    }

    @PreDestroy
    void close() throws IOException {
        if (proxy != null) proxy.close();
    }

    @Override
    public String toString() {
        return proxy == null ? "QqBotNetwork[direct=" + (http != null) + "]" : "QqBotNetwork[proxy=" + endpoint + "]";
    }
}
