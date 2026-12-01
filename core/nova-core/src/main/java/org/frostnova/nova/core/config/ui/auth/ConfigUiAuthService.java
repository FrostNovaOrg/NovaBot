package org.frostnova.nova.core.config.ui.auth;

import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.plugin.console.ConfigurationFile;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.ConfigurationFileService;
import org.frostnova.nova.core.config.ui.ConfigurationKeyAliases;
import org.frostnova.nova.core.config.ui.auth.oidc.OidcClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.frostnova.nova.core.protocol.StandbyPhases;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.source.ConfigurationProperty;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.origin.Origin;
import org.springframework.boot.origin.PropertySourceOrigin;
import org.springframework.boot.origin.TextResourceOrigin;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 配置界面的登录校验
 * <p>
 * <b>口令登录是可选的，默认不开。</b>不配口令时面板维持原样：仅回环地址可达、地址栏带令牌即进，
 * 单机使用不需要为此多输一次密码。填了口令才切换到「登录换会话」的模式，
 * 那是把面板暴露到公网时才需要的形态。
 * <p>
 * 开启后<b>令牌不再作为凭据</b>：公网地址栏里带着长期令牌等于把钥匙贴在门上，
 * 而会话有期限、可注销、可因改口令而全部失效，令牌这三样都做不到。
 */
@Slf4j
public class ConfigUiAuthService implements SmartLifecycle, EnvironmentAware {
    /**
     * 失败提示一律用这一句
     * <p>
     * 不区分「口令错」与「验证码错」：分开说等于告诉攻击者口令已经猜对了，
     * 二次验证就只剩六位数字要试。
     */
    private static final String INVALID = "密码或验证码不正确";

    /**
     * 登录口令所在的配置项。填明文时构造里换成哈希，写回排在过门核配置之后
     */
    public static final String PASSWORD_PROPERTY = "novabot.core.config-ui.auth.password";

    /**
     * 二次验证开关所在的配置项
     */
    public static final String TOTP_PROPERTY = "novabot.core.config-ui.auth.totp";

    /**
     * 二次验证密钥所在的配置项
     */
    public static final String TOTP_SECRET_PROPERTY = "novabot.core.config-ui.auth.totp-secret";

    /**
     * 「忘记口令」启动令牌通道开关所在的配置项
     */
    public static final String OPERATOR_TOKEN_PROPERTY = "novabot.core.config-ui.auth.operator-token";

    /**
     * 四个认证项的规范名
     * <p>
     * 拦截按规范名比，不按字面比：{@code config-ui}、{@code configUI}、{@code config_ui} 同形，
     * 只认字面相等会把宽松写法放进来，重启后 Spring 宽松绑定仍会把它认成同一项。
     */
    private static final Set<String> DEDICATED_AUTH_CANONICAL = Set.of(
            canonicalName(PASSWORD_PROPERTY),
            canonicalName(TOTP_PROPERTY),
            canonicalName(TOTP_SECRET_PROPERTY),
            canonicalName(OPERATOR_TOKEN_PROPERTY));

    /**
     * Spring 宽松绑定下的规范形
     * <p>
     * 同一段里忽略大小写与 {@code -}、{@code _}，段与段之间仍用 {@code .} 分开：
     * {@code totp-secret}、{@code totpSecret}、{@code TOTP_SECRET} 同形，
     * 而 {@code totp.secret} 是两段，与它们都不同。
     * 自己算而不是调 {@code ConfigurationPropertyName.of}：后者遇到控制字符直接抛，
     * 而这里的输入可能是攻击者给的任意串——要能比完再拒，不是比到一半就炸。
     * @param name 配置项名
     * @return 规范形
     */
    public static String canonicalName(String name) {
        if (name == null || name.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(name.length());
        int start = 0;
        for (int i = 0; i <= name.length(); i++) {
            if (i == name.length() || name.charAt(i) == '.') {
                for (int j = start; j < i; j++) {
                    char c = name.charAt(j);
                    if (c == '-' || c == '_') {
                        continue;
                    }
                    sb.append(Character.toLowerCase(c));
                }
                if (i < name.length()) {
                    sb.append('.');
                }
                start = i + 1;
            }
        }
        return sb.toString();
    }

    /**
     * 这一项是不是只能走专用口的认证键
     * <p>
     * 闭集只有四项：口令、二次验证开关、二次验证密钥、「忘记口令」的启动令牌通道。
     * 口令与二次验证改的时候要过旧口令或当前动态码。启动令牌通道打开后，
     * 启动日志会打印一个绕过口令与二次验证的直进地址。
     * 通用保存若直接改，一枚已登录会话就能换掉门或打开那条通道。
     * 同一前缀下日后新增的机密键不会自动算进来——要进专用口，须写进本方法并改对应测试。
     * @param name 配置项名，现行键或旧位置均可
     * @return 是专用口那几项时为 true
     */
    public static boolean isDedicatedAuthKey(String name) {
        return isDedicatedAuthKey(name, ConfigurationKeyAliases.core());
    }

    /**
     * 这一项是不是只能走专用口的认证键
     * @param name 配置项名，现行键或旧位置均可
     * @param aliases 合并后的改名表
     * @return 是专用口那几项时为 true
     */
    public static boolean isDedicatedAuthKey(String name, ConfigurationKeyAliases aliases) {
        if (name == null || name.isBlank()) {
            return false;
        }

        // 原名与解析到的现行名都按规范形比：宽松写法、大小写、别名一律认出来
        String current = aliases.currentName(name);
        return DEDICATED_AUTH_CANONICAL.contains(canonicalName(name))
                || DEDICATED_AUTH_CANONICAL.contains(canonicalName(current));
    }

    /**
     * 这批键里有没有只能走专用口的认证项
     * @param names 配置项名
     * @return 有则为 true
     */
    public static boolean containsDedicatedAuthKey(Iterable<String> names) {
        return containsDedicatedAuthKey(names, ConfigurationKeyAliases.core());
    }

    /**
     * 这批键里有没有只能走专用口的认证项
     * @param names 配置项名
     * @param aliases 合并后的改名表
     * @return 有则为 true
     */
    public static boolean containsDedicatedAuthKey(Iterable<String> names, ConfigurationKeyAliases aliases) {
        if (names == null) {
            return false;
        }
        for (String name : names) {
            if (isDedicatedAuthKey(name, aliases)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 并发闸门拦下时建议等待的时长
     * <p>
     * 这是瞬时拥塞，不是锁定，所以给的是「几秒钟」而不是「几分钟」——
     * 两者若共用一个数量级，界面上就分不出「服务器忙」和「你被锁了」。
     */
    private static final Duration BUSY_RETRY_AFTER = Duration.ofSeconds(5);

    /**
     * 提示里服务器时间的写法
     */
    private static final DateTimeFormatter TOTP_CLOCK_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault());

    /**
     * 改口令时同一把会话连错几次旧口令，就注销这一把
     * <p>
     * 取 5，与登录锁定的默认次数相同：手滑输错一两次不受影响，一时想不起口令的人也有几次机会。
     * 不做成配置项：多一个键只是多一处能把它调成「不设限」的地方。
     */
    public static final int CURRENT_PASSWORD_MISSES_BEFORE_SIGN_OUT = 5;

    private final ConfigUiSessionStore sessions;

    private ConfigUiAccountStore accounts;
    private OidcClient oidc;

    private final LoginThrottle throttle;

    /**
     * 用于把哈希写回配置文件。测试中可为 null，此时只提示不落盘
     */
    private final ConfigurationFileService fileService;

    private Environment environment;

    private boolean environmentSupplied;

    /**
     * 口令哈希，未启用口令登录时为 null
     * <p>
     * 可变的：改口令要<b>当场</b>生效。等下次重启才认新口令的话，中间这段时间里
     * 界面说「已改」而门上认的还是旧的那一把——而这件事从界面上完全看不出来。
     */
    private volatile String passwordHash;

    /**
     * 构造时换算出的明文。非 null 时，过门核配置之后把哈希写回，换掉这一份。
     * 没配口令、或配置里已经是哈希时为 null。
     */
    private final String plaintextToReplace;

    /**
     * 写回只尝试一次
     */
    private boolean hashWriteAttempted;

    private volatile boolean running;

    /**
     * 是否要求二次验证
     * <p>
     * 可变的：在设置页开关它要当场生效，理由同上。开与关都得先过一次验证器
     * （开要绑定并输一次码，关要输一次现码），因此这一位不会被误拨。
     */
    private volatile boolean totpEnabled;

    /**
     * 已绑定的 2FA 密钥，尚未绑定时为 null
     * <p>
     * 绑定可以在运行期完成，因此是可变的
     */
    private volatile String totpSecret;

    /**
     * 独立构造且没有文件服务时使用的二次验证进度。
     */
    private Long lastUsedTotpStep;

    private final TotpStepStore totpSteps;

    private boolean totpStartupNotice;

    private boolean totpRuntimeNotice;

    private boolean totpStorageNotice;

    private boolean totpClockNotice;

    /**
     * 消费时间步时用的锁，避免两趟同时通过校验后都写上同一格
     */
    private final Object totpConsumeLock = new Object();

    /**
     * 登录设置的代次：换口令、开关二次验证各进一代
     * <p>
     * 一趟登录签出的会话要与签发那一刻的登录设置相符。登录在核凭据之前记下代次，
     * 签发之后再对一次，对不上就收回这一把，让人按现在的设置再登。
     * <p>
     * 🔴 <b>先改设置、再进代次</b>，次序不能反：读到新代次的登录必须同时看得到新设置。
     */
    private final AtomicLong policyGeneration = new AtomicLong();

    /**
     * 取当前时刻。构造时注入是为了判据能把时间往前拨，
     * <b>而不是靠 sleep 去等一个真实的窗口</b>——那种判据慢到最后一定会被人关掉。
     * <p>
     * 🔴 还有一层更要紧的：不注入的话，<b>判据量的是「这台机器有多快」</b>。
     * 全局桶按传进来的时刻线性回满，而口令校验走的是 PBKDF2，几次校验就是一两秒；
     * 那一两秒足够让桶悄悄回上半个令牌，于是同一条判据在快机器上绿、在慢机器上红。
     * 它当初是靠「记下测试开始前的时刻，最后拿那个更早的时刻去抽桶」绕过去的——
     * 绕得过一次，但那条判据从此量的就不是它声称要量的东西了。
     */
    private final Supplier<Instant> clock;

    /**
     * 独立构造时约定配置来自主文件；由容器管理时会注入实际环境并核对来源。
     */
    public ConfigUiAuthService(NovaCoreProperties.ConfigUi.Auth properties, ConfigUiSessionStore sessions,
                               LoginThrottle throttle, ConfigurationFileService fileService) {
        this(properties, sessions, throttle, fileService, Instant::now);
    }

    public ConfigUiAuthService(NovaCoreProperties.ConfigUi.Auth properties, ConfigUiSessionStore sessions,
                               LoginThrottle throttle, ConfigurationFileService fileService,
                               Environment environment) {
        this(properties, sessions, throttle, fileService);
        setEnvironment(environment);
    }

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
        this.environmentSupplied = true;
    }

    ConfigUiAuthService(NovaCoreProperties.ConfigUi.Auth properties, ConfigUiSessionStore sessions,
                        LoginThrottle throttle, ConfigurationFileService fileService,
                        Supplier<Instant> clock) {
        this.sessions = sessions;
        this.throttle = throttle;
        this.fileService = fileService;
        this.clock = clock;
        StartupPassword resolved = resolvePasswordHash(properties.getPassword());
        this.passwordHash = resolved.hash();
        this.plaintextToReplace = resolved.plaintextToReplace();
        this.totpEnabled = properties.isTotp();
        this.totpSecret = blankToNull(properties.getTotpSecret());

        this.lastUsedTotpStep = TotpGenerator.currentStep(clock.get());
        this.totpSteps = fileService == null ? null : new TotpStepStore(
                () -> Path.of(fileService.describeConfigPath()), lastUsedTotpStep,
                () -> TotpGenerator.currentStep(clock.get()));

        if (isEnabled() && this.totpEnabled && this.totpSecret == null) {
            log.warn("配置界面已启用口令登录但尚未绑定验证器, 请在界面上完成绑定");
        }
    }

    @Autowired
    public void setOidcClient(OidcClient oidc) { this.oidc = oidc; }

    public boolean oidcEnabled() { return isEnabled() && oidc != null && oidc.isEnabled(); }

    /**
     * 成员账号此刻能不能登录控制台
     * <p>
     * 成员只有单点登录一条路：口令、通行密钥、启动令牌换出来的都是本地管理员的会话
     * （见 {@code issueLocal}），只有 {@link #issueForOidc} 给别的账号签会话。
     * 所以成员此刻能不能登录就是单点登录此刻开没开；开关每次现算（口令可以在运行期设下或撤掉），
     * 访问令牌那边每个请求都问这里，开回来后下一个请求就恢复。
     * 以后成员多了别的登录方式，改这一处。
     * @return 成员此刻能登录时为 true
     */
    public boolean memberSignInOpen() { return oidcEnabled(); }

    public boolean oidcCallbackSetupNeeded() { return oidcEnabled() && oidc.callbackSetupNeeded(); }

    public boolean oidcCreateSupported() { return oidcEnabled() && oidc.createSupported(); }

    public String oidcManagementUri() {
        return oidc == null ? "" : oidc.managementUri().map(Object::toString).orElse("");
    }

    @Autowired
    public void setAccounts(ConfigUiAccountStore accounts) { this.accounts = accounts; }

    public ConfigUiAccount account(ConfigUiSession session) {
        if (accounts == null && ConfigUiAccount.LOCAL_ID.equals(session.getAccountId())) {
            return ConfigUiAccount.local(session.getIssuedAt());
        }
        return accounts == null ? null : accounts.find(session.getAccountId()).orElse(null);
    }

    public boolean freshLocal(ConfigUiSession session) {
        if (session == null || session.getChannel() == ConfigUiSession.Channel.OIDC) return false;
        Instant now = clock.get();
        return !session.getIssuedAt().isAfter(now) && now.isBefore(session.getIssuedAt().plus(Duration.ofMinutes(10)))
                && validate(session.getId()).isPresent();
    }

    public ConfigUiSession issueForOidc(String accountId, String clientIp,
            OidcClient.Login login) {
        ConfigUiSession session = sessions.issueForAccount(clientIp, clock.get(), ConfigUiSession.Channel.OIDC,
                null, accountId, login);
        log.info("配置界面登录: {}, 方式: oidc", account(session).actor());
        return session;
    }

    public int logoutOidcIdentity(OidcClient.Logout logout) {
        return sessions.revokeOidcIdentity(logout.issuer(), logout.subject(), logout.sid());
    }

    public int logoutAccount(String accountId) { return sessions.revokeAccount(accountId); }

    public int logoutOidcAccount(String accountId) { return sessions.revokeOidcAccount(accountId); }

    /**
     * 是否启用了口令登录
     * <p>
     * 🔴 <b>现算，不是启动时定死的一位。</b>此前它在构造时就固定了，于是在一台还没上锁的机器上
     * 设下第一把口令<b>不会让门换成登录形态</b>——界面说「已上锁」，而访问令牌照旧进得来，
     * 且这件事从界面上看不出任何异常。免配置起步之后这是常态：装好的实例本来就没有口令，
     * <b>第一把口令一定是在运行期设下的</b>。
     * <p>
     * 口令哈希在不在，就是这道门开着还是关着——不另存一位，两处迟早说两种话。
     * @return 启用时为 true
     */
    public boolean isEnabled() {
        return passwordHash != null;
    }

    /**
     * 登录时是否要输验证码
     */
    public boolean totpRequired() {
        return totpEnabled && totpSecret != null;
    }

    /**
     * 是否该提示用户去绑定验证器
     */
    public boolean totpPending() {
        return isEnabled() && totpEnabled && totpSecret == null;
    }

    /**
     * 现在能不能走一遍绑定验证器
     * <p>
     * 与 {@link #totpPending()} 分开：那一问答的是「要不要主动提示他去绑」，
     * 而这一问答的是「他自己点了开关时，绑定这条路走不走得通」。
     * <b>不看 {@code totpEnabled}</b>——设置页里把二次验证从关拨到开，正是要先绑上再开，
     * 拿那一位当前提的话，人得先重启一次才绑得了，而重启会断开全部直播间长连接。
     * @return 可以绑定时为 true
     */
    public boolean canEnrollTotp() {
        return isEnabled() && totpSecret == null;
    }

    /**
     * 二次验证此刻开着没有
     * <p>
     * 与 {@link #totpRequired()} 分开：那一问答的是「这次登录要不要输码」（还得有密钥才算数），
     * 而这一问答的是设置页上那个开关的位置。
     * @return 开着时为 true
     */
    public boolean totpEnabled() {
        return totpEnabled;
    }

    /**
     * 签发一把新的绑定引导密钥，挂在本会话上
     * <p>
     * <b>每次打开绑定都换新</b>：别人偷到 Cookie 先打开绑定读走的那把，主人之后打开
     * 拿到的是新的一把，绑不上别人的。本会话至多留最近三把（见 {@link ConfigUiSession}），
     * 刷新过页面或两处入口各开过一次，照旧能用先扫的那张码绑定。
     * @param session 当前会话
     * @return Base32 密钥
     */
    public String issuePendingSecret(ConfigUiSession session) {
        String secret = TotpGenerator.generateSecret();
        session.addPendingSecret(secret);
        return secret;
    }

    /**
     * 校验绑定引导中输入的验证码，在本会话那几把待绑密钥里找认中的那把
     * <p>
     * 只校验、不落盘：密钥要先写进配置文件成功，才能真正启用。顺序反过来的话，
     * 写文件失败就会出现「界面说绑好了，重启后却又要重新绑」，而中间这段时间登录要输的
     * 是一个没人记得的密钥。
     * <p>
     * 认中哪一把就回哪一把：用户可能扫的是先前那张码，绑上的必须是他扫的那把，
     * 否则界面说绑好了，验证器里那条却对不上号。
     * <p>
     * <b>认中时把命中的时间步一并交出</b>（与登录那条路共用 {@link TotpGenerator#matchingStep}
     * 这一份时间步算法），记成用过由办成绑定的那一步去办：这一步自己不记，
     * 码不对、存盘失败之后用户才在同一格里重试得了。
     * @param session 当前会话
     * @param code 用户输入的验证码
     * @return 校验通过时返回认中的那把待启用密钥与它那一格的时间步
     */
    public Optional<PendingEnroll> verifyPending(ConfigUiSession session, String code) {
        Instant now = clock.get();
        for (String secret : session.pendingSecrets()) {
            Long step = TotpGenerator.matchingStep(secret, code, now);
            if (step != null) {
                return Optional.of(new PendingEnroll(secret, step));
            }
        }
        return Optional.empty();
    }

    /**
     * 保存已确认密钥的进度，然后启用密钥并清理本会话的待绑信息。
     * @param session 当前会话，可为 null
     * @param secret Base32 密钥
     * @param verifiedStep 已确认的时间步
     */
    public void activateTotp(ConfigUiSession session, String secret, long verifiedStep) {
        activateTotp(session, secret, verifiedStep, () -> { });
    }

    /**
     * 保存进度与配置后启用密钥。配置未保存成功时保留待绑信息，供再次提交。
     * @param session 当前会话，可为 null
     * @param secret Base32 密钥
     * @param verifiedStep 已确认的时间步
     * @param saveConfiguration 保存配置的操作
     */
    public void activateTotp(ConfigUiSession session, String secret, long verifiedStep, Runnable saveConfiguration) {
        synchronized (totpConsumeLock) {
            if (totpSteps != null) {
                try {
                    totpSteps.record(secret, verifiedStep);
                } catch (IOException | RuntimeException e) {
                    noteTotpStorage();
                    throw new IllegalStateException("二次验证记录未能保存");
                }
            }
            saveConfiguration.run();
            lastUsedTotpStep = verifiedStep;
        }
        this.totpSecret = secret;
        if (session != null) {
            session.clearPendingSecrets();
        }
        this.totpEnabled = true;
        policyGeneration.incrementAndGet();
        log.info("配置界面已绑定验证器, 之后登录需要额外输入动态验证码");
    }

    /**
     * 校验并消费一个当前有效的验证码
     * <p>
     * 给「关掉二次验证」那条路用：关掉这道防线的人得先证明他此刻手里就有那个验证器。
     * 少了这一步，一枚被偷走的会话 Cookie 就能把二次验证卸掉。
     * <p>
     * <b>匹配到时间步后就消费那一格</b>，与登录那条路共用 lastUsedTotpStep：登录刚用过的码
     * 不能再拿来关，同一格或更早的格一律拒。密码核对由调用方先做完，密码错的那一趟走不到这里。
     * @param code 使用者输入的验证码
     * @return 密钥还没绑定、验证码不对、或这一格已经用过时为 false
     */
    public boolean verifyCurrentCode(String code) {
        String secret = totpSecret;
        if (secret == null) {
            return false;
        }
        Long step = TotpGenerator.matchingStep(secret, code, clock.get());
        return step != null && consumeTotpStep(secret, step);
    }

    /**
     * 关掉二次验证
     * <p>
     * <b>连密钥一起清掉</b>，不只是把那一位拨到关：留着一个谁也不再用的密钥躺在配置里，
     * 下次重新开启时它会被直接沿用，而使用者以为自己是新绑了一把——
     * 那把「新」的其实是几个月前那把，中间它一直明文躺在盘上。
     * <p>
     * 本会话的待绑密钥一并清掉：关都关了，那几把旧码不该再被认中。
     * @param session 当前会话，可为 null（不经关断那条路直接落状态时）
     */
    public void disableTotp(ConfigUiSession session) {
        this.totpSecret = null;
        if (session != null) {
            session.clearPendingSecrets();
        }
        this.totpEnabled = false;
        resetTotpConsume();
        policyGeneration.incrementAndGet();
        log.warn("配置界面已关闭二次验证, 之后登录只校验口令");
    }

    /**
     * 换一个登录口令
     * <p>
     * 只改内存里认的那一把，<b>落盘由调用方办</b>：写文件失败时该不该认新口令，
     * 是一个要由上层决定的问题（认了就出现「重启后又变回旧口令」，不认则界面白改一场），
     * 藏在这里做主的话，两种后果都没人说得清是谁选的。
     * @param hashed 新口令的哈希
     */
    public void applyPasswordHash(String hashed) {
        this.passwordHash = hashed;
        policyGeneration.incrementAndGet();
        if (hashed == null) sessions.revokeAllOidc();
        log.info("配置界面的登录口令已更换");
    }

    /**
     * 改口令时核对旧口令，按会话计连错次数
     * <p>
     * 不走 {@link #checkCredentials}：那一支会连二次验证码一起要，而改口令时手边未必有验证器；
     * 它还会消耗猜口令的全局预算，让一次正常的改口令挤掉别人的登录额度。
     * <p>
     * 🔴 <b>但不能不计次。</b>走到这里的人持有一把有效会话，却未必是主人：偷到 Cookie 的人
     * 若能在这里无限次地猜，猜中就把口令换掉，主人从此登不进来。连错到次数就<b>注销这一把会话</b>，
     * 收回的正是猜的人手里那把钥匙。不记进登录的失败计数：那份计数按来源锁登录，
     * 记进去等于把「锁住主人登录」的按钮递给猜的人。
     * <p>
     * 认不出会话（没带 Cookie，或那一把已失效）时<b>不比对</b>：没处记次数的比对就是不计次的比对。
     * <p>
     * 收明文口令的公开方法只有这一支与 {@link #login}、{@link #checkCredentials}，三支都计次；
     * 不另留只比对不计次的口——偷到 Cookie 的人拿那样一个口能一直猜到中。
     * @param password 明文口令
     * @param sessionId 当前会话标识，可为 null
     * @param clientIp 来源 IP，只用于日志
     * @return 判定，以及再错几次会注销这把会话
     */
    public CurrentPasswordCheck checkCurrentPassword(char[] password, String sessionId, String clientIp) {
        Optional<ConfigUiSession> found = sessions.validate(sessionId, clock.get());
        if (found.isEmpty()) {
            log.warn("配置界面再核现在的密码时认不出当前会话, 已拒绝, 来源: {}", clientIp);
            return new CurrentPasswordCheck(CurrentPasswordVerdict.NO_SESSION, 0);
        }

        ConfigUiSession session = found.get();
        // 没填不算猜：口令留空等于没启用登录，空串不会是现在的口令，这一趟透露不了任何事；
        // 算成一次输错，只会把手滑点了提交的主人往注销那头推。放在认会话之后：认不出会话的照旧先按 NO_SESSION 拒
        if (password == null || password.length == 0) {
            return new CurrentPasswordCheck(CurrentPasswordVerdict.MISSING, 0);
        }

        int attempt = session.countPasswordCheck();
        // 超过次数还走得到这里，只可能是并发打进来、在注销之前就过了会话校验的那几趟：不比对，直接注销
        if (attempt > CURRENT_PASSWORD_MISSES_BEFORE_SIGN_OUT) {
            return signOutAfterMisses(session, clientIp);
        }

        String hash = passwordHash;
        if (hash != null && PasswordHash.verify(password, hash)) {
            session.clearPasswordChecks();
            return new CurrentPasswordCheck(CurrentPasswordVerdict.MATCH, CURRENT_PASSWORD_MISSES_BEFORE_SIGN_OUT);
        }

        if (attempt >= CURRENT_PASSWORD_MISSES_BEFORE_SIGN_OUT) {
            return signOutAfterMisses(session, clientIp);
        }

        log.warn("配置界面再核现在的密码时旧口令不符, 这把会话已连错 {} 次, 来源: {}", attempt, clientIp);
        return new CurrentPasswordCheck(CurrentPasswordVerdict.MISMATCH, CURRENT_PASSWORD_MISSES_BEFORE_SIGN_OUT - attempt);
    }

    private CurrentPasswordCheck signOutAfterMisses(ConfigUiSession session, String clientIp) {
        sessions.revoke(session.getId());
        log.warn("配置界面再核现在的密码时旧口令连错 {} 次, 已注销这把会话, 来源: {}",
                CURRENT_PASSWORD_MISSES_BEFORE_SIGN_OUT, clientIp);
        return new CurrentPasswordCheck(CurrentPasswordVerdict.SIGNED_OUT, 0);
    }

    /**
     * 注销除某一把之外的全部会话
     * <p>
     * 改口令之后必须走一趟：旧口令下建立的会话仍然畅通的话，「改了口令」这个动作
     * 就没能把可能已经泄漏的访问权收回来。留下当前这一把是为了不把刚改完口令的人
     * 当场踢出去——他手上那一把恰恰是刚刚被验过的。
     * @param keepId 留下的会话标识
     * @return 被注销的会话数
     */
    public int logoutOthers(String keepId) {
        int count = sessions.revokeAllExcept(keepId);
        if (count > 0) {
            log.info("配置界面已注销其余 {} 个登录会话", count);
        }
        return count;
    }

    /**
     * 换掉当前这一把会话，并注销别处的全部会话
     * <p>
     * 改口令、开关二次验证成功之后走这一趟，而不是只 {@link #logoutOthers}：偷到 Cookie 的人与主人
     * 握着的可能是<b>同一把</b>，留下当前这一把恰恰就留下了他。换出来的新会话只随这一趟响应交回，
     * 旧标识当场作废——办这件事的人留在里面，拿着旧 Cookie 的人出去。
     * <p>
     * 认不出当前这一把（没带 Cookie、已过期，或并发的另一趟刚把它换走）时<b>什么也不注销</b>，
     * 理由同 {@link ConfigUiSessionStore#revokeAllExcept}：此时按「其余」动刀，刚换出来的那一把也会被踢掉。
     * @param currentId 当前会话标识，可为 null
     * @return 换出来的新会话与注销的别处会话数
     */
    public SessionRotation rotateSession(String currentId) {
        Optional<ConfigUiSession> renewed = sessions.rotate(currentId, clock.get());
        if (renewed.isEmpty()) {
            return new SessionRotation(null, 0);
        }

        return new SessionRotation(renewed.get(), logoutOthers(renewed.get().getId()));
    }

    /**
     * 校验一个会话是否有效
     * @param sessionId 会话标识
     * @return 有效会话，无效时为空
     */
    public Optional<ConfigUiSession> validate(String sessionId) {
        Optional<ConfigUiSession> session = sessions.validate(sessionId, clock.get());
        if (session.isPresent()) {
            ConfigUiAccount account = account(session.get());
            if (account == null || account.status() != ConfigUiAccount.Status.ENABLED
                    || session.get().getChannel() == ConfigUiSession.Channel.OIDC && !oidcEnabled()) {
                sessions.revoke(sessionId);
                return Optional.empty();
            }
        }
        return session;
    }

    /**
     * 为持有启动令牌的运维通道签发会话
     * <p>
     * 不过限流也不记失败：调用方已经验过令牌，走到这里就说明来人能读到本机的启动日志。
     * @param clientIp 来源 IP
     * @return 新会话
     */
    private ConfigUiSession issueLocal(String clientIp, ConfigUiSession.Channel channel, String credentialId) {
        if (accounts != null && channel != ConfigUiSession.Channel.OPERATOR_TOKEN) {
            try {
                accounts.loggedIn(ConfigUiAccount.LOCAL_ID, clock.get());
            } catch (IllegalStateException error) {
                log.warn("配置界面: 本地管理员最近登录时间未能存盘，仍允许本地登录");
            }
        }
        ConfigUiSession session = sessions.issue(clientIp, clock.get(), channel, credentialId);
        if (channel != ConfigUiSession.Channel.OPERATOR_TOKEN) {
            log.info("配置界面登录: 本地管理员, 方式: {}", channel.wire());
        }
        return session;
    }

    public ConfigUiSession issueForOperator(String clientIp) {
        return issueLocal(clientIp, ConfigUiSession.Channel.OPERATOR_TOKEN, null);
    }

    /**
     * 为刚刚设下第一把口令的人签发会话
     * <p>
     * 这一趟他已经写下了口令，不必再登一次。不签发的话，上锁这一刻过滤器切到口令形态，
     * 而令牌形态从来没有过会话 Cookie，下一步接口一律 401，整页刷新落到登录页——
     * 初始设置就断在第一步。
     * @param clientIp 来源 IP
     * @return 新会话
     */
    public ConfigUiSession issueForPassword(String clientIp) {
        return issueLocal(clientIp, ConfigUiSession.Channel.PASSWORD, null);
    }

    /**
     * 为通行密钥验过身的人签发会话
     * <p>
     * <b>不经二次验证，这是有意的。</b>二次验证要补的是「口令可能被撞库、被键盘记录、被肩窥」这件事，
     * 而通行密钥的私钥从未离开过使用者的设备，且用它签名之前设备本身已经问过一次指纹或面容——
     * 那一步比一串六位数字强。再要一次验证码，换来的只是「因为麻烦所以干脆不用通行密钥」。
     * <p>
     * 顺带清掉这个来源的失败记录，与口令登录成功时同法：人已经用一把真钥匙证明了身份，
     * 之前那几次输错的口令不该继续压着他。
     * @param clientIp 来源 IP
     * @return 新会话
     */
    public ConfigUiSession issueForPasskey(String clientIp, String credentialId) {
        throttle.recordSuccess(clientIp);
        return issueLocal(clientIp, ConfigUiSession.Channel.PASSKEY, credentialId);
    }

    /**
     * 注销由某一把通行密钥签发的会话
     * <p>
     * 删钥匙时连带这一手：不然手机丢了删了也白删。{@code keepSessionId} 为发起删除的那把会话，
     * 它照常用——删的人在场、刚过了登录，不把自己踢下线。
     * @param credentialId 凭据 ID
     * @param keepSessionId 留下的会话标识；认不出时传 null
     * @return 被注销的会话数
     */
    public int logoutPasskeySessions(String credentialId, String keepSessionId) {
        return sessions.revokeByPasskey(credentialId, keepSessionId);
    }

    /**
     * 这个来源还要等多久才能再试
     * <p>
     * 通行密钥那条路也要问一次：<b>锁定是按来源计的，不是按凭据种类计的</b>。
     * 各算各的话，正在被爆破口令的那个地址可以转头去猜通行密钥，一次锁定也触发不了。
     * @param clientIp 来源 IP
     * @return 剩余锁定时长，未锁定时为 {@link Duration#ZERO}
     */
    public Duration remainingLockout(String clientIp) {
        return throttle.remainingLockout(clientIp, clock.get());
    }

    /**
     * 记一次失败
     * <p>
     * 给口令之外的登录路子用。与口令那条路<b>共用同一份计数</b>：
     * 分开计等于把同一个来源的可试次数翻倍。
     * @param clientIp 来源 IP
     */
    public void recordFailedAttempt(String clientIp) {
        throttle.recordFailure(clientIp, clock.get());
    }

    /**
     * 二次验证敏感操作开工闸：锁定与全局速率与登录共用同一把桶
     * <p>
     * 关掉、绑定确认都要先过这一关。已登录会话反复猜六位码，不跟登录共用的话
     * 等于给同一把锁开了第二扇门。
     * @param clientIp 来源 IP
     * @return 未锁定且拿到全局额度时 {@link Verdict#OK}
     */
    public CredentialCheck beginSensitiveTotp(String clientIp) {
        Instant now = clock.get();
        Duration lockout = throttle.remainingLockout(clientIp, now);
        if (!lockout.isZero()) {
            return new CredentialCheck(Verdict.LOCKED_OUT, lockout);
        }
        if (!throttle.tryAcquireGlobal(now)) {
            return new CredentialCheck(Verdict.BUSY, BUSY_RETRY_AFTER);
        }
        return new CredentialCheck(Verdict.OK, Duration.ZERO);
    }

    /**
     * 二次验证敏感操作猜错：计入失败，可能触发锁定
     * @param clientIp 来源 IP
     */
    public void failSensitiveTotp(String clientIp) {
        throttle.recordFailure(clientIp, clock.get());
        log.warn("配置界面二次验证敏感操作失败, 来源: {}", clientIp);
    }

    /**
     * 二次验证敏感操作猜对：清掉该来源的失败记录，并把全局额度退还
     * @param clientIp 来源 IP
     */
    public void succeedSensitiveTotp(String clientIp) {
        throttle.recordSuccess(clientIp);
        throttle.refundGlobal();
    }

    /**
     * 注销会话
     */
    public void logout(String sessionId) {
        validate(sessionId).ifPresent(session -> log.info("配置界面退出: {}", account(session).actor()));
        sessions.revoke(sessionId);
    }

    /**
     * 注销全部会话
     * <p>
     * 用在「怀疑 Cookie 泄漏了」的时候。没有这个出口的话，唯一的收回手段就是重启进程——
     * 而重启会断开全部直播间长连接，正在直播时代价不小。
     * @return 被注销的会话数
     */
    public int logoutAll(String sessionId) {
        Optional<ConfigUiSession> current = validate(sessionId);
        if (current.isEmpty()) return 0;
        int count = sessions.revokeAccount(current.get().getAccountId());
        log.info("配置界面退出全部设备: {}, 注销 {} 个登录会话", account(current.get()).actor(), count);
        return count;
    }

    /**
     * 只校验凭据，<b>不签发会话</b>
     * <p>
     * 校验失败时按来源计数，并与登录共用速率限制。
     * @param password 明文口令
     * @param code 二次验证码，未启用二次验证时忽略
     * @param clientIp 来源 IP。<b>反代必须转发真实来源</b>，否则所有失败都记进同一个桶，
     *                 而 {@link LoginThrottle} 恰好是刻意不做全局锁定的
     * @return 判定与需要等待的时长
     */
    public CredentialCheck checkCredentials(char[] password, String code, String clientIp) {
        if (!isEnabled()) {
            return new CredentialCheck(Verdict.AUTH_DISABLED, Duration.ZERO);
        }

        Instant now = clock.get();

        Duration lockout = throttle.remainingLockout(clientIp, now);
        if (!lockout.isZero()) {
            return new CredentialCheck(Verdict.LOCKED_OUT, lockout);
        }

        // 全局速率限制，拦的是换着 IP 来的分布式猜口令：每个地址只试两三次，
        // 按 IP 的锁定一次也触发不了。放在锁定判断之后——已经被锁的地址不该再消耗全局预算
        if (!throttle.tryAcquireGlobal(now)) {
            return new CredentialCheck(Verdict.BUSY, BUSY_RETRY_AFTER);
        }

        // 校验本身很吃 CPU，抢不到名额时直接拒绝而不是排队，否则排队本身就是放大器
        if (!throttle.tryAcquireSlot()) {
            log.warn("配置界面同时进行的登录校验过多, 已拒绝来自 {} 的请求", clientIp);
            // 没真的校验，额度退回去，否则「服务器忙」也在扣猜口令的预算
            throttle.refundGlobal();
            return new CredentialCheck(Verdict.BUSY, BUSY_RETRY_AFTER);
        }

        try {
            String secret = totpEnabled ? totpSecret : null;
            // 两个都算完再判：短路会让「口令对不对」体现在耗时上
            boolean passwordOk = PasswordHash.verify(password, passwordHash);
            Long step = secret == null ? null : TotpGenerator.matchingStep(secret, code, now);
            boolean codeOk = secret == null || step != null;

            if (!passwordOk || !codeOk) {
                throttle.recordFailure(clientIp, now);
                log.warn("配置界面登录失败, 来源: {}", clientIp);
                return new CredentialCheck(Verdict.BAD_CREDENTIALS, Duration.ZERO);
            }

            // 口令错的那一趟不能把码烧掉：上面两个都过了才消费这一格
            if (step != null && !consumeTotpStep(secret, step)) {
                throttle.recordFailure(clientIp, now);
                log.warn("配置界面登录失败, 来源: {}", clientIp);
                return new CredentialCheck(Verdict.BAD_CREDENTIALS, Duration.ZERO);
            }
        } finally {
            throttle.releaseSlot();
        }

        throttle.recordSuccess(clientIp);
        // 校验通过的这一次不算进猜口令的预算：一个人反复进出面板不该把额度耗掉
        throttle.refundGlobal();
        return new CredentialCheck(Verdict.OK, Duration.ZERO);
    }

    /**
     * 登录
     * @param password 明文口令
     * @param code 二次验证码，未启用二次验证时忽略
     * @param clientIp 来源 IP
     * @return 登录结果
     */
    public LoginResult login(char[] password, String code, String clientIp) {
        // 记在核凭据之前，签发之后再对，见 policyGeneration
        long generation = policyGeneration.get();
        CredentialCheck check = checkCredentials(password, code, clientIp);

        return switch (check.verdict()) {
            case OK -> {
                ConfigUiSession session = issueLocal(clientIp, ConfigUiSession.Channel.PASSWORD, null);
                if (policyGeneration.get() != generation) {
                    // 核对之后设置换了：收回这一把，让人按现在的设置再登
                    sessions.revoke(session.getId());
                    log.warn("配置界面登录期间登录方式被更改, 已收回这次签发的会话, 来源: {}", clientIp);
                    yield LoginResult.failure();
                }
                log.info("配置界面登录成功, 来源: {}", clientIp);
                yield LoginResult.success(session);
            }
            case LOCKED_OUT -> LoginResult.lockedOut(check.retryAfter());
            case BUSY -> LoginResult.busy();
            // AUTH_DISABLED 落到这里只可能是调用方没先问 isEnabled()。
            // 按凭据不符处理——没有校验对象绝不是放行的理由
            default -> LoginResult.failure();
        };
    }

    /**
     * 凭据校验的判定
     * <p>
     * 🔴 「口令错」与「验证码错」<b>故意合并</b>成 {@link #BAD_CREDENTIALS} 一个值：
     * 分开说等于告诉攻击者口令已经猜对了，二次验证就只剩六位数字要试。
     * <p>
     * 🔴 但 {@link #LOCKED_OUT} <b>必须与它分开</b>：锁定期内输对的口令<b>也会被拒</b>，
     * 此时若显示「口令不对」，人会去重置一个根本没问题的口令。
     */
    public enum Verdict {
        OK,
        BAD_CREDENTIALS,
        LOCKED_OUT,
        BUSY,
        AUTH_DISABLED
    }

    /**
     * 凭据校验结果
     * @param verdict 判定
     * @param retryAfter 建议等待时长，无需等待时为 {@link Duration#ZERO}
     */
    public record CredentialCheck(Verdict verdict, Duration retryAfter) {
        public boolean ok() {
            return verdict == Verdict.OK;
        }
    }

    /**
     * 改口令时核对旧口令的判定
     */
    public enum CurrentPasswordVerdict {
        /**
         * 旧口令对
         */
        MATCH,

        /**
         * 旧口令不对，这把会话还没连错到次数
         */
        MISMATCH,

        /**
         * 这一趟连错到了次数，这把会话已注销
         */
        SIGNED_OUT,

        /**
         * 认不出当前会话，没有比对
         */
        NO_SESSION,

        /**
         * 认出了会话，但没填旧口令（没有这个字段或是空串）：没有比对，也不记次数
         */
        MISSING
    }

    /**
     * 改口令时核对旧口令的结果
     * @param verdict 判定
     * @param remaining 再错几次会注销这把会话，只在 {@link CurrentPasswordVerdict#MISMATCH} 时有意义
     */
    public record CurrentPasswordCheck(CurrentPasswordVerdict verdict, int remaining) {
    }

    /**
     * 换会话的结果
     * @param session 换出来的新会话，认不出当前这一把时为 null
     * @param revoked 注销的别处会话数，不算换下来的那一把
     */
    public record SessionRotation(ConfigUiSession session, int revoked) {
    }

    /**
     * 绑定引导里认中的一趟：哪把密钥、哪一格
     * @param secret 认中的那把待启用密钥
     * @param step 核中那枚码所在的时间步（RFC 6238 的 counter）
     */
    public record PendingEnroll(String secret, long step) {
    }

    /**
     * 解析配置中的口令
     * <p>
     * 配置文件里既接受哈希串也接受明文。填明文是为了让人直接写个密码进去就能用起来——
     * 构造时当场哈希，内存里用这份哈希；写回配置文件排在过门核配置之后，明文不会留在盘上。
     * <p>
     * <b>不能只打一行日志让使用者自己去抄。</b>那串东西有 80 个字符，
     * 手工复制少一位就再也登不进去，而登录时的报错与「口令输错了」一模一样——
     * 人只会以为是自己记错了密码。这个坑真踩过，掉的就是最后一位。
     * @param configured 配置值
     * @return 内存里用的哈希，以及要不要等过门核配置之后再写回
     */
    private StartupPassword resolvePasswordHash(String configured) {
        String password = blankToNull(configured);
        if (password == null) {
            return new StartupPassword(null, null);
        }

        if (PasswordHash.isHashed(password)) {
            String problem = PasswordHash.describeProblem(password);
            if (problem != null) {
                // 不能因此把口令登录关掉——那等于把已开到公网的面板整个敞开。
                // 但也不能一声不吭：残缺的哈希与任何口令都对不上，
                // 而登录时的报错与「口令输错了」一模一样
                log.error("配置界面的口令哈希不完整（{}），任何口令都无法登录", problem);
                log.error("请在配置界面重新设置一次登录口令；");
                log.error("此时仍可凭启动令牌进入面板，地址见下方日志");
            }
            return new StartupPassword(password, null);
        }

        return new StartupPassword(PasswordHash.hash(password.toCharArray()), password);
    }

    /**
     * 构造时算出的口令，和要不要把明文换掉
     * @param hash 内存里用的哈希，未配置时为 null
     * @param plaintextToReplace 要写回时换掉的明文，不必写回时为 null
     */
    private record StartupPassword(String hash, String plaintextToReplace) {
    }

    /**
     * 把哈希写回配置文件，替换掉那份明文
     * <p>
     * 写回挂在过门之后，中间隔着整个候命期：那会儿旧版还在跑，使用者若在旧版的设置页
     * 改了口令，文件里已是新值——照写会把新口令盖回起动时那份明文的哈希，
     * 过门核配置记下的「待重启」落空，重启后新口令不认。所以写之前先核一眼
     * 文件里还是不是起动时那份明文，不是就不写，留给下次启动读到新值再换。
     * 核对按起动时同样的规整（去首尾空白）比——手写的值常带着引号和首尾空白，
     * 逐字比永远对不上，明文就一直留在文件里。按标准写法在文件里找不到这一项时
     * 也不写回，记一句 warn：这种写法下明文换不成哈希，得让使用者看出来。
     * <p>
     * 写不进去也要继续跑：口令本身是有效的，登录不受影响，
     * 只是文件里还留着明文——那是要提醒使用者的事，不是要拦住启动的事。
     * <p>
     * 这次写回<b>不留备份</b>：旧值正是刚换掉的明文，备份会把它又抄一份放进同一个目录，
     * 而备份按份数轮换，那一份要等之后再存够十次才被挤掉。
     * @param plaintext 换掉的那段明文，只用来核对同目录还有没有副本
     * @param hashed 要写回的哈希
     */
    private void persistHash(String plaintext, String hashed) {
        if (environmentSupplied && !isMainConfigurationSource(environment, fileService, PASSWORD_PROPERTY)) {
            log.info("配置界面的登录口令来自环境变量或命令行等其他配置来源，不写回配置文件");
            return;
        }
        if (fileService == null) {
            log.warn("配置界面的登录口令仍以明文保存在配置文件中");
            return;
        }

        try {
            String current = fileService.read().get(PASSWORD_PROPERTY);
            if (current == null) {
                log.warn("配置界面的登录口令在文件里按标准写法找不到这一项（候命期间删了，或用了别的写法），"
                        + "这次没换成哈希，明文若还在请改成标准写法");
                return;
            }
            if (!plaintext.equals(blankToNull(current))) {
                log.info("配置界面的登录口令在候命期间被改过, 本次不写回哈希, 文件里保持现在的值");
                return;
            }
            fileService.writeWithoutBackup(Map.of(PASSWORD_PROPERTY, hashed));
            log.info("配置界面的登录口令已改为哈希保存, 主配置文件中不再有明文; {}",
                    fileService.backupSituation(PASSWORD_PROPERTY, plaintext));
        } catch (Exception e) {
            log.warn("配置界面的登录口令未能改为哈希保存, 文件中仍是明文: {}", e.getMessage());
        }
    }

    /**
     * 按绑定优先级找到实际生效的一项，只允许有主配置文件完整路径的来源写回。
     * 来源无法确认或无法读取时不写回，不记录来源的值或异常内容。
     * @param environment 绑定配置时使用的环境
     * @param fileService 主配置文件服务
     * @param key 标准配置键
     * @return 实际生效的一项明确来自主配置文件时为 true
     */
    public static boolean isMainConfigurationSource(Environment environment,
                                                    ConfigurationFileService fileService, String key) {
        if (!(environment instanceof ConfigurableEnvironment) || fileService == null) {
            return false;
        }
        try {
            ConfigurationPropertyName name = ConfigurationPropertyName.of(key);
            for (ConfigurationPropertySource source : ConfigurationPropertySources.get(environment)) {
                // 绑定适配器可能吞掉来源读取异常；先查原来源，避免错误地落到后面的文件来源。
                if (source.getUnderlyingSource() instanceof PropertySource<?> underlying) {
                    underlying.getProperty(key);
                }
                ConfigurationProperty property = source.getConfigurationProperty(name);
                if (property == null) {
                    continue;
                }
                Origin origin = property.getOrigin();
                if (origin instanceof PropertySourceOrigin sourceOrigin) {
                    origin = sourceOrigin.getOrigin();
                }
                if (!(origin instanceof TextResourceOrigin textOrigin)) {
                    return false;
                }
                return textOrigin.getResource().getFile().toPath().toAbsolutePath().normalize()
                        .equals(Path.of(fileService.describeConfigPath()));
            }
        } catch (Exception ignored) {
            return false;
        }
        return false;
    }

    /**
     * 同 {@link #isMainConfigurationSource(Environment, ConfigurationFileService, String)}，给只拿到
     * {@link ConfigurationFile} 的插件用
     * <p>
     * 比对要用主配置文件的完整路径，只有核心的实现给得出；别的实现一律当作来源无法确认，不写回。
     * @param environment 绑定配置时使用的环境
     * @param fileService 主配置文件
     * @param key 标准配置键
     * @return 实际生效的一项明确来自主配置文件时为 true
     */
    public static boolean isMainConfigurationSource(Environment environment,
                                                    ConfigurationFile fileService, String key) {
        return fileService instanceof ConfigurationFileService service
                && isMainConfigurationSource(environment, service, key);
    }

    /**
     * 记下这一格已经用过。同一格或更早的格再来一律拒。
     * @param step 命中的时间步
     * @return 消费成功为 true，已经用过为 false
     */
    private boolean consumeTotpStep(String secret, long step) {
        synchronized (totpConsumeLock) {
            if (totpSteps != null) {
                try {
                    boolean consumed = totpSteps.consume(secret, step);
                    noteTotpClock(false);
                    return consumed;
                } catch (IOException | RuntimeException e) {
                    noteTotpStorage();
                    return false;
                }
            }
            if (lastUsedTotpStep != null && step <= lastUsedTotpStep) {
                return false;
            }
            lastUsedTotpStep = step;
            return true;
        }
    }

    /**
     * 二次验证关了，已用过的格作废
     * <p>
     * 绑定换密钥那一步不走这里：它要把已用格记成核中那一格，两件事在一把锁里一步做完
     * （见 {@link #activateTotp}），拆开拿锁会把中间态露给并发的登录。
     */
    private void resetTotpConsume() {
        synchronized (totpConsumeLock) {
            lastUsedTotpStep = null;
        }
    }

    private void initializeTotpSteps() {
        synchronized (totpConsumeLock) {
            if (totpSteps != null && isEnabled() && totpRequired()) {
                try {
                    totpSteps.initialize(totpSecret);
                    noteTotpClock(true);
                } catch (IOException | RuntimeException e) {
                    noteTotpStorage(true);
                }
            }
        }
    }

    private void noteTotpStorage() {
        noteTotpStorage(false);
    }

    private boolean takeTotpNotice(boolean startup) {
        if (startup ? totpStartupNotice : totpRuntimeNotice) {
            return false;
        }
        if (startup) {
            totpStartupNotice = true;
        } else {
            totpRuntimeNotice = true;
        }
        return true;
    }

    private void noteTotpStorage(boolean startup) {
        if (!totpStorageNotice && takeTotpNotice(startup)) {
            totpStorageNotice = true;
            log.error("二次验证记录暂时无法读写，请让程序可读写 {} 及其所在目录，文件内容不完整时从备份恢复，完成后重试。",
                    totpSteps.path());
        }
    }

    /**
     * 记录里最近一次登录的时间晚于服务器当前时间时，说明要等多久、急用时怎么进入。
     */
    private void noteTotpClock(boolean startup) {
        Instant usableFrom = totpSteps.laterThanClockUntil();
        if (usableFrom == null) {
            return;
        }
        if (!totpClockNotice && takeTotpNotice(startup)) {
            totpClockNotice = true;
            long seconds = Duration.between(clock.get(), usableFrom).getSeconds();
            log.error("服务器当前时间早于二次验证记录里最近一次登录的时间，服务器时钟可能往回校正过；"
                            + "在服务器时间追上之前，用验证器登录会失败。约 {} 分钟后（服务器时间 {} 以后）恢复正常登录。"
                            + "急需进入时，把 novabot.core.config-ui.auth.operator-token 改成 true 后重启，"
                            + "用启动日志里的地址进入；日志只看错误或已关闭时，先把 novabot.core.log.console 或 "
                            + "novabot.core.log.file 临时改为 INFO 后重启，用完把这些设置改回原值并把 operator-token 改回 false。",
                    (seconds + 59) / 60, TOTP_CLOCK_TIME.format(usableFrom));
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /**
     * 明文换哈希的写回。挂在 {@link StandbyPhases#AFTER_GATE}，比
     * {@link StandbyPhases#RECHECK} 晚一档：过门核配置先读完文件，这次写回才落盘。
     * 开关关着时同一次启动里照样走到。
     */
    @Override
    public void start() {
        initializeTotpSteps();
        if (!hashWriteAttempted) {
            hashWriteAttempted = true;
            if (plaintextToReplace != null) {
                persistHash(plaintextToReplace, passwordHash);
            }
        }
        running = true;
    }

    @Override
    public void stop() {
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return StandbyPhases.AFTER_GATE;
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    /**
     * 登录结果
     * @param session 登录成功时的会话
     * @param message 失败原因，成功时为 null
     * @param retryAfter 需要等待的时长，未处于锁定时为 {@link Duration#ZERO}
     * @param credentialsRejected 这一趟核过口令与验证码且不对。已被锁、服务器正忙时没核，为 false；
     *                            第 N 次输错正好锁上的那一趟核过，为 true。不说是哪一样不对
     */
    public record LoginResult(ConfigUiSession session, String message, Duration retryAfter,
                              boolean credentialsRejected) {
        public boolean success() {
            return session != null;
        }

        static LoginResult success(ConfigUiSession session) {
            return new LoginResult(session, null, Duration.ZERO, false);
        }

        static LoginResult failure() {
            return new LoginResult(null, INVALID, Duration.ZERO, true);
        }

        static LoginResult lockedOut(Duration remaining) {
            long minutes = LockoutMinutes.toShow(remaining);
            return new LoginResult(null, "登录失败次数过多，请在 " + minutes + " 分钟后重试", remaining, false);
        }

        static LoginResult busy() {
            return new LoginResult(null, "服务器正忙，请稍后重试", BUSY_RETRY_AFTER, false);
        }
    }
}
