package org.frostnova.nova.core.config;

import lombok.Getter;
import lombok.Setter;
import org.frostnova.nova.core.plugin.config.ConfigDanger;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigFileOnly;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;

import java.util.ArrayList;
import java.util.List;

/**
 * 事件触发外部命令
 * <p>
 * 收到事件时执行一个外部程序，用来接那些内置功能覆盖不到的用法——
 * 开播启动录播、上舰记账、被切流发提醒。
 * <p>
 * <b>默认关闭</b>：这是个能执行任意程序的口子，必须由使用者明确打开。
 * 执行细节与安全约束见 {@code EventCommandRunner}。
 */
@Getter
@Setter
public class ExecProperties {
    /**
     * 是否启用事件触发外部命令。
     */
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigDanger(value = "true", title = "开启外部程序触发？",
            consequence = "这是能执行任意程序的口子：规则里写的程序会以本程序的身份运行，"
                    + "拿得到它拿得到的一切。")
    @ConfigLabel("外部程序触发")
    @ConfigSummary(value = "", details = false)
    private volatile boolean enabled = false;

    /**
     * 单条命令的最长执行时间，单位：秒，超时后强制结束命令本身；它拉起的程序不受影响，会继续运行。
     */
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("外部程序触发 · 超时")
    @ConfigSummary("超时后仅强制结束命令本身，由它启动的程序可能继续运行。")
    private volatile int timeout = 30;

    /**
     * 同时执行的命令数上限，单位：条，超出的直接丢弃；弹幕一秒能来几十条，没有上限一次刷屏就能拖垮机器。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("外部程序触发 · 并发上限")
    @ConfigSummary("超过并发上限的命令直接丢弃。")
    private int maxConcurrent = 4;

    /**
     * 事件触发外部命令的规则列表。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("外部程序触发规则")
    @ConfigFileOnly
    private List<ExecRuleProperties> rules = new ArrayList<>();
}
