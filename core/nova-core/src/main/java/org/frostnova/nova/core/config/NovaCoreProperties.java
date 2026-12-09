package org.frostnova.nova.core.config;

import org.frostnova.nova.core.config.ui.TimestampedFileBackup;
import org.frostnova.nova.core.model.Sender;
import org.frostnova.nova.core.model.TextWithStyle;
import org.frostnova.nova.core.plugin.config.ConfigDanger;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigFileOnly;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;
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
import org.springframework.boot.context.properties.NestedConfigurationProperty;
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
 * 其余各节随本类装配，使用方通过本类的 getter 访问；其中控制台配置定义在本类内。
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
    @NestedConfigurationProperty
    private final PaintProperties paint = new PaintProperties();

    @Getter
    @NestedConfigurationProperty
    private final CoreMailProperties mail = new CoreMailProperties();

    @Getter
    private final ConfigUi configUi = new ConfigUi();

    @Getter
    @NestedConfigurationProperty
    private final AlertProperties alert = new AlertProperties();

    @Getter
    @NestedConfigurationProperty
    private final PushProperties push = new PushProperties();

    /**
     * 聊天命令相关
     */
    @Getter
    @Setter
    @NestedConfigurationProperty
    private final CommandProperties command = new CommandProperties();

    /**
     * 事件触发外部命令相关
     */
    @Getter
    @Setter
    @NestedConfigurationProperty
    private final ExecProperties exec = new ExecProperties();

    /**
     * 事件时间线相关
     */
    @Getter
    @Setter
    @NestedConfigurationProperty
    private final TimelineProperties timeline = new TimelineProperties();

    /**
     * 非插件实现的推送平台配置。
     */
    @Getter
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("内置推送平台")
    // 结构复杂，控制台改不了（只能在配置文件里逐行填），不占常用区一整行；仍留在高级里可搜可跳
    @ConfigLevel(ConfigLevel.Level.ADVANCED)
    @ConfigFileOnly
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
        @ConfigFileOnly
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
         * 导航末尾的外部链接，每行一个「名字|地址」，最多 8 条，登录后可见。
         */
        @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
        @ConfigLabel("控制台导航链接")
        @ConfigLevel(ConfigLevel.Level.ADVANCED)
        @ConfigSummary("每行「名字|地址」，最多 8 条。名字 1–16 字，HTTP 或 HTTPS 地址限 512 字符，不含用户名或密码。"
                + "中文域名请填转换后的 xn-- 形式。保存后刷新控制台。")
        private List<String> navLinks = List.of();

        @Getter(AccessLevel.NONE)
        @Setter(AccessLevel.NONE)
        private volatile List<ConfigUiNavLink> publishedNavLinks = List.of();

        public void setNavLinks(List<String> rows) {
            List<String> snapshot = Collections.unmodifiableList(new ArrayList<>(rows));
            List<ConfigUiNavLink> links = ConfigUiNavLink.fromConfig(snapshot);
            navLinks = snapshot;
            publishedNavLinks = links;
        }

        public List<ConfigUiNavLink> navigationLinks() {
            return publishedNavLinks;
        }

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
            @ConfigSummary("须与账户中心发现文档的 issuer 完全一致。例：https://accounts.example.com/realms/novabot。")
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
            @ConfigSummary("空格分隔，必须包含 openid。例：openid profile email offline_access。")
            private String scopes = "openid profile email offline_access";

            /** 回调地址须与账户中心登记的值一致。留空时只在用本机地址打开控制台时按请求推导。例：https://console.example.com/config/api/oidc/callback。 */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("统一登录 · 回调地址")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigSummary("填在账户中心登记的完整回调地址。留空时只有用 localhost、127.0.0.1 或 ::1 打开控制台才能用统一登录。回环地址允许 HTTP，其余必须 HTTPS。")
            private String redirectUri = "";

            /** 账户中心管理页地址，供成员管理跳转使用，可留空。例：https://accounts.example.com/admin/novabot/console/。 */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("统一登录 · 账户管理页")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigSummary("请填账户中心里可直接管理用户、新建账号的完整 HTTPS 网页地址，不是发现文档地址。可留空，此时隐藏“账户中心”和“新建成员”。")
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
            @ConfigSummary("例：" + DEFAULT_SOURCE + "。")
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
            @ConfigFileOnly
            private int acceptedVersion = 0;

            /**
             * 同意协议的时间，ISO 格式，留空表示尚未同意；只作凭据，不参与任何判断。
             */
            // 日后要回答「这台机器上是什么时候同意的」时，答案得在盘上，而不是靠人回忆。
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("协议同意 · 时间")
            @ConfigLevel(ConfigLevel.Level.COMMON)
            @ConfigFileOnly
            private String acceptedAt = "";

            /**
             * 同意是从哪条通道点下的：password 是输过密码后同意，operator-token 是凭启动令牌进来后同意。留空表示说不出是谁点的，下次登录会再确认一次。
             */
            // 4.4.0 及更早的版本在登录之前就让人点同意，写下的正是空记录——那时任何
            // 能连上控制台端口的程序都写得下它，因此它证明不了使用者本人确实看过。
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("协议同意 · 通道")
            @ConfigLevel(ConfigLevel.Level.COMMON)
            @ConfigFileOnly
            private String acceptedBy = "";

            /**
             * 同意协议的管理员显示名，留空表示旧记录未保存确认人；不参与协议有效性判断。
             */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("协议同意 · 确认人")
            @ConfigLevel(ConfigLevel.Level.COMMON)
            @ConfigFileOnly
            private String acceptedActor = "";

            /** 确认人与同意记录的对应信息，由程序保存。 */
            @ConfigEffect(ConfigEffect.Effect.RESTART)
            @ConfigLabel("协议同意 · 记录关联")
            @ConfigLevel(ConfigLevel.Level.ADVANCED)
            @ConfigFileOnly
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
