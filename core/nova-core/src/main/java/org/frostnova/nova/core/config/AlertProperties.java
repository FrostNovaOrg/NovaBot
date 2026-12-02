package org.frostnova.nova.core.config;

import lombok.Getter;
import lombok.Setter;
import org.frostnova.nova.core.plugin.config.ConfigChoices;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigFileOnly;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigLevel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;

/**
 * 告警相关
 */
@Getter
@Setter
public class AlertProperties {
    /**
     * 是否启用告警。关闭后登录失效、连接中断这类问题都不再主动通知。
     */
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("启用告警")
    @ConfigSummary(value = "关闭后，发生故障、直播流被平台切断或直播间被封禁时均不再发送通知。", details = false)
    private volatile boolean enabled = true;

    /**
     * 同一问题的最短告警间隔，单位：秒。故障往往持续存在，不收敛会反复推同一条，让人对告警脱敏。
     */
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("同一问题告警最短间隔")
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigSummary(value = "", details = false)
    private volatile int convergenceInterval = 3600;

    /**
     * Webhook 告警地址，留空不启用。它不依赖机器人链路——机器人掉线时恰恰需要它；适配 Bark、Server 酱、钉钉、飞书、Telegram。改完立即生效，不必重启。
     */
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("Webhook · 告警地址")
    private String webhookUrl = "";

    /**
     * Webhook 请求方式：POST 或 GET。POST 提交 JSON，GET 把标题与内容拼进查询串，适配 Bark 这类服务。
     */
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("Webhook · 请求方式")
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigChoices({"POST", "GET"})
    private volatile String webhookMethod = "POST";

    /**
     * Webhook JSON 里承载标题的字段名；各服务不统一（Server 酱用 title/desp），所以可配。
     */
    // 钉钉与飞书用嵌套结构，自建接口各有各的约定，因此做成可配置而非写死。
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("Webhook · 标题字段名")
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigSummary(value = "", details = false)
    private volatile String webhookTitleField = "title";

    /**
     * Webhook JSON 里承载内容的字段名。
     */
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("Webhook · 内容字段名")
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigSummary(value = "", details = false)
    private volatile String webhookContentField = "content";

    /**
     * Webhook 附加请求头，用于需要鉴权的服务，形如 Authorization: Bearer xxx。
     */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("Webhook · 附加请求头")
    @ConfigLevel(ConfigLevel.Level.ADVANCED)
    @ConfigSummary("不支持在界面修改，请在配置文件中逐行填写，如 Authorization: Bearer xxx。")
    @ConfigFileOnly
    private final java.util.Map<String, String> webhookHeaders = new java.util.LinkedHashMap<>();

    /**
     * 发送失败的告警的重投间隔，单位：秒，设为 0 关闭重投。需要告警时往往正是发不出去的时候，所以失败后要自动重投。
     */
    // 出网劣化、机器人掉登录、Webhook 服务抖动都会让告警本身失败，而失败之后
    // 此前没有下文——「没收到告警」于是被读成「没出事」。
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("失败重发 · 间隔")
    @ConfigLevel(ConfigLevel.Level.ADVANCED)
    @ConfigSummary("0 表示失败后不重发。")
    private volatile int retryInterval = 60;

    /**
     * 待重投队列的容量上限，单位：条。满了丢最旧的并在日志里说明，不静默截断。
     */
    // 悄悄丢掉的告警比没有重投更糟，它会让人以为队列在正常工作。
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("失败重发 · 队列容量")
    @ConfigLevel(ConfigLevel.Level.ADVANCED)
    @ConfigSummary(value = "队列满后丢弃最旧的告警，并记录日志。", details = false)
    private volatile int retryQueueSize = 50;

    /**
     * 单条告警的最大重投次数，单位：次，超过后放弃并写日志。
     */
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("失败重发 · 最多次数")
    @ConfigLevel(ConfigLevel.Level.ADVANCED)
    @ConfigSummary(value = "超过上限后停止重发，并记录日志。", details = false)
    private volatile int retryMaxAttempts = 10;

    /**
     * Webhook 这一次怎么发：请求方式与两个字段名，一起取
     * <p>
     * 三项可能在同一次保存里一起改。与保存设置时的写回同一把锁（本对象），
     * 发一条告警时拿到的不会是新的请求方式配旧的字段名。
     * @return 此刻的一组取值
     */
    public synchronized WebhookFormat webhookFormat() {
        return new WebhookFormat(webhookMethod, webhookTitleField, webhookContentField);
    }

    /**
     * Webhook 的请求方式与两个字段名
     * @param method 请求方式
     * @param titleField 标题字段名
     * @param contentField 内容字段名
     */
    public record WebhookFormat(String method, String titleField, String contentField) {
        /**
         * @return 是不是 GET
         */
        public boolean get() {
            return "GET".equalsIgnoreCase(method);
        }
    }
}
