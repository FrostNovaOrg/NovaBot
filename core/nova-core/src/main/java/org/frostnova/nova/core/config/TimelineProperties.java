package org.frostnova.nova.core.config;

import lombok.Getter;
import lombok.Setter;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;

/**
 * 事件时间线
 * <p>
 * 「刚才那条推了吗」「昨晚为什么没推」这类问题的答案，按日记在
 * {@code timeline/YYYY-MM-DD.jsonl} 里。
 */
@Getter
@Setter
public class TimelineProperties {
    /**
     * 事件时间线的保留天数，单位：天，含当天，设为 0 或负数不自动清理。时间线是排障线索，要长期保存的场次数据在 sessions.jsonl 里，不会被删。
     */
    // 两周之前「某条推送失败过」已经没有人会再去查，留着只是让日志页越翻越长、磁盘越占越多。
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("事件时间线保留天数")
    @ConfigSummary("含当天；0 或负数不自动清理。")
    private volatile int retentionDays = 14;
}
