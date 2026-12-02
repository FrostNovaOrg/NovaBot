package org.frostnova.nova.core.config;

import lombok.Getter;
import lombok.Setter;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigLevel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;

/**
 * 邮件相关
 */
@Getter
@Setter
public class CoreMailProperties {
    /**
     * 默认收件邮箱，改完立即生效，不必重启。
     */
    // 发件服务那几项（spring.mail.*）不在本对象里：保存时由 NovaMailService 按新值重建发件器
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("邮件告警 · 收件邮箱")
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigSummary(value = "例：name@example.com。", details = false)
    private String defaultTo;
}
