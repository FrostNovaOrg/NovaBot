package org.frostnova.nova.core.config;

import org.frostnova.nova.core.config.ui.TimestampedFileBackup;
import org.frostnova.nova.core.model.Sender;
import org.frostnova.nova.core.model.TextWithStyle;
import org.frostnova.nova.core.plugin.config.ConfigDanger;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;
import org.frostnova.nova.core.plugin.config.ConfigFormat;
import org.frostnova.nova.core.plugin.config.ConfigLevel;
import org.frostnova.nova.core.properties.DatasourceProperties;
import org.frostnova.nova.core.properties.LiveProperties;
import org.frostnova.nova.core.properties.LogProperties;
import org.frostnova.nova.core.properties.NetworkProperties;
import org.frostnova.nova.core.properties.NetworkThreadProperties;
import jakarta.annotation.PostConstruct;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * NovaCore 配置类
 * <p>
 * <b>本类是配置的绑定根，不是一份按层划好的配置</b>：{@code novabot.core.*} 下的每一节
 * 都挂在这里，从连接超时到控制台口令、从绘图字体到告警通道。<b>各节自身的层次并不相同</b>——
 * 网络、线程池、日志、直播、数据源这五节是事件源自己要用的，其余各节服务的是推送、控制台、绘图这些外围功能。
 * <p>
 * 因此按层要用到的那几节<b>已经单独成件</b>（{@link NetworkProperties}、
 * {@link NetworkThreadProperties}、{@link LogProperties}、{@link LiveProperties}、
 * {@link DatasourceProperties}），
 * 各自是不带任何框架注解的纯数据类，用它的地方直接依赖那一件即可，<b>不必再依赖整份配置</b>。
 * 配置键一字未动：它们仍是本类的字段，绑定与装配也仍在本类这一侧完成。
 * <p>
 * 其余各节仍以内部类的形式留在本类内——它们的使用方与本类同属一侧，单独成件换不到任何解耦。
 */
@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = "novabot.core")
public class NovaCoreProperties {
    /**
     * 单独成件的那几节
     * <p>
     * 这五节的类已随事件源迁入 {@code novacore} 模块，配置键与绑定一字未动：
     * 值仍然绑到本类的这几个字段上。
     * <p>
     * <b>这里不标 {@code @NestedConfigurationProperty}，是有意的。</b>
     * 标了本模块也生成不出完整的元数据——默认值取自字段初始值、说明取自 Javadoc，
     * 两者都只存在于源码里，而本模块编译时看到的是那五个类的 class 文件，
     * 于是生成出来的条目<b>默认值与说明整列是空的</b>。这几节的元数据改由它们所在的模块
     * 自己生成（{@code novacore} 的 {@code CoreConfigurationSections}）；
     * 两侧都标就会出现两份同名条目，合并时谁胜出取决于类路径顺序。
     * <p>
     * 绑定不依赖这个注解：它只是给元数据处理器的提示，与运行期绑定无关。
     */
    @Getter
    private final NetworkThreadProperties networkThread = new NetworkThreadProperties();

    @Getter
    private final LogProperties log = new LogProperties();

    @Getter
    private final NetworkProperties network = new NetworkProperties();

    @Getter
    private final DatasourceProperties datasource = new DatasourceProperties();

    @Getter
    private final LiveProperties live = new LiveProperties();

    @Getter
    private final Paint paint = new Paint();

    @Getter
    private final Mail mail = new Mail();

    @Getter
    private final ConfigUi configUi = new ConfigUi();

    @Getter
    private final Alert alert = new Alert();

    @Getter
    private final Push push = new Push();

    /**
     * 聊天命令相关
     */
    @Getter
    @Setter
    private final Command command = new Command();

    /**
     * 事件触发外部命令相关
     */
    @Getter
    @Setter
    private final Exec exec = new Exec();

    /**
     * 事件时间线相关
     */
    @Getter
    @Setter
    private final Timeline timeline = new Timeline();

    /**
     * 事件时间线
     * <p>
     * 「刚才那条推了吗」「昨晚为什么没推」这类问题的答案，按日记在
     * {@code timeline/YYYY-MM-DD.jsonl} 里。
     */
    @Getter
    @Setter
    public static class Timeline {
        /**
         * 事件时间线的保留天数，单位：天，含当天，设为 0 或负数不自动清理。时间线是排障线索，要长期保存的场次数据在 sessions.jsonl 里，不会被删。
         */
        // 两周之前「某条推送失败过」已经没有人会再去查，留着只是让日志页越翻越长、磁盘越占越多。
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("事件时间线保留天数")
        @ConfigSummary("含当天；0 或负数不自动清理。")
        private volatile int retentionDays = 14;
    }

    /**
     * 事件触发外部命令
     * <p>
     * 收到事件时执行一个外部程序，用来接那些内置功能覆盖不到的用法——
     * 开播启动录播、上舰写台账、被切流发提醒。
     * <p>
     * <b>默认关闭</b>：这是个能执行任意程序的口子，必须由使用者明确打开。
     * 执行细节与安全约束见 {@code EventCommandRunner}。
     */
    @Getter
    @Setter
    public static class Exec {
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
        private List<ExecRule> rules = new ArrayList<>();
    }

    /**
     * 一条事件命令规则
     */
    @Getter
    @Setter
    public static class ExecRule {
        /**
         * 是否启用该条规则
         */
        private boolean enabled = true;

        /**
         * 事件类名，简名或全限定名皆可
         * <p>
         * 沿继承链匹配，因此填 {@code LiveOnEvent} 可同时命中各平台的具体开播事件。
         */
        private String event;

        /**
         * 命令与参数
         * <p>
         * <b>第一项是可执行文件，其余各项是独立参数——不是一整行命令。</b>
         * 程序与脚本路径填写固定值。事件参数的写法见使用说明附录 B。
         * <p>
         * 支持的占位符：{@code {event}} {@code {platform}} {@code {uid}}
         * {@code {uname}} {@code {room_id}} {@code {timestamp}} {@code {json}}。
         */
        private List<String> command = new ArrayList<>();

        /**
         * 为子进程设置 NOVABOT_EVENT_JSON 环境变量，内容与 {json} 相同。
         */
        private boolean eventEnvironment = false;
    }

    /**
     * 聊天命令相关
     */
    @Getter
    @Setter
    public static class Command {
        /**
         * 超级管理员账号，跨群生效。「禁用命令」这类操作只对管理员开放；群主与群管理员天生有权限，这里填的是额外名单。
         */
        // 机器人的主人未必是每个群的管理员，因此有不依赖群角色的这一份名单。
        @ConfigLevel(ConfigLevel.Level.COMMON)
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("超级管理员")
        @ConfigSummary("每行一个账号；权限跨群生效。")
        private volatile List<Long> admins = new ArrayList<>();

        /**
         * 换上一份新名单
         * <p>
         * 存的是不可变的副本：保存设置时整份换掉，判权限的那条线程拿到的要么是旧表、要么是新表。
         * @param admins 账号表
         */
        public void setAdmins(List<Long> admins) {
            this.admins = admins == null ? List.of() : List.copyOf(admins);
        }
    }

    /**
     * 推送相关
     */
    @Getter
    @Setter
    public static class Push {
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

    /**
     * 告警相关
     */
    @Getter
    @Setter
    public static class Alert {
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

    /**
     * 非插件实现的推送平台配置。
     */
    @Getter
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("内置推送平台")
    // 结构复杂，控制台改不了（只能在配置文件里逐行填），不占常用区一整行；仍留在高级里可搜可跳
    @ConfigLevel(ConfigLevel.Level.ADVANCED)
    private final List<Sender> sender = new ArrayList<>();

    /**
     * 配置界面相关
     */
    @Slf4j
    @Getter
    @Setter
    public static class ConfigUi {
        /**
         * 是否启用配置界面。
         */
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("控制台总开关")
        @ConfigLevel(ConfigLevel.Level.ADVANCED)
        @ConfigSummary(value = "关闭后无法访问控制台。", details = false)
        private boolean enabled = true;

        /**
         * 配置界面访问令牌。留空时每次启动自动生成一个随机令牌；没设登录密码时，带令牌的访问地址打在启动日志里。需要从其他机器访问时在这里填一个随机串。
         */
        // 配合默认仅监听回环地址，单机部署无需任何配置即可安全使用。
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("控制台访问令牌")
        @ConfigLevel(ConfigLevel.Level.ADVANCED)
        @ConfigSummary("留空则每次启动时随机生成；未设置登录密码时，可在启动日志中查看。")
        private String token = "";

        /**
         * 允许访问配置界面的来源 IP 白名单，支持精确 IP 与 CIDR 网段；默认仅放行本机回环地址。只管控制台能从哪里打开，不影响程序接口。
         */
        // 配置界面可修改推送目标并读取运行状态，权限高于推送接口。
        // 安全过滤器每个请求现读。保存时写错一条整份不收；会把正在保存的人挡在外面的也不收
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("允许访问的来源 IP")
        @ConfigLevel(ConfigLevel.Level.ADVANCED)
        @ConfigSummary("支持 IP 与 CIDR 网段；默认仅允许本机。")
        private volatile List<String> allowIps = new ArrayList<>(List.of("127.0.0.1/32", "::1/128"));

        /**
         * 对任何来源地址开放的程序接口组，每行一个组名（如 outbox）；默认为空，每组程序接口都只许本机上的程序调。开放后仍须有效的访问令牌与范围。
         */
        // 只免去「只许本机」这一道：令牌、范围、仅管理员范围、无效令牌限速与路径检查一道不少。
        // 统一接口每个请求现读；没登记的组名不起作用。建议在控制台「访问令牌」页逐组打开
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("程序接口 · 对任何地址开放的接口组")
        @ConfigLevel(ConfigLevel.Level.ADVANCED)
        @ConfigSummary("每行一个组名，如 outbox；默认不开放。开放后仍须有效的访问令牌。可在「访问令牌」页逐组打开。")
        private volatile List<String> apiAnySourceGroups = new ArrayList<>();

        /**
         * 另外信任的反向代理网段，每行一个 IP 或 CIDR 网段；默认为空。只在 server.forward-headers-strategy 设为 framework 时起作用：本机回环与私有网段已默认信任，只有从可信网段直接连进来的请求，X-Forwarded-* 才会被采信；Forwarded 头一律不认。
         */
        // 缺省网段与 Tomcat RemoteIpValve 缺省的 internal-proxies 同一套（TrustedProxyForwardedHeaderFilter）。
        // 转发头过滤器启动时装配、读这一次；写错的那条启动时跳过并记一条警告，往不信任的方向走
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("可信反向代理 · 追加网段")
        @ConfigLevel(ConfigLevel.Level.ADVANCED)
        @ConfigSummary("每行一个 IP 或网段；本机与私有网段已默认信任。只在转发头策略设为 framework 时起作用。")
        private List<String> trustedProxies = new ArrayList<>();

        /**
         * 配置文件备份保留份数，单位：份，默认 10，可填 1 到 100；保存配置时自动另留带时间的备份，超出份数删最旧的。改完立即生效。
         */
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("备份保留份数")
        @ConfigLevel(ConfigLevel.Level.ADVANCED)
        @ConfigSummary("1–100 份；超过上限时删除最旧的备份。")
        private int backupKeep = 10;

        /**
         * 越界的 backup-keep 只警告一次：配置绑定后这个值不会自己变，刷屏没有新信息。
         */
        private static final AtomicBoolean BACKUP_KEEP_WARNED = new AtomicBoolean();

        /**
         * 实际生效的备份保留份数
         * <p>
         * 配置文件里可以写成任意整数，裁剪只认 1 到 100。读的时候给出生效值，
         * 避免「页面写着 500、落盘只留 100」这种口是心非。
         */
        public int getBackupKeep() {
            int effective = TimestampedFileBackup.clamp(backupKeep);
            if (effective != backupKeep && BACKUP_KEEP_WARNED.compareAndSet(false, true)) {
                log.warn("backup-keep 写的是 {}, 超出 1–100，按 {} 生效", backupKeep, effective);
            }
            return effective;
        }

        /**
         * 密码登录相关
         */
        @Getter
        private final Auth auth = new Auth();

        /**
         * 外部 OpenID Connect 客户端配置。
         */
        @Getter
        private final Oidc oidc = new Oidc();

        @Getter
        @Setter
        public static class Oidc {
            /** 是否启用外部账户中心客户端；不改变现有管理员登录方式。 */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("统一登录 · 客户端开关")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigSummary("开启口令登录后，打开此开关并填写 Issuer，登录页会显示“使用统一登录”；使用前还须填好客户端 ID 和密钥。口令登录照旧。")
            private boolean enabled = false;

            /** 账户中心的 HTTPS issuer，必须与发现文档逐字相同；留空时不启用。 */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("统一登录 · Issuer")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigSummary("须与账户中心发现文档的 issuer 完全一致。")
            private String issuer = "";

            /** 在账户中心登记的客户端 ID。 */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("统一登录 · 客户端 ID")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigSummary("")
            private String clientId = "";

            /** 客户端密钥；按机密字段保存和遮掩，仅用于 client_secret_basic。 */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("统一登录 · 客户端密钥")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigSummary("留空或保持遮掩值表示不修改已保存的密钥。")
            private String clientSecret = "";

            /** 空格分隔的授权范围，必须包含 openid。 */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("统一登录 · 授权范围")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigSummary("空格分隔，必须包含 openid。")
            private String scopes = "openid profile email offline_access";

            /** 回调地址，须与账户中心登记的值一致；留空时只在用本机地址打开控制台时按请求推导。 */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("统一登录 · 回调地址")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigSummary("填在账户中心登记的完整回调地址。留空时只有用 localhost、127.0.0.1 或 ::1 打开控制台才能用统一登录。回环地址允许 HTTP，其余必须 HTTPS。")
            private String redirectUri = "";

            /** 账户中心管理页地址，供成员管理跳转使用，可留空。 */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("统一登录 · 账户管理页")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigSummary("填账户中心里管理用户、新建账号的网页地址，即在浏览器打开就能建账号的页面；不是发现文档地址。可留空，留空时不显示“账户中心”和“新建成员”。请填 https:// 开头的完整地址。")
            private String managementUri = "";
        }

        /**
         * 使用协议的同意记录
         */
        @Getter
        private final Agreement agreement = new Agreement();

        /**
         * 新版检查相关
         */
        @Getter
        private final Update update = new Update();

        /**
         * 新版检查
         * <p>
         * 控制台侧栏据此挂「新版 X」药丸，首页据此挂一条软待办。检查只读不写：
         * 控制台不做在线更新，换了 jar 重启就是更新——因此这里没有任何一处会改这台机器上的程序。
         */
        @Getter
        @Setter
        public static class Update {
            // 默认地址在运行测试版时改读同仓列表；自定义来源仍按单个 release 读取。
            public static final String DEFAULT_SOURCE = "https://api.github.com/repos/FrostNovaOrg/NovaBot/releases/latest";

            /**
             * 是否检查新版。关掉后侧栏与首页的新版提醒都不再出现；程序不会自己更新，这是得知该换新版了的唯一入口。
             */
            @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
            @ConfigLabel("检查新版本")
            @ConfigLevel(ConfigLevel.Level.COMMON)
            @ConfigSummary("仅检查并提醒，不会自动更新程序。")
            private volatile boolean enabled = true;

            /**
             * 新版信息的来源地址，默认指向发布仓的 latest release 接口；自建镜像时改这里。取不到时静默跳过，不变成控制台故障。
             */
            // 取回的 JSON 里要有 tag_name（版本）、body（更新说明）与 html_url（链接）；
            // 取回的东西认不出来时也静默跳过——「查不到新版」不该变成控制台上的一条故障。
            @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
            @ConfigLabel("检查新版本 · 来源地址")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigSummary("")
            private volatile String source = DEFAULT_SOURCE;
        }

        /**
         * 使用协议的同意记录
         * <p>
         * 这一节由程序写回，<b>不必手填</b>：控制台第一次打开时会先显示使用协议，
         * 点了「同意并继续」才写下这两项，此后不再打扰。
         * <p>
         * 记在配置文件里而不是浏览器里：换一台电脑、换一个浏览器打开控制台的仍是同一个使用者，
         * 记在浏览器里等于每换一处就要再同意一次，而那让「同意」变成一个随手点掉的动作。
         */
        @Getter
        @Setter
        public static class Agreement {
            /**
             * 已同意的协议版本号，0 表示尚未同意；协议改版后旧记录失效，会要求重新确认。
             */
            // 协议文案改版时版本号加一，此处记着的旧版本即刻失效——否则改了文案等于没改，没有人会再看到它。
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("协议同意 · 版本号")
            @ConfigLevel(ConfigLevel.Level.COMMON)
            private int acceptedVersion = 0;

            /**
             * 同意协议的时间，ISO 格式，留空表示尚未同意；只作凭据，不参与任何判断。
             */
            // 日后要回答「这台机器上是什么时候同意的」时，答案得在盘上，而不是靠人回忆。
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("协议同意 · 时间")
            @ConfigLevel(ConfigLevel.Level.COMMON)
            private String acceptedAt = "";

            /**
             * 同意是从哪条通道点下的：password 是输过密码后同意，operator-token 是凭启动令牌进来后同意。留空表示说不出是谁点的，下次登录会再确认一次。
             */
            // 4.4.0 及更早的版本在登录之前就让人点同意，写下的正是空记录——那时任何
            // 能连上控制台端口的程序都写得下它，因此它证明不了使用者本人确实看过。
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("协议同意 · 通道")
            @ConfigLevel(ConfigLevel.Level.COMMON)
            private String acceptedBy = "";

            /**
             * 同意协议的管理员显示名，留空表示旧记录未保存确认人；不参与协议有效性判断。
             */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("协议同意 · 确认人")
            @ConfigLevel(ConfigLevel.Level.COMMON)
            private String acceptedActor = "";

            /** 确认人与同意记录的对应信息，由程序保存。 */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("协议同意 · 记录关联")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            private String acceptedActorRecord = "";
        }

        /**
         * 配置界面密码登录相关
         * <p>
         * 只有把面板开到公网时才需要配置这一节。默认不填密码，面板维持「仅本机 + 地址栏令牌」的形态。
         */
        @Getter
        @Setter
        public static class Auth {
            /**
             * 登录密码，留空表示不启用密码登录。可直接填明文，启动时自动换成哈希——看得到配置文件的人也就有了密码。改完立即生效，不必重启。
             */
            // 换算后日志里会输出可替换过去的哈希串。之所以要即时生效：这台机器的第一把
            // 密码一定是在运行期设下的，「设了密码但要等重启才认」的那段时间里，
            // 界面说已上锁而门还开着。
            @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
            @ConfigLabel("控制台密码")
            @ConfigLevel(ConfigLevel.Level.COMMON)
            private String password = "";

            /**
             * 是否要求二次验证。默认要求；只有密码的面板开到公网时，安全完全押在一个密码上。改完立即生效。
             */
            // 密码是会被撞库、被键盘记录、被肩窥的；设了密码却没绑定验证器时界面会持续
            // 提示绑定。不想要二次验证时把这一项改成 false，那是一个需要写下来的决定。
            // 界面上那个开关本来就当场生效，此前这一行标着「需重启」，同一件事在界面上
            // 有两种说法。
            @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
            @ConfigLabel("二次验证")
            @ConfigLevel(ConfigLevel.Level.COMMON)
            private boolean totp = true;

            /**
             * 二次验证密钥（TOTP，Base32），扫码绑定后自动写回，留空表示尚未绑定；必须明文保存，配置文件权限要收紧到仅属主可读。
             */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("二次验证密钥")
            @ConfigLevel(ConfigLevel.Level.COMMON)
            private String totpSecret = "";

            /**
             * 保留「忘记密码」的启动令牌通道。打开后启动日志会打印一个带令牌的地址，凭它绕过密码与二次验证进控制台，且会进反向代理的访问日志；忘记密码时临时打开，用完关掉。
             */
            // 默认关闭的理由：它绕过二次验证——开着它，TOTP 的保护上限就是令牌的保密
            // 程度；令牌走地址栏，2026-08-13 在生产的 nginx 归档里实测到 82 行含 token=；
            // 若日后把别的服务挂在这套会话之后（如经 auth_request 代理机器人程序的
            // WebUI），这个后门会同时成为那些服务的后门。反过来，忘记密码时把这一项
            // 改成 true 重启即可，启动日志随即打印那个地址，进去改完密码再改回来——
            // 权衡是「那一次多重启一遍」对「每台设了密码的实例长年带着一个等同于密码
            // 的后门」。关闭时不打印那个地址（打印一个不管用的地址比不打印更让人困惑），
            // 但会打印一行说明，写清怎么临时打开。
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigDanger(value = "true", title = "开启「忘记密码」启动令牌通道？",
                    consequence = "开着等于留一道能绕过密码与二次验证的后门。它是给「忘了密码进不来」"
                            + "那一次用的，确认新密码可用之后就该关掉。")
            @ConfigLabel("「忘记密码」启动令牌通道")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigSummary("开启后可凭启动令牌绕过密码与二次验证；仅建议临时使用。")
            private boolean operatorToken = false;

            /**
             * 登录会话的有效期，单位：小时，从登录起算、到点必须重新登录，不随使用顺延。
             */
            // 它约束的是「会话 Cookie 一旦泄漏还能被用多久」。
            @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
            @ConfigLabel("会话有效期")
            @ConfigLevel(ConfigLevel.Level.COMMON)
            @ConfigSummary(value = "从登录时间起算，到期需重新登录。", details = false)
            private volatile int sessionHours = 168;

            /**
             * 登录会话的闲置超时，单位：小时，多久没操作自动退出。
             */
            // 管的是在别人的设备上登录后忘记退出这类情形。
            @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
            @ConfigLabel("闲置自动退出时长")
            @ConfigLevel(ConfigLevel.Level.COMMON)
            @ConfigSummary(value = "", details = false)
            private volatile int idleHours = 12;

            /**
             * 连续登录失败多少次后锁定该来源 IP，单位：次。
             */
            @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
            @ConfigLabel("连续登录失败锁定次数")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigSummary(value = "", details = false)
            private volatile int maxFailures = 5;

            /**
             * 首次锁定的时长，单位：分钟，反复触发逐次翻倍。
             */
            @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
            @ConfigLabel("首次锁定时长")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigSummary(value = "反复触发锁定时，时长逐次翻倍。", details = false)
            private volatile int lockoutMinutes = 15;
        }
    }

    /**
     * 绘图相关
     */
    @Getter
    @Setter
    public static class Paint {
        /**
         * 绘图字体列表，每行一个：系统里的字体名，或以 .ttf 结尾的字体文件路径；靠前的优先。
         */
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("图片字体")
        @ConfigLevel(ConfigLevel.Level.COMMON)
        @ConfigSummary("每行一个字体名称或 .ttf 文件路径，排在前面的优先使用。")
        private volatile List<String> fonts = new ArrayList<>();

        /**
         * 画布不够用时一次扩展的高度，单位：像素；设得过大占内存，设得过小会频繁扩展拖慢速度。
         */
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("画布扩展步长")
        @ConfigLevel(ConfigLevel.Level.ADVANCED)
        @ConfigSummary("")
        private volatile int autoExpandHeight = 5000;

        /**
         * 绘图底部附加的自定义版权信息。
         */
        @ConfigEffect(ConfigEffect.Effect.RESTART)
        @ConfigLabel("图片底部附加版权信息")
        // 同上：结构复杂，控制台改不了，收进高级里
        @ConfigLevel(ConfigLevel.Level.ADVANCED)
        @ConfigSummary(value = "", details = false)
        private List<TextWithStyle> extraCopyrights = new ArrayList<>();

        /**
         * 挑字真正用的字体表：使用者那张，后接本系统默认表，由 {@link #init()} 排好
         * <p>
         * 不写回 {@link #fonts}：配置文件第一次写出时取的是配置对象此刻的值，
         * 默认表一旦混进 {@code fonts}，就跟着写进文件、在那里定格，以后默认表改了也用不上。
         * 不给 getter／setter：有 getter 的表会被编译期元数据当成一个配置项，出现在设置页上。
         */
        @Getter(AccessLevel.NONE)
        @Setter(AccessLevel.NONE)
        private volatile List<String> fontChain;

        /**
         * 设置页上换了一张字体表：配置项与挑字用的那张一起换
         * <p>
         * 挑字的表按启动时那一路重排（{@link NovaCoreProperties#fontChain}），旧版默认表照旧按未设处理、
         * 本系统默认表照旧接在后面——新表里有装不上的，画图那一侧照旧跳过它，由后面的接着补。
         * 两张都换成新的对象，画图那一侧比一比对象就知道该重新装字体了。
         * @param fonts 使用者的字体表
         */
        public void replaceFonts(List<String> fonts) {
            List<String> configured = fonts == null ? new ArrayList<>() : new ArrayList<>(fonts);
            this.fontChain = List.copyOf(NovaCoreProperties.fontChain(configured, System.getProperty("os.name")));
            this.fonts = configured;
        }

        /**
         * 挑字用的字体表，顺序即优先级
         * <p>
         * 没走过启动装配（单测里直接 new 出来）时就是使用者那张表本身。
         * @return 字体表
         */
        public List<String> fontChain() {
            return fontChain != null ? fontChain : fonts;
        }
    }

    /**
     * 邮件相关
     */
    @Getter
    @Setter
    public static class Mail {
        /**
         * 默认收件邮箱，改完立即生效，不必重启。
         */
        // 发件服务那几项（spring.mail.*）不在本对象里：保存时由 NovaMailService 按新值重建发件器
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("邮件告警 · 收件邮箱")
        @ConfigLevel(ConfigLevel.Level.COMMON)
        @ConfigSummary(value = "", details = false)
        private String defaultTo;
    }

    /**
     * 把单独成件的那几节各自登记为一个 bean
     * <p>
     * 用它们的地方于是可以只声明自己真正需要的那一节，而不是整份配置。
     * 装配写在这里而不是在那几个类上加注解：<b>它们不带任何框架注解，这一点是有意的</b>——
     * 一旦挂上 {@code @ConfigurationProperties}，同一批配置键就有了两个绑定入口，
     * 编译期生成的配置元数据也会多出一份同名条目。
     * @return 网络配置
     */
    @Bean
    public NetworkProperties coreNetworkProperties() {
        return network;
    }

    /**
     * 网络线程池配置
     * @return 网络线程池配置
     */
    @Bean
    public NetworkThreadProperties coreNetworkThreadProperties() {
        return networkThread;
    }

    /**
     * 日志配置
     * @return 日志配置
     */
    @Bean
    public LogProperties coreLogProperties() {
        return log;
    }

    /**
     * 直播配置
     * @return 直播配置
     */
    @Bean
    public LiveProperties coreLiveProperties() {
        return live;
    }

    /**
     * 数据源配置
     * @return 数据源配置
     */
    @Bean
    public DatasourceProperties coreDatasourceProperties() {
        return datasource;
    }

    /**
     * 追加在使用者字体表之后的默认字体，按操作系统挑
     * <p>
     * 「内置」「内置表情」「内置符号」是随程序发布的三份字体（中文、单色表情、西文与符号），
     * 由报告图插件按这几个词从类路径读；其余是系统字体名，没装的那一项启动时跳过。
     * <p>
     * Linux 上表情只用随程序发布的单色字体，并且排在所有系统字体之前：
     * Java 画不出 Noto Color Emoji 这类彩色表情字体，而它们照样报告自己「显示得出」，
     * 谁排在前面，表情就被画成一片空白。西文字母与符号由「内置符号」先补，
     * 末位的 SansSerif 是 Java 的逻辑字体，只作最后一层兜底。
     *
     * @param osName 操作系统名，取自 {@code os.name}
     * @return 默认字体表，顺序即优先级
     */
    public static List<String> defaultFonts(String osName) {
        String os = osName.toLowerCase();
        List<String> fonts = new ArrayList<>();
        fonts.add("内置");
        if (os.contains("win")) {
            fonts.addAll(Arrays.asList("微软雅黑", "宋体", "Segoe UI Emoji", "Segoe UI Symbol", "Arial", "SansSerif"));
        } else if (os.contains("mac")) {
            fonts.addAll(Arrays.asList("PingFang SC", "Apple Color Emoji", "SansSerif"));
        } else {
            // 系统中文字体补随程序发布的那份没有的字（如韩文）：sudo apt install -y fonts-noto-cjk
            fonts.addAll(Arrays.asList("内置表情", "Noto Sans CJK SC", "内置符号", "SansSerif"));
        }
        return fonts;
    }

    /**
     * 历代默认字体表，按操作系统挑，旧的在前，最后一代即 {@link #defaultFonts}
     * <p>
     * 以前程序第一次写出配置文件时，把运行中的整张字体表——即当时的默认表——一并写进了
     * {@code fonts}。这里列的就是可能这样落进配置文件的每一张，供启动时认出来。
     * <b>默认表以后再改，要把改之前那张加进来</b>：漏了那一代，照它存着的实例就认不出。
     *
     * @param osName 操作系统名，取自 {@code os.name}
     * @return 历代默认表
     */
    static List<List<String>> pastDefaultFonts(String osName) {
        String os = osName.toLowerCase();
        List<String> first;
        if (os.contains("win")) {
            first = List.of("内置", "微软雅黑", "宋体", "Segoe UI Emoji", "Segoe UI Symbol", "Arial", "SansSerif");
        } else if (os.contains("mac")) {
            first = List.of("内置", "PingFang SC", "Apple Color Emoji", "SansSerif");
        } else {
            // 2026-09-17 以前（5.5.1 之前的各版）
            first = List.of("内置", "Noto Sans CJK SC", "WenQuanYi Zen Hei", "Noto Color Emoji", "DejaVu Sans", "FreeSans", "SansSerif");
        }
        return List.of(first, defaultFonts(osName));
    }

    /**
     * 配置里这张字体表是不是本系统某一代默认表，即启动时按未设处理的那种
     * <p>
     * 设置页据此说明「这是旧版写下的默认表」，判法与 {@link #fontChain} 同一个，不另抄历代表。
     *
     * @param configured 配置里的字体表
     * @param osName     操作系统名，取自 {@code os.name}
     * @return 与某一代默认表逐项相同时为 true；空表为 false
     */
    public static boolean isPastDefaultFonts(List<String> configured, String osName) {
        return pastDefaultFonts(osName).contains(configured);
    }

    /**
     * 排出挑字用的字体表：使用者的表在前，本系统默认表接后，重复的只留第一次出现的
     * <p>
     * 使用者那张若与本系统某一代默认表逐项相同，那是旧版程序自己写下的，当作没设：
     * 否则它会一直压在新默认表前面——2026-09-17 以前装在 Linux 上的实例，
     * 旧表里的彩色表情字体排在「内置表情」前面，表情就一直画成空白。
     * 改过哪怕一项的表是使用者自己的，照旧排前。
     *
     * @param configured 配置里的字体表
     * @param osName     操作系统名，取自 {@code os.name}
     * @return 字体表，顺序即优先级
     */
    public static List<String> fontChain(List<String> configured, String osName) {
        Set<String> chain = new LinkedHashSet<>();
        if (!pastDefaultFonts(osName).contains(configured)) {
            chain.addAll(configured);
        }
        chain.addAll(defaultFonts(osName));
        return new ArrayList<>(chain);
    }

    @PostConstruct
    public void init() {
        String os = System.getProperty("os.name");
        if (!paint.getFonts().isEmpty() && pastDefaultFonts(os).contains(paint.getFonts())) {
            // 本类的 log 是「日志」那一节配置，这里现取一个
            LoggerFactory.getLogger(NovaCoreProperties.class)
                    .info("配置项 novabot.core.paint.fonts 是旧版程序写下的默认字体表, 按未设处理, 使用本版默认表");
        }
        paint.fontChain = fontChain(paint.getFonts(), os);

        for (TextWithStyle extra : paint.getExtraCopyrights()) {
            if (extra.getFont() != null) {
                if (extra.getSize() != 0) {
                    extra.setFont(extra.getFont().deriveFont(extra.getStyle(), extra.getSize()));
                } else {
                    extra.setFont(extra.getFont().deriveFont(extra.getStyle()));
                }
            }
        }
    }
}
