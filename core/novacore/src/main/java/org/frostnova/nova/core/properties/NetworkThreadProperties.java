package org.frostnova.nova.core.properties;

import lombok.Getter;
import lombok.Setter;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigFileOnly;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;

/**
 * 网络线程池相关配置
 * <p>
 * <b>本类只承载字段与说明，不由 Spring 直接绑定</b>：它是
 * {@code NovaCoreProperties} 的一节，配置键仍是 {@code novabot.core.network-thread.*}，
 * 绑定与装配都在那一侧。
 */
@Getter
@Setter
public class NetworkThreadProperties {
    /**
     * 线程池核心线程数，单位：线程。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("网络线程池 · 核心线程数")
    @ConfigSummary(value = "", details = false)
    @ConfigFileOnly
    private int corePoolSize = 4;

    /**
     * 线程池最大线程数，单位：线程。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("网络线程池 · 最大线程数")
    @ConfigSummary(value = "", details = false)
    @ConfigFileOnly
    private int maxPoolSize = 24;

    /**
     * 线程池任务队列容量，单位：条。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("网络线程池 · 队列容量")
    @ConfigSummary(value = "", details = false)
    @ConfigFileOnly
    private int queueCapacity = 64;

    /**
     * 非核心线程存活时间，单位：秒。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("网络线程池 · 空闲存活")
    @ConfigSummary(value = "", details = false)
    @ConfigFileOnly
    private int keepAliveSeconds = 60;
}
