package org.frostnova.nova.core.properties;

import lombok.Getter;
import lombok.Setter;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;
import org.frostnova.nova.core.plugin.config.NetworkTimeouts;

/**
 * 网络相关配置
 * <p>
 * <b>本类只承载字段与说明，不由 Spring 直接绑定</b>：它是
 * {@code NovaCoreProperties} 的一节，配置键仍是 {@code novabot.core.network.*}，
 * 绑定与装配都在那一侧。
 * <p>
 * 拆成单件的理由与 {@link LogProperties} 相同：HTTP 客户端只需要这两个超时值，
 * 不需要认得控制台口令与绘图字体。
 */
@Getter
@Setter
public class NetworkProperties implements NetworkTimeouts {
    /**
     * 网络请求连接超时时间，单位：秒。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("网络请求 · 连接超时")
    @ConfigSummary(value = "", details = false)
    private int connectTimeout = 10;

    /**
     * 网络请求读取超时时间，单位：秒。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("网络请求 · 读取超时")
    @ConfigSummary(value = "", details = false)
    private int readTimeout = 60;
}
