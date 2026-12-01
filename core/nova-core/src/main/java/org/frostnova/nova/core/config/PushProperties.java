package org.frostnova.nova.core.config;

import lombok.Getter;
import lombok.Setter;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigFormat;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigLevel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;

import java.util.ArrayList;
import java.util.List;

/**
 * 推送相关
 */
@Getter
@Setter
public class PushProperties {
    /**
     * 全局推送开关。关闭后所有推送都会被丢弃，用于调试或临时静音。改完立即生效，不必重启。
     */
    // 之所以能即时生效：PushGate 每次判断都重新读它。「临时静音」这个诉求本身就要求立刻管用——
    // 为了让它生效而重启一次，会把正在采集的场次打断
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("全局推送开关")
    @ConfigSummary(value = "关闭后机器人不再发送推送、命令回复与告警（已排队的也不再发出）；控制台的发送测试消息、推送接口收到的消息，以及邮件与 Webhook 告警不受此开关控制。", details = false)
    private volatile boolean enabled = true;

    /**
     * 默认关闭。开启后，第一次推送到一个群或好友时附一句用法提示，只发一次。改完立即生效，不必重启。
     */
    // 关掉之后不把这次算作已经提示过，下次打开时的第一条还会带上。
    // 之所以能即时生效：每次跟提示前都现读。关掉必须立刻停，否则关了还会再发一句
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("首次推送用法提示")
    @ConfigSummary(value = "", details = false)
    private boolean firstPushTip = false;

    /**
     * 机器人账号每日最多 @全体成员 的次数，单位：次，0 或负数不限制，额度由该账号推送的全部会话共享。超额时平台会静默忽略——消息照发但 @ 不生效，所以这里先记账，超额改发普通消息。
     */
    // 这份额度由该账号推送的全部会话共享（实测：往一个群发一次，其他群看到的
    // 剩余次数同步减一）。默认 10 与平台实测值一致，它才是真正会先卡住的那一道。
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("@全体成员 每日上限 · 账号")
    @ConfigSummary("0 或负数表示不限；此额度由该账号的所有会话共用。")
    private volatile int atAllDailyLimit = 10;

    /**
     * 单个群每日最多 @全体成员 的次数，单位：次，0 或负数不限制；与账号那份额度是两个维度，通常先撞到的是账号额度。
     */
    // 群的额度由群里所有有权限的人共用，机器人只是其中之一。默认 20 与平台实测值一致，
    // 本项是第二道保险。
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("@全体成员 每日上限 · 单群")
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigSummary("0 或负数表示不限；同时受账号每日上限约束。")
    private volatile int atAllSessionDailyLimit = 20;

    /**
     * 静音时段的开始时间，格式 HH:mm；与结束时间任一为空即不启用全局静音，单独设了静音时段的会话照它自己的来。改完立即生效，不必重启。静音只拦普通推送，告警照发——出了问题要叫人的那条，不该被静音。
     */
    // 半夜被机器人吵醒是这类通知产品被投诉最多的点，因此内置该能力。
    // 之所以能即时生效：PushGate 每条推送都现读一次起止时刻
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("静音时段 · 开始")
    @ConfigSummary("任一端留空即停用全局静音（单独设置了静音时段的通道不受影响）；告警照常发送。")
    @ConfigFormat(ConfigFormat.Format.TIME_OF_DAY)
    private String quietStart = "";

    /**
     * 静音时段的结束时间，格式 HH:mm，可跨零点：开始 23:00、结束 08:00 即当晚 23 点至次日 8 点。改完立即生效，不必重启。
     */
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("静音时段 · 结束")
    @ConfigSummary("支持跨零点。")
    @ConfigFormat(ConfigFormat.Format.TIME_OF_DAY)
    private String quietEnd = "";

    /**
     * 消息图片另外允许的内网地址，每行一个 IP 或 CIDR 网段；默认为空。消息里的图片地址默认不许指向本机、内网和链路本地地址：要把地址交给机器人程序或外发箱的取件程序去取时，这类图片和主机名解析不出的图片不交出、不发，消息其余部分照发，日志里记一条警告；写法不对的地址原样留成文字。确实要从内网取图（例如局域网里的图床）时写在这里，尽量只写图床那一台的地址，例如 192.168.1.30；写整段（如 192.168.1.0/24）会把同一网段的其他机器一起放开，包括这台机器自己的局域网地址和路由器后台。
     */
    // 机器人自己下载图片前、把图片地址交给机器人程序或取件程序前都按它判（MessageImageAddressPolicy）。
    // 启动时读这一次；保存时逐条校验、写错一条整份不收（RuntimeConfigurationApplier#validateValues）；
    // 手改配置文件写错的那条启动时跳过并记一条警告，往不放行的方向走
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("消息图片 · 允许的内网网段")
    @ConfigLevel(ConfigLevel.Level.ADVANCED)
    @ConfigSummary("消息里的图片地址默认不许指向本机、内网和链路本地地址；确实要从内网取图（例如局域网里的图床）时写在这里，尽量只写图床那一台的地址，例如 192.168.1.30。")
    private List<String> imageAllowedNetworks = new ArrayList<>();
}
