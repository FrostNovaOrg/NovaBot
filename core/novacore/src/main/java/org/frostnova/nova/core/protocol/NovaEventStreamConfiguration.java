package org.frostnova.nova.core.protocol;

import org.frostnova.nova.core.properties.EventStreamProperties;
import org.frostnova.nova.core.model.EventStreamToken;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;
import org.springframework.web.socket.server.support.WebSocketHttpRequestHandler;

import java.net.InetSocketAddress;
import java.util.Map;

/**
 * 事件输出协议服务端的装配
 * <p>
 * <b>刻意不用 {@code @EnableWebSocket}。</b> 这里要装配的东西一共就一个映射，手工写出来反而清楚：
 * {@code @EnableWebSocket} 做的也正是「把 WebSocketHttpRequestHandler 挂进一个
 * SimpleUrlHandlerMapping」这件事。
 * <p>
 * 开关同理不走 {@code @ConditionalOnProperty}，直接在方法里读配置：关闭时返回一个空映射，
 * 既不占路径也不起心跳线程。
 *
 * <h2>装配方式</h2>
 * 普通的 {@code @Configuration}，由核心自身的组件扫描拾取。<b>不挂 {@code @NovaComponent}</b>——
 * 核心不是插件，事件输出是它自带的能力，装配也就不该绕经按约定只给插件用的那个注解。
 */
@Slf4j
@Configuration
public class NovaEventStreamConfiguration implements DisposableBean, SmartLifecycle {
    /**
     * 映射优先级。取一个比默认映射靠前的值，避免路径被通配的静态资源处理器抢走
     */
    private static final int ORDER = 1;

    private NovaEventEndpoint endpoint;

    private volatile boolean running;

    private final EventStreamStatus status = new EventStreamStatus();

    /**
     * 解析事件输出配置，按现行键 {@code novabot.core.event-stream} 绑出。
     * @param environment 运行环境
     * @return 解析后的配置
     */
    @Bean
    public EventStreamProperties eventStreamProperties(Environment environment) {
        EventStreamProperties properties = new EventStreamProperties();
        Binder binder = Binder.get(environment);
        binder.bind(EventStreamProperties.PREFIX, Bindable.ofInstance(properties));
        return properties;
    }

    /**
     * 事件输出此刻的运行情况，控制台连接页读它
     * @return 运行情况
     */
    @Bean
    public EventStreamStatus eventStreamStatus() {
        return status;
    }

    /**
     * 编号与回补中枢
     * <p>
     * 无论开关是否打开都建出来：它不占线程、不占端口，广播器持有它即可，
     * 免得下游到处判空。
     * @param properties 配置
     * @return 事件流
     */
    @Bean
    public NovaEventStream novaEventStream(EventStreamProperties properties) {
        return new NovaEventStream(properties.getBufferSize());
    }

    /**
     * 事件输出端点的路径映射
     * @param properties 配置
     * @param stream 事件流
     * @param tokenService 只读口令校验
     * @param accessTokens 访问令牌，外壳注册了才有；没有时首帧只认只读口令
     * @return 路径映射，未启用时为空映射
     */
    @Bean
    public HandlerMapping novaEventStreamHandlerMapping(EventStreamProperties properties, NovaEventStream stream,
                                                        EventStreamTokenService tokenService,
                                                        ObjectProvider<EventStreamAccessTokens> accessTokens) {
        java.util.List<EventStreamAccessTokens> registered = accessTokens.orderedStream().toList();
        if (registered.size() > 1) {
            // 认哪一份都说不清，就一份也不认：首帧只认只读口令，比认错一份稳妥
            log.error("事件输出: 访问令牌的实现登记了 {} 份, 本次首帧只认只读口令", registered.size());
        }
        return novaEventStreamHandlerMapping(properties, stream, tokenService,
                registered.size() == 1 ? registered.get(0) : null);
    }

    /**
     * 只认只读口令的那一种
     * @param properties 配置
     * @param stream 事件流
     * @param tokenService 只读口令校验
     * @return 路径映射，未启用时为空映射
     */
    public HandlerMapping novaEventStreamHandlerMapping(EventStreamProperties properties, NovaEventStream stream,
                                                        EventStreamTokenService tokenService) {
        return novaEventStreamHandlerMapping(properties, stream, tokenService, (EventStreamAccessTokens) null);
    }

    HandlerMapping novaEventStreamHandlerMapping(EventStreamProperties properties, NovaEventStream stream,
                                                 EventStreamTokenService tokenService,
                                                 EventStreamAccessTokens accessTokens) {
        if (!properties.isEnabled()) {
            status.state(EventStreamStatus.State.OFF);
            return new SimpleUrlHandlerMapping(Map.of(), ORDER);
        }

        EventHandshakeOrigins origins;
        try {
            origins = new EventHandshakeOrigins(properties.getAllowedOrigins(), status);
        } catch (IllegalArgumentException e) {
            status.state(EventStreamStatus.State.PAUSED);
            log.error("事件输出暂停：页面来源配置格式不合，请在控制台设置中修改 {}.allowed-origins 后重启",
                    EventStreamProperties.PREFIX);
            return new SimpleUrlHandlerMapping(Map.of(), ORDER);
        }
        endpoint = new NovaEventEndpoint(stream, tokenService, accessTokens, NovaEventEndpoint.Timings.DEFAULT,
                properties);

        WebSocketHttpRequestHandler handler = new WebSocketHttpRequestHandler(endpoint, new DefaultHandshakeHandler());
        handler.getHandshakeInterceptors().add(new LoopbackOnly());
        handler.getHandshakeInterceptors().add(new NoCredentialsInHandshake());
        handler.getHandshakeInterceptors().add(origins);
        handler.getHandshakeInterceptors().add(endpoint.connectionLimits());

        status.state(EventStreamStatus.State.RUNNING);
        log.info("事件输出已启用, 路径 {}, 需在连接后首帧出示只读口令", properties.getPath());
        if (tokenService.list().stream().noneMatch(EventStreamToken::active)) {
            log.warn("事件输出客户端请在控制台「设置 → 访问令牌 → 外部面板只读口令」签发只读口令并在连接后首帧发送；"
                    + "浏览器面板还需在 " + EventStreamProperties.PREFIX + ".allowed-origins 填写页面来源后重启；"
                    + "require-token: false 也按 true 运行，连接地址和握手头中不填写口令");
        }
        return new SimpleUrlHandlerMapping(Map.of(properties.getPath(), handler), ORDER);
    }

    @Override
    public void destroy() {
        if (endpoint != null) {
            endpoint.shutdown();
        }
    }

    @Override
    public void start() {
        if (endpoint != null) {
            endpoint.startHeartbeats();
        }
        running = true;
    }

    @Override
    public void stop() {
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return StandbyPhases.AFTER_GATE;
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    /**
     * 只放行来自本机回环地址的握手
     * <p>
     * 判据取自 {@code getRemoteAddress()}。原意是「只看 TCP 对端，不看请求头」——
     * 因为 {@code X-Forwarded-For} 这类头客户端可以随便写，拿它做访问控制等于没做。
     * <p>
     * 🔴 <b>但「不看请求头」这句话有前提，2026-08-13 生产上被推翻过一次。</b>
     * 本程序若开着 {@code server.forward-headers-strategy}（配置控制台的登录锁定
     * 与 https 判定要它），Spring 会用 {@code X-Forwarded-For}
     * <b>改写 {@code getRemoteAddress()}</b>——于是这道判据看到的不再是 TCP 对端，
     * 而是那个头里写的地址。
     * <p>
     * 后果是<b>反直觉的</b>：反代若把 {@code X-Forwarded-*} 送下来，
     * 这道判据看到真实客户端 IP，于是<b>把反代自己挡在门外</b>，
     * 症状是握手回一个<b>空的 200</b>（不是 401、不是 403）。
     * 正确做法是让反代<b>剥掉</b> {@code X-Forwarded-*}（见 {@code dist/templates/Caddyfile}），
     * 让这里如实看到回环，再由首帧口令充当真正的门。
     * <p>
     * ⚠️ 所以这道判据<b>不是</b>在开了 forwarded 策略时仍然可信的来源判据：
     * 它的可信度取决于反代有没有剥头。**要真正的门，靠 {@code require-token}。**
     * <p>
     * 这道拦截与 {@code server.address} 相互独立：把监听地址放开是为了对外提供推送接口，
     * 不等于愿意把观众昵称、uid 与消费金额一并放出去。
     */
    private static class LoopbackOnly implements HandshakeInterceptor {
        @Override
        public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                       WebSocketHandler handler, Map<String, Object> attributes) {
            InetSocketAddress remote = request.getRemoteAddress();
            if (remote != null && remote.getAddress() != null && remote.getAddress().isLoopbackAddress()) {
                return true;
            }

            log.warn("拒绝了来自 {} 的事件输出连接: 只接受本机连接, 跨机访问请建立 SSH 隧道", remote);
            return false;
        }

        @Override
        public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler handler, Exception exception) {
        }
    }
}
