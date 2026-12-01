package org.frostnova.nova.core.properties;

import lombok.Getter;
import lombok.Setter;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigFileOnly;
import org.frostnova.nova.core.plugin.config.ConfigFormat;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigLevel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;

/**
 * 直播相关配置
 * <p>
 * <b>本类只承载字段与说明，不由 Spring 直接绑定</b>：它是
 * {@code NovaCoreProperties} 的一节，配置键仍是 {@code novabot.core.live.*}，
 * 绑定与装配都在那一侧。
 * <p>
 * ⚠️ <b>这一节的四项并不同源</b>：断线重连的判定间隔是事件本身的语义，
 * 而另外三项讲的是直播数据往哪儿存、多久存一次。四项写在同一个键前缀下是既成事实，
 * <b>拆开就要改键</b>，而改键会让所有既有部署的这几行悄悄失效，
 * 因此这里整节一起留着，不按来源再切一刀。
 */
@Getter
@Setter
public class LiveProperties {
    /**
     * 是否把直播数据保存到文件。关闭后本场直播数据只在内存里，重启即丢。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("直播数据 · 保存到文件")
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigSummary(value = "关闭后本场直播数据不写入磁盘，程序重启后丢失。", details = false)
    private boolean saveLiveData = true;

    /**
     * 直播数据文件路径；同一目录里还存着运行状态、场次归档与时间线。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("直播数据 · 文件路径")
    @ConfigLevel(ConfigLevel.Level.ADVANCED)
    @ConfigSummary(value = "该文件所在目录还存放运行状态、场次归档与事件时间线。", details = false)
    @ConfigFormat(ConfigFormat.Format.PATH)
    @ConfigFileOnly
    private String liveDataPath = "data.json";

    /**
     * 自动保存直播数据的间隔，单位：秒，须大于 0；订阅等运行状态也按这个间隔存盘。
     */
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("直播数据 · 保存间隔")
    @ConfigLevel(ConfigLevel.Level.ADVANCED)
    @ConfigSummary(value = "须大于 0；订阅等运行状态也按此间隔保存。", details = false)
    private volatile int autoSaveLiveDataInterval = 300;

    /**
     * 多长时间内的下播又开播算同一场直播，单位：秒；这样的重连不会重置直播数据。
     */
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("短暂下播视为同一场")
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigSummary(value = "时限内重新开播视为同一场，数据继续累计。", details = false)
    private volatile int reconnectInterval = 300;

    /**
     * 每场直播明细数据（曲线、排行、词频、弹幕原文）的保留天数，单位：天，0 表示永久保留。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("直播数据 · 明细保留")
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigSummary("0 表示永久保留。")
    private int detailRetentionDays = 0;
}
