package org.frostnova.nova.bilibili.config;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.frostnova.nova.bilibili.exception.NetworkException;
import org.frostnova.nova.core.config.RestTemplateConfig;
import org.frostnova.nova.core.config.Socks5ConnectException;
import org.frostnova.nova.core.config.Socks5ProxySettings;
import org.frostnova.nova.core.config.Socks5RestTemplate;
import org.frostnova.nova.core.config.Socks5WebSocketClient;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.plugin.health.HealthStatus;
import org.frostnova.nova.core.properties.LogProperties;
import org.frostnova.nova.core.properties.NetworkProperties;
import org.frostnova.nova.core.util.HttpUtil;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.util.function.SingletonSupplier;
import org.springframework.web.socket.client.WebSocketClient;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;

import java.time.Duration;
import java.util.function.Supplier;

/** 监听和发言共用传输客户端，各账号仍自行管理登录态。代理设置在启动时读取一次。 */
@Slf4j
@NovaComponent
public class BilibiliNetworkClients {
    private static final HealthStatus INVALID = HealthStatus.down("B 站代理设置不完整或不合法",
            "请在「服务」中核对代理主机和端口，用户名与口令须同时填写或同时留空，保存后重启。", "unconfigured");

    private final HttpUtil http;
    private final Supplier<WebSocketClient> standardSocket = SingletonSupplier.of(StandardWebSocketClient::new);
    private final Socks5RestTemplate proxyTemplate;
    private final Socks5WebSocketClient proxySocket;
    private final String endpoint;
    private final HealthStatus configurationProblem;

    @Autowired
    public BilibiliNetworkClients(NovaBilibiliProperties bilibili, NetworkProperties network, HttpUtil direct,
                                  @Qualifier("networkThreadPool") ThreadPoolTaskExecutor executor,
                                  LogProperties logging) throws Exception {
        var config = bilibili.getNetwork().getProxy();
        Socks5ProxySettings proxy = settings(config);
        configurationProblem = config.isEnabled() && proxy == null ? INVALID : null;
        if (proxy == null) {
            http = config.isEnabled() ? null : direct;
            proxyTemplate = null;
            proxySocket = null;
            endpoint = null;
            return;
        }

        String host = proxy.host();
        endpoint = (host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host) + ":" + proxy.port();
        Duration connect = Duration.ofSeconds(network.getConnectTimeout());
        proxyTemplate = RestTemplateConfig.buildProxyTemplate(proxy, connect, Duration.ofSeconds(network.getReadTimeout()));
        try {
            proxySocket = new Socks5WebSocketClient(proxy, connect);
        } catch (Exception startupFailure) {
            try {
                proxyTemplate.close();
            } catch (Exception closingFailure) {
                startupFailure.addSuppressed(closingFailure);
            }
            throw startupFailure;
        }
        http = new HttpUtil(executor, proxyTemplate, logging);
        log.info("B 站经 SOCKS5 代理 {}（{}）", endpoint, proxy.username() == null ? "免认证" : "使用账号认证");
    }

    /** 提供显式传入 HTTP 客户端的构造方式，长连接仍按需使用标准客户端。 */
    public BilibiliNetworkClients(HttpUtil direct) {
        configurationProblem = null;
        http = direct;
        proxyTemplate = null;
        proxySocket = null;
        endpoint = null;
    }

    private static Socks5ProxySettings settings(NovaBilibiliProperties.Proxy config) {
        if (!config.isEnabled()) return null;
        try {
            return new Socks5ProxySettings(config.getHost(), Integer.parseInt(config.getPort()),
                    config.getUsername(), config.getPassword());
        } catch (IllegalArgumentException invalid) {
            // 非法的主机可能含有误粘贴的账号口令，不把原值或异常写进日志。
            log.error("{}。{}", INVALID.summary(), INVALID.advice());
            return null;
        }
    }

    public HttpUtil http() {
        requireConfigured();
        return http;
    }

    public WebSocketClient webSocket() {
        requireConfigured();
        return proxySocket == null ? standardSocket.get() : proxySocket;
    }

    public void requireConfigured() {
        if (configurationProblem != null) throw new NetworkException(INVALID.summary() + "。" + INVALID.advice());
    }

    public HealthStatus configurationProblem() {
        return configurationProblem;
    }

    /** 从 HTTP 或 WebSocket 的异常链提取故障环节，不向控制台传递原始异常。 */
    public HealthStatus proxyFailure(Throwable error) {
        if (proxySocket == null) return configurationProblem;
        Socks5ConnectException failure = findProxyFailure(error);
        if (failure == null) return null;
        String timeout = failure.isTimedOut() ? "（超时）" : "";
        return switch (failure.getStage()) {
            case PROXY_CONNECT -> HealthStatus.down("连不上代理 " + endpoint + timeout,
                    "请检查代理主机和端口，并确认 NovaBot 能连到代理服务。", "unreachable");
            case PROXY_AUTHENTICATION -> HealthStatus.down(failure.isTimedOut() ? "等待代理认证超时" : "代理拒绝了用户名或口令",
                    "请核对代理的认证方式、用户名和口令，修改设置后重启。", "unreachable");
            case TARGET_CONNECT -> HealthStatus.down("代理连不上 B 站目标" + timeout,
                    "请检查代理服务器能否解析并连接 B 站目标域名。", "unreachable");
            case TARGET_TLS -> HealthStatus.down("经代理与 B 站的 TLS 握手失败" + timeout,
                    "请检查代理出口的网络、系统时间和目标证书。", "unreachable");
            case WAITING_FOR_CONNECTION -> HealthStatus.down(failure.isTimedOut() ? "等待代理连接超时" : "等待代理连接失败",
                    "请检查代理的响应速度和并发连接数。", "unreachable");
        };
    }

    public static Socks5ConnectException findProxyFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof Socks5ConnectException failure) return failure;
        }
        return null;
    }

    @PreDestroy
    public void close() throws Exception {
        try (proxyTemplate; proxySocket) {
            // 两种客户端都要关闭，即使其中一项关闭失败。
        }
    }
}
