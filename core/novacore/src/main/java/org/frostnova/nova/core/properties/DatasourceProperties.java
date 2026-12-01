package org.frostnova.nova.core.properties;

import lombok.Getter;
import lombok.Setter;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigFileOnly;
import org.frostnova.nova.core.plugin.config.ConfigFormat;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;

/**
 * 数据源相关配置
 * <p>
 * <b>本类只承载字段与说明，不由 Spring 直接绑定</b>：它是
 * {@code NovaCoreProperties} 的一节，配置键仍是 {@code novabot.core.datasource.*}，
 * 绑定与装配都在那一侧。与 {@link LiveProperties} 同形。
 * <p>
 * 单独成件是为了让本地 JSON 数据源只依赖这两项，而不必依赖整份配置——
 * 那份配置里绝大部分是控制台、绘图、推送的参数，数据源一项也用不上，
 * 依赖着它就等于把这些一并背在身上。
 */
@Getter
@Setter
public class DatasourceProperties {
    /**
     * 推送配置（JSON 文件）的路径；控制台读写的也是这个文件。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("数据源文件 · 路径")
    @ConfigSummary(value = "推送配置文件的位置，控制台读写的也是该文件。", details = false)
    @ConfigFormat(ConfigFormat.Format.PATH)
    @ConfigFileOnly
    private String jsonPath = "datasource.json";

    /**
     * JSON 文件发生变化时是否自动重载，仅使用 JSON 数据源时生效。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("数据源文件 · 自动重载")
    @ConfigSummary(value = "控制手改推送配置文件时是否自动重载；控制台保存和群内命令开关始终立即生效。", details = false)
    private boolean jsonAutoReload = true;
}
