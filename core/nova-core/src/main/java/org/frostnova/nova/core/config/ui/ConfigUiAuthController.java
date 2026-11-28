package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.ConsolePaths;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.config.ui.auth.ConfigUiSession;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.config.ui.auth.LockoutMinutes;
import org.frostnova.nova.core.config.ui.auth.PasswordHash;
import org.frostnova.nova.core.config.ui.auth.TotpGenerator;
import org.frostnova.nova.core.util.QrCodeUtil;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 配置界面登录接口
 * <p>
 * 只在配置了登录口令时才真正起作用。未配置时 {@code /state} 会如实回报「未启用」，
 * 前端据此不显示登录页。
 */
@Slf4j
@RestController
@RequestMapping(ConsolePaths.BASE_PATH + "/api/auth")
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiAuthController {
    /**
     * 登录口令所在的配置项，界面上填的明文会被哈希后写回此处
     */
    public static final String PASSWORD_PROPERTY = ConfigUiAuthService.PASSWORD_PROPERTY;

    /**
     * 新口令的最短长度
     * <p>
     * 拦的是「把口令改成 1234 之后忘了自己改过」。不设上限、不要求混字符：
     * 那类规则逼出来的是写在便利贴上的口令，而这台面板的正门另有通行密钥与二次验证。
     */
    private static final int MIN_PASSWORD_LENGTH = 8;

    /**
     * 验证器应用中显示的服务名与账号名
     * <p>
     * 单用户面板没有账号可言，账号名固定即可——它只是让用户在验证器的一长串条目里认出这一条。
     */
    private static final String TOTP_ISSUER = "NovaBot";

    private static final String TOTP_ACCOUNT = "控制台";

    /**
     * 二维码边长，单位：像素
     */
    private static final int QR_CODE_IMAGE_SIZE = 320;

    /**
     * 使用协议的同意记录所在的配置项，点了「同意并继续」后写回此处
     */
    private static final String AGREEMENT_VERSION_PROPERTY = "novabot.core.config-ui.agreement.accepted-version";

    private static final String AGREEMENT_TIME_PROPERTY = "novabot.core.config-ui.agreement.accepted-at";

    private static final String AGREEMENT_BY_PROPERTY = "novabot.core.config-ui.agreement.accepted-by";

    private static final String AGREEMENT_ACTOR_PROPERTY = "novabot.core.config-ui.agreement.accepted-actor";

    private final ConfigUiAuthService authService;

    private final ConfigurationFileService fileService;

    private final NovaCoreProperties.ConfigUi.Auth properties;

    /**
     * 使用协议的同意记录
     * <p>
     * 拿的是配置里那一份本体而不是它的副本：点了同意之后要<b>当场</b>放行，
     * 安全过滤器读的也是同一个对象，不必等下次重启。
     */
    private final NovaCoreProperties.ConfigUi.Agreement agreement;

    public ConfigUiAuthController(ConfigUiAuthService authService, ConfigurationFileService fileService, NovaCoreProperties properties) {
        this.authService = authService;
        this.fileService = fileService;
        this.properties = properties.getConfigUi().getAuth();
        this.agreement = properties.getConfigUi().getAgreement();
    }

    /**
     * 查询登录状态
     * <p>
     * 前端每次加载都要问一次：要不要登录、有没有登录、要不要二次验证码。
     * @return 登录状态
     */
    @GetMapping("/state")
    public JSONObject state(HttpServletRequest request) {
        JSONObject result = new JSONObject();
        result.put("success", true);
        result.put("enabled", authService.isEnabled());
        result.put("totpRequired", authService.totpRequired());
        result.put("oidcEnabled", authService.oidcEnabled());
        result.put("oidcCreateSupported", authService.oidcCreateSupported());

        // 配置文件在不在。界面进首页该不该转到初始设置<b>不再看这一位</b>：同意使用协议
        // 就会写出 application.yml，按文件在不在判的话刚装好的机器会停在空首页。
        // 那一跳改看五步完成了 0 步（home-model 的 shouldOpenSetup）。这一栏仍下发，
        // 旧界面认它时「没这一栏不跳」；取值仍是文件在不在。
        //
        // 配置文件那一侧拿不到时<b>不作答</b>：这一位只有在、不在两种取值，
        // 而「答不上来」不是其中之一。填 false 会把还在用旧界面的人钉死在初始设置页上；
        // 填 true 则是拿一个没有根据的值去答一个本来查得到的问题。
        if (fileService != null) {
            result.put("setupDone", fileService.exists());
        }

        // 协议这一问与「有没有登录」是两件事，未登录也如实回答：
        // 前端要靠这两个值决定摆出口令表单还是协议面板
        result.put("agreementRequired", ConfigUiAgreement.required(agreement));
        result.put("agreementVersion", ConfigUiAgreement.VERSION);

        Optional<ConfigUiSession> session = authService.isEnabled()
                ? authService.validate(sessionId(request)) : Optional.empty();
        var account = request.getAttribute(ConfigUiAccess.ACCOUNT) instanceof ConfigUiAccount recognized
                ? recognized : session.map(authService::account).orElse(null);

        result.put("authenticated", account != null);
        // CSRF 令牌只发给已经持有该会话的人，它本身不是秘密，但发给未登录者没有任何意义
        session.ifPresent(value -> result.put("csrfToken", value.getCsrfToken()));
        if (account != null) {
            if (account.role() == ConfigUiAccount.Role.ADMIN) {
                result.put("oidcCallbackSetupNeeded", authService.oidcCallbackSetupNeeded());
                if (Boolean.TRUE.equals(request.getAttribute(ConfigUiApiInterceptor.SESSION_CHECK_USED))) {
                    result.put("sessionCheckSetupNeeded", true);
                }
            }
            if (authService.oidcEnabled()) result.put("managementUri", authService.oidcManagementUri());
            result.put("accountId", account.id());
            result.put("role", account.role().name());
            result.put("displayName", account.displayName());
            result.put("email", account.email());
            result.put("loginMethod", session.map(value -> value.getChannel().wire())
                    .orElseGet(() -> String.valueOf(request.getAttribute(ConfigUiSecurityFilter.CHANNEL_ATTRIBUTE))));
        }

        // 已登录但还没绑验证器时提示去绑，本次登录按掉过就不再提
        result.put("totpSetupNeeded", authService.totpPending()
                && session.map(value -> authService.account(value).role()
                        == ConfigUiAccount.Role.ADMIN
                        && !value.isTotpSetupDismissed()).orElse(false));
        // 设置页那个开关显示在哪一档，照这一位来而不是照配置项猜：
        // 绑定与关闭都当场生效，配置文件里那一行要到下次重启才被读一遍
        result.put("totpEnabled", authService.totpEnabled());

        // 这个来源还要被锁多少秒。
        //
        // 🔴 给的是「还剩多少」而不是「什么时候解锁」：后者要拿浏览器的钟去减，
        // 而那台电脑的钟未必准——屏幕上的倒计时会因此差出几分钟，甚至是负的。
        result.put("lockedSeconds", remainingLockSeconds(request));

        // 是不是凭启动令牌进来的。控制台顶部那条常驻提醒照这一位显示——
        // 那条通道绕过了口令与二次验证，进来之后第一件事就该是改口令再把它关掉
        result.put("operatorSession", session
                .map(value -> value.getChannel() == ConfigUiSession.Channel.OPERATOR_TOKEN)
                .orElse(false));

        return result;
    }

    /**
     * 这个来源还要被锁多少秒
     * <p>
     * 向上取整：剩 0.4 秒时回 0 会让界面把表单放开，而下一次提交仍然会被拒。
     * @param request 请求
     * @return 剩余秒数，未锁定时为 0
     */
    private long remainingLockSeconds(HttpServletRequest request) {
        Duration remaining = authService.remainingLockout(request.getRemoteAddr());
        return remaining.isZero() || remaining.isNegative() ? 0 : (remaining.toMillis() + 999) / 1000;
    }

    /**
     * 二次验证敏感操作被限流或锁定时的回包
     * <p>
     * 与登录同一把桶，话术却不能写成「登录失败」：人正在关二次验证或绑验证器，
     * 说登录会让他以为走错了口。
     */
    private JSONObject refuseSensitiveTotp(ConfigUiAuthService.CredentialCheck check, HttpServletRequest request) {
        JSONObject result = new JSONObject();
        result.put("success", false);
        result.put("lockedSeconds", remainingLockSeconds(request));
        if (check.verdict() == ConfigUiAuthService.Verdict.LOCKED_OUT) {
            long minutes = LockoutMinutes.toShow(check.retryAfter());
            result.put("message", "尝试次数过多，请在 " + minutes + " 分钟后重试");
        } else {
            result.put("message", "服务器正忙，请稍后重试");
        }
        return result;
    }

    /**
     * 取使用协议全文
     * <p>
     * 文案不随接口下发第二份副本，界面拿到什么就显示什么——
     * 页面里再抄一遍的话，改了文件而没改页面，使用者同意的与文件里写的就不是同一份东西了。
     * @return 协议版本与全文
     */
    @GetMapping("/agreement")
    public JSONObject agreement() {
        JSONObject result = new JSONObject();
        result.put("version", ConfigUiAgreement.VERSION);

        try {
            result.put("text", ConfigUiAgreement.text());
            result.put("success", true);
        } catch (IOException e) {
            log.error("读取使用协议文案失败", e);
            result.put("success", false);
            result.put("message", "读取使用协议失败: " + e.getMessage());
        }

        return result;
    }

    /**
     * 同意使用协议
     * <p>
     * <b>必须先通过身份校验</b>：同意是一个签字动作，签字的人得先被认出来。
     * 反过来（未登录也能点）的话，任何能连上控制台端口的程序都替使用者签得下去，
     * 而那行记录一旦写下，使用者本人就再也不会被问第二次——记录也就证明不了任何事。
     * <p>
     * 认人这件事由安全过滤器办，通道名从它那里接过来：判两遍就会有两个答案，
     * 其中一个迟早与实际放行的依据对不上。
     * @return 同意之后的登录状态
     */
    @PostMapping("/agreement/accept")
    public ResponseEntity<JSONObject> acceptAgreement(HttpServletRequest request) {
        ConfigUiSession.Channel channel = ConfigUiSession.Channel.fromWire(
                String.valueOf(request.getAttribute(ConfigUiSecurityFilter.CHANNEL_ATTRIBUTE)));

        if (channel == null) {
            JSONObject result = new JSONObject();
            result.put("success", false);
            result.put("message", "请先登录，再确认使用协议");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(result);
        }

        agreement.setAcceptedVersion(ConfigUiAgreement.VERSION);
        agreement.setAcceptedAt(OffsetDateTime.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).toString());
        agreement.setAcceptedBy(channel.wire());
        agreement.setAcceptedActor(request.getAttribute(ConfigUiAccess.ACCOUNT) instanceof ConfigUiAccount account
                ? account.displayName() : "本地管理员");

        // 🔴 <b>写不进去也照常放行</b>：人已经看过并点了同意，这件事已经发生了；
        // 写盘失败的后果只是下次启动还要再点一次，而反过来让一次写盘失败把人挡在控制台外面，
        // 是把一件小事办成了故障。撤回那一侧的取舍正好相反，见 {@link #revokeAgreement}
        if (persistAgreement(ConfigUiAgreement.VERSION, agreement.getAcceptedAt(), agreement.getAcceptedBy(), agreement.getAcceptedActor())) {
            log.info("配置界面: 已同意第 {} 版使用协议, 时间 {}, 通道 {}, 来源 {}, 确认人 {}",
                    ConfigUiAgreement.VERSION, agreement.getAcceptedAt(), agreement.getAcceptedBy(),
                    request.getRemoteAddr(), ConfigUiAccess.actor());
        } else {
            log.warn("配置界面的使用协议同意记录未能保存, 下次启动会再次要求确认");
        }

        return ResponseEntity.ok(state(request));
    }

    /**
     * 撤回对使用协议的同意
     * <p>
     * 撤回之后这台机器回到<b>未签态</b>：{@link ConfigUiAgreement#required} 转真，
     * 安全过滤器那道闸随之关上，所有人（包括别处仍开着的会话）都要重新同意才进得了控制台。
     * 不必在这里逐条去关什么——闸只此一处，撤回只负责把记录抹掉。
     * <p>
     * <b>三道门</b>：
     * <ul>
     *   <li><b>要有身份</b>——与「同意」同理，撤回撤的是一次签字，门外的人撤不了别人的字</li>
     *   <li><b>得先同意过</b>——撤一个不存在的同意，写下的是一行没有对应事实的记录</li>
     *   <li><b>先落盘再认</b>——与 accept 相反：那一侧写盘失败照常放行（人确实看过了），
     *       而这一侧写盘失败若照样放行，盘上还写着同意，重启之后它<b>就又作数了</b>，
     *       而屏幕上撤回那一刻显示的是「已撤回」</li>
     * </ul>
     * 点撤回的那一把会话当场注销：人刚说了「我不同意了」，不该还捏着一把开着的钥匙。
     * 别处的会话不动——那是「注销全部设备」那颗按钮的事，协议这道闸管的是控制台，不是回收钥匙。
     * @return 撤回之后的结果
     */
    @PostMapping("/agreement/revoke")
    public ResponseEntity<JSONObject> revokeAgreement(HttpServletRequest request) {
        JSONObject result = new JSONObject();

        ConfigUiSession.Channel channel = ConfigUiSession.Channel.fromWire(
                String.valueOf(request.getAttribute(ConfigUiSecurityFilter.CHANNEL_ATTRIBUTE)));
        if (channel == null) {
            result.put("success", false);
            result.put("message", "请先登录，再撤回对使用协议的同意");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(result);
        }

        if (ConfigUiAgreement.required(agreement)) {
            result.put("success", false);
            result.put("message", "本机尚未同意过使用协议");
            return ResponseEntity.badRequest().body(result);
        }

        // 落盘用的是「未签」那一组值，而不是内存里当前那一组：先改内存再写、写失败再改回来的话，
        // 中间那一小段时间里别的请求读到的是一个并没有发生的撤回
        if (!persistAgreement(0, "", "", "")) {
            result.put("success", false);
            result.put("message", "保存失败，同意记录未作修改");
            return ResponseEntity.internalServerError().body(result);
        }

        agreement.setAcceptedVersion(0);
        agreement.setAcceptedAt("");
        agreement.setAcceptedBy("");
        agreement.setAcceptedActor("");
        authService.logout(sessionId(request));

        log.warn("配置界面: 已撤回对使用协议的同意, 控制台自此要求重新确认, 通道 {}, 来源 {}",
                channel.wire(), request.getRemoteAddr());

        result.put("success", true);
        result.put("message", "已撤回。本机已恢复为未同意使用协议的状态，须重新同意后才能进入控制台");
        return ResponseEntity.ok(result);
    }

    /**
     * 把同意记录写回配置文件
     * <p>
     * 同意与撤回<b>共用这一条写路</b>：各写一份的话，「撤回要不要连时间一起抹掉」这件事
     * 迟早会有两个答案，而多留下的那一行是一份指向已被撤回的同意的凭据。
     * <p>
     * 收的是显式的值而不是读内存里那一份：撤回要先落盘再改内存（写不进去就当没撤过），
     * 读内存的写法逼着调用方先改后写，而那正是这一侧不能接受的顺序。
     * <p>
     * 通道写进配置，来源 IP 只写进日志：配置文件里那三行是给使用者看的凭据，
     * 多一个他看不懂也用不上的地址只会碍事；而排查「这是谁点的」时要的恰恰是日志里那一行。
     * @param version 要写下的版本号，撤回时为 0
     * @param acceptedAt 要写下的时间，撤回时为空串
     * @param acceptedBy 要写下的通道，撤回时为空串
     * @param acceptedActor 要写下的确认人，撤回时为空串
     * @return 真的写进文件时为 true
     */
    private boolean persistAgreement(int version, String acceptedAt, String acceptedBy, String acceptedActor) {
        if (fileService == null) {
            return false;
        }

        Map<String, String> changes = new LinkedHashMap<>();
        changes.put(AGREEMENT_VERSION_PROPERTY, String.valueOf(version));
        changes.put(AGREEMENT_TIME_PROPERTY, acceptedAt);
        changes.put(AGREEMENT_BY_PROPERTY, acceptedBy);
        changes.put(AGREEMENT_ACTOR_PROPERTY, acceptedActor);
        changes.put(ConfigUiAgreement.ACTOR_RECORD, version == 0 ? "" : ConfigUiAgreement.actorRecord(
                String.valueOf(version), acceptedAt, acceptedBy));

        try {
            fileService.write(changes);
            return true;
        } catch (Exception e) {
            log.warn("配置界面的使用协议记录未能写入配置文件: {}", e.getMessage());
            return false;
        }
    }

    /**
     * 取绑定验证器所需的二维码与密钥
     * <p>
     * <b>每次打开都换新一把，挂在本会话上</b>：别人偷到 Cookie 先打开读走的那把，
     * 主人之后打开拿到的是新的一把。本会话至多留最近三把，先扫的那张码照旧绑得上。
     * @return 密钥、otpauth 链接与二维码图片
     */
    @GetMapping("/totp/setup")
    public JSONObject totpSetup(HttpServletRequest request) {
        JSONObject result = new JSONObject();

        // 看的是「绑得了吗」而不是「要不要提示他去绑」：设置页里把二次验证从关拨到开，
        // 走的正是先绑后开这条路，此刻那一位还在「关」上
        if (!authService.canEnrollTotp()) {
            result.put("success", false);
            result.put("message", "无需绑定验证器");
            return result;
        }

        ConfigUiSession session = authService.validate(sessionId(request)).orElse(null);
        if (session == null) {
            result.put("success", false);
            result.put("message", "请先登录");
            return result;
        }

        String secret = authService.issuePendingSecret(session);
        String uri = TotpGenerator.provisioningUri(secret, TOTP_ACCOUNT, TOTP_ISSUER);

        result.put("success", true);
        // 密钥一并给出：有些验证器不方便扫码，得手动输入
        result.put("secret", secret);
        result.put("uri", uri);
        QrCodeUtil.generateQrCodeAndGetBase64(uri, QR_CODE_IMAGE_SIZE).ifPresent(qr -> result.put("qrCode", qr));

        return result;
    }

    /**
     * 确认绑定
     * <p>
     * 必须先输一次验证码才算绑定成功。少了这一步，用户以为扫上了、实际没扫上，
     * 下次登录就被自己的二次验证挡在门外。
     * <p>
     * 失败的回码与关掉那一路（{@link #totpDisable}）同一个口径：无需绑定、被锁、码不对回 400，
     * 存盘失败回 500。码不对、被锁回 400 而不是 401 的理由写在 {@link #totpDisable} 上——
     * 界面上凡 401 一律整页重载，提示句来不及显示。两路回码不一致的话，
     * 照回码写的限流、告警与前端分支只会照到一半。
     * <p>
     * 绑成之后换掉当前这一把会话、注销别处的会话，见 {@link ConfigUiAuthService#rotateSession}。
     * @param body 请求体，code 字段为验证器给出的六位数字
     * @return 绑定结果
     */
    @PostMapping("/totp/enroll")
    public ResponseEntity<JSONObject> totpEnroll(@RequestBody JSONObject body, HttpServletRequest request) {
        JSONObject result = new JSONObject();

        if (!authService.canEnrollTotp()) {
            result.put("success", false);
            result.put("message", "无需绑定验证器");
            return ResponseEntity.badRequest().body(result);
        }

        // 先核密码、再走来源限速与验证码：绑定等于替主人开一道他自己都未必认得的防线，
        // 一枚被偷走的会话 Cookie 不该办得成这件事
        Optional<ResponseEntity<JSONObject>> denied =
                CurrentPasswordGate.require(authService, body, request, "再绑定验证器");
        if (denied.isPresent()) {
            return denied.get();
        }

        ConfigUiAuthService.CredentialCheck gate = authService.beginSensitiveTotp(request.getRemoteAddr());
        if (!gate.ok()) {
            return ResponseEntity.badRequest().body(refuseSensitiveTotp(gate, request));
        }

        ConfigUiSession session = authService.validate(sessionId(request)).orElse(null);
        ConfigUiAuthService.PendingEnroll match = session == null ? null
                : authService.verifyPending(session, body.getString("code")).orElse(null);
        if (match == null) {
            authService.failSensitiveTotp(request.getRemoteAddr());
            result.put("success", false);
            result.put("message", "验证码不正确，请确认手机时间是否准确后重试");
            result.put("lockedSeconds", remainingLockSeconds(request));
            return ResponseEntity.badRequest().body(result);
        }

        // 保存进度与配置，再启用密钥。
        try {
            authService.activateTotp(session, match.secret(), match.step(), () -> {
                try {
                    fileService.write(new LinkedHashMap<>(Map.of(
                            ConfigUiAuthService.TOTP_SECRET_PROPERTY, match.secret(),
                            ConfigUiAuthService.TOTP_PROPERTY, "true")));
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            log.error("写入二次验证密钥失败", e.getCause());
            authService.succeedSensitiveTotp(request.getRemoteAddr());
            result.put("success", false);
            result.put("message", "保存失败: " + fileService.describeSaveFailure(e.getCause()));
            return ResponseEntity.internalServerError().body(result);
        } catch (IllegalStateException e) {
            authService.succeedSensitiveTotp(request.getRemoteAddr());
            result.put("success", false);
            result.put("message", "保存失败，请检查二次验证记录文件及其所在目录后重试");
            return ResponseEntity.internalServerError().body(result);
        }
        authService.succeedSensitiveTotp(request.getRemoteAddr());
        result.put("success", true);
        result.put("message", "已绑定，下次登录时需输入动态验证码");

        return withRenewedSession(result, authService.rotateSession(sessionId(request)), request);
    }

    /**
     * 关掉二次验证
     * <p>
     * <b>必须先核一次现在的密码、再输一次现在的验证码。</b>关掉的是一整道防线，而这个动作只需要一次点击——
     * 一枚被偷走的会话 Cookie 若能直接把它卸掉，那道防线保护的其实只是「口令没泄漏」这一种情形。
     * 要求现码等于要求「此刻验证器就在你手上」；先核密码拦的是「偷到会话、不用密码就关」。
     * 密码核对在验证码之前：密码错的那一趟不能把码烧掉，否则主人再试会被说成验证码不正确。
     * <p>
     * 码不对、试太多次被锁时回 400 而不是 401：界面上凡 401 一律整页重载，提示句来不及显示，
     * 人只看到页面闪了一下、开关弹回开着，不知道是码输错了，更不知道再错下去会被锁。
     * 401 只留给认不出这次登录的时候。
     * <p>
     * 密钥一并清掉，见 {@code ConfigUiAuthService#disableTotp}。关成之后换掉当前这一把会话、注销别处的会话，
     * 见 {@link ConfigUiAuthService#rotateSession}。
     * @param body 请求体，current 字段为现在的密码，code 字段为验证器给出的六位数字
     * @return 关闭结果
     */
    @PostMapping("/totp/disable")
    public ResponseEntity<JSONObject> totpDisable(@RequestBody JSONObject body, HttpServletRequest request) {
        JSONObject result = new JSONObject();

        if (!authService.totpRequired()) {
            result.put("success", false);
            result.put("message", "二次验证未启用，无需关闭");
            return ResponseEntity.badRequest().body(result);
        }

        // 先核密码、再走来源限速与验证码，和绑定那路同一套次序：
        // 一枚被偷走的会话 Cookie 不该卸得掉一整道防线
        Optional<ResponseEntity<JSONObject>> denied =
                CurrentPasswordGate.require(authService, body, request, "再关二次验证");
        if (denied.isPresent()) {
            return denied.get();
        }

        ConfigUiAuthService.CredentialCheck gate = authService.beginSensitiveTotp(request.getRemoteAddr());
        if (!gate.ok()) {
            return ResponseEntity.badRequest().body(refuseSensitiveTotp(gate, request));
        }

        if (!authService.verifyCurrentCode(body.getString("code"))) {
            authService.failSensitiveTotp(request.getRemoteAddr());
            result.put("success", false);
            result.put("message", "验证码不正确，请确认手机时间是否准确后重试");
            result.put("lockedSeconds", remainingLockSeconds(request));
            return ResponseEntity.badRequest().body(result);
        }

        // 先落盘再关：写文件失败时二次验证维持原样，界面照实说没关成——
        // 反过来（先关再写）会出现「关掉了，重启后又要输码」，而那时验证器里那把密钥已经没了
        try {
            fileService.write(new LinkedHashMap<>(Map.of(
                    ConfigUiAuthService.TOTP_PROPERTY, "false",
                    ConfigUiAuthService.TOTP_SECRET_PROPERTY, "")));
        } catch (IOException e) {
            log.error("关闭二次验证时写入配置失败", e);
            authService.succeedSensitiveTotp(request.getRemoteAddr());
            result.put("success", false);
            result.put("message", "保存失败: " + fileService.describeSaveFailure(e));
            return ResponseEntity.internalServerError().body(result);
        }

        authService.disableTotp(authService.validate(sessionId(request)).orElse(null));
        authService.succeedSensitiveTotp(request.getRemoteAddr());
        result.put("success", true);
        result.put("message", "已关闭二次验证。下次登录只需密码，验证器中的对应条目可以删除");

        return withRenewedSession(result, authService.rotateSession(sessionId(request)), request);
    }

    /**
     * 上第一把锁
     * <p>
     * 这台机器还没设过口令时唯一的一条路。<b>没有它，「初始设置第一步：上锁」走不通</b>——
     * 改口令那条路要旧口令，重设那条路要启动令牌会话，而刚装好的实例两样都没有。
     * <p>
     * <b>凭什么放这个人进来：</b>此刻这台面板还是令牌形态，来人是拿着启动日志里那个令牌
     * （或它换下的 Cookie）过了安全过滤器才走到这里的，而能读到启动日志的人对这台机器
     * 本来就有完全控制权。已经上过锁之后这条路整个关掉——留着它等于给面板开第二扇门，
     * 而那扇门不要旧口令。
     * @param body 请求体，next 为要设的口令
     * @return 结果
     */
    @PostMapping("/password/set")
    public ResponseEntity<JSONObject> setPassword(@RequestBody JSONObject body, HttpServletRequest request) {
        JSONObject result = new JSONObject();

        if (authService.isEnabled()) {
            result.put("success", false);
            result.put("message", "本机已设置控制台密码；如需修改密码，请填写当前密码");
            return ResponseEntity.badRequest().body(result);
        }

        ResponseEntity<JSONObject> outcome = replacePassword(body.getString("next"), request);
        JSONObject replaced = outcome.getBody();
        if (replaced == null || !Boolean.TRUE.equals(replaced.getBoolean("success"))) {
            return outcome;
        }

        log.warn("配置界面: 已设下第一把口令, 访问令牌自此不再是凭据, 来源: {}", request.getRemoteAddr());
        replaced.put("message", "已上锁。这台机器从现在起要密码才进得来，地址栏里的令牌不再管用");

        // 令牌形态没有会话 Cookie。上锁之后过滤器切到口令形态，不在这一趟下发会话，
        // 下一步接口一律 401，整页刷新落到登录页，初始设置就断在第一步。
        ConfigUiSession session = authService.issueForPassword(request.getRemoteAddr());
        replaced.put("revoked", authService.logoutOthers(session.getId()));
        replaced.put("csrfToken", session.getCsrfToken());
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, sessionCookie(session.getId(), request).toString())
                .body(replaced);
    }

    /**
     * 改口令
     * <p>
     * 要旧口令：一枚被偷走的会话 Cookie 若能直接换掉口令，真正的主人就被锁在了门外，
     * 而他手上那把口令看起来只是「突然不对了」。
     * <p>
     * <b>新口令的长度在核旧口令之前判。</b>太短的这一趟连旧口令都不去比：
     * 比了就要记一次错（而这一趟错的其实是新口令），旧口令碰巧对时还会把这把会话的
     * 错次计数清零，等于白送一次「输对」。
     * <p>
     * 旧口令连错到次数，这把会话当场注销，见 {@link ConfigUiAuthService#checkCurrentPassword}。
     * 没到次数时回 400 而不是 401：界面上凡 401 一律整页重载，提示句来不及显示，
     * 人只看到页面闪了一下，不知道是旧口令输错了，更不知道再错几次会被退出。注销了才回 401，
     * 整页重载正好落到登录页。
     * <p>
     * 没填现在的密码回 400 请他先填，不算一次输错，见 {@link ConfigUiAuthService.CurrentPasswordVerdict#MISSING}。
     * @param body 请求体，current 为现在的口令，next 为新口令
     * @return 结果
     */
    @PostMapping("/password/change")
    public ResponseEntity<JSONObject> changePassword(@RequestBody JSONObject body, HttpServletRequest request) {
        JSONObject result = new JSONObject();

        if (!authService.isEnabled()) {
            result.put("success", false);
            result.put("message", "本机尚未设置控制台密码，请在设置引导中设置密码");
            return ResponseEntity.badRequest().body(result);
        }

        Optional<ResponseEntity<JSONObject>> tooShort = rejectTooShort(body == null ? null : body.getString("next"));
        if (tooShort.isPresent()) {
            return tooShort.get();
        }

        Optional<ResponseEntity<JSONObject>> denied =
                CurrentPasswordGate.require(authService, body, request, "再改密码");
        if (denied.isPresent()) {
            return denied.get();
        }
        return replacePassword(body.getString("next"), request);
    }

    /**
     * 用启动令牌进来之后重设口令
     * <p>
     * <b>只有令牌会话用得了。</b>忘记口令的人拿不出旧口令，而他能读到启动日志——
     * 那本身就证明他对这台机器有完全控制权。反过来，让任何一把会话都能免旧口令重设，
     * 等于把「偷一枚 Cookie」升级成「拿走这台面板」。
     * @param body 请求体，next 为新口令
     * @return 结果
     */
    @PostMapping("/password/reset")
    public ResponseEntity<JSONObject> resetPassword(@RequestBody JSONObject body, HttpServletRequest request) {
        JSONObject result = new JSONObject();

        if (!authService.isEnabled()) {
            result.put("success", false);
            result.put("message", "本机尚未设置控制台密码，请在设置引导中设置密码");
            return ResponseEntity.badRequest().body(result);
        }

        boolean operator = authService.validate(sessionId(request))
                .map(session -> session.getChannel() == ConfigUiSession.Channel.OPERATOR_TOKEN)
                .orElse(false);
        if (!operator) {
            result.put("success", false);
            result.put("message", "此操作仅适用于通过启动令牌登录的会话；修改密码请填写当前密码");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(result);
        }

        return replacePassword(body.getString("next"), request);
    }

    /**
     * 新口令不够长时的回包，够长时为空
     * <p>
     * 最短长度与那句提示只此一份：改口令那条路要在核旧口令<b>之前</b>就问它，
     * 上第一把锁与令牌重设那两条路在 {@link #replacePassword} 开头再问一遍。
     * 抄两份的话，最短长度迟早会有两个数。
     * @param next 新口令明文
     * @return 太短时是回包；够长时为空
     */
    private Optional<ResponseEntity<JSONObject>> rejectTooShort(String next) {
        String plain = next == null ? "" : next.strip();
        if (plain.length() >= MIN_PASSWORD_LENGTH) {
            return Optional.empty();
        }

        JSONObject result = new JSONObject();
        result.put("success", false);
        result.put("message", "新密码至少 " + MIN_PASSWORD_LENGTH + " 个字符");
        return Optional.of(ResponseEntity.badRequest().body(result));
    }

    /**
     * 换上新口令：校验、落盘、当场生效、换掉当前这一把会话并收回别处的会话
     * <p>
     * 三条路（上第一把锁、改口令、令牌重设）走到这里就没有区别了，因此只此一份——
     * 各写一份的话，「改口令要不要注销别处的会话」这件事迟早会有两个答案。
     * @param next 新口令明文
     * @param request 请求，用于认出当前这一把会话
     * @return 结果；换到新会话时带着新 Cookie 与新 CSRF 令牌
     */
    private ResponseEntity<JSONObject> replacePassword(String next, HttpServletRequest request) {
        Optional<ResponseEntity<JSONObject>> tooShort = rejectTooShort(next);
        if (tooShort.isPresent()) {
            return tooShort.get();
        }

        JSONObject result = new JSONObject();
        String plain = next.strip();

        char[] chars = plain.toCharArray();
        String hashed;
        try {
            hashed = PasswordHash.hash(chars);
        } finally {
            // 明文用完即抹，不留在堆里等垃圾回收
            Arrays.fill(chars, '\0');
        }

        // 🔴 先落盘再认：反过来的话，写文件失败会让这台机器认一个<b>只存在于内存里</b>的口令，
        // 而使用者记下的正是它——下次重启后他会发现自己进不来，且没有任何提示解释为什么
        try {
            fileService.write(Map.of(PASSWORD_PROPERTY, hashed));
        } catch (Exception e) {
            log.error("写入新的登录口令失败", e);
            result.put("success", false);
            result.put("message", "保存失败，密码未修改: " + fileService.describeSaveFailure(e));
            return ResponseEntity.internalServerError().body(result);
        }

        authService.applyPasswordHash(hashed);
        // 内存里那一份跟着走：下次启动打不打印令牌地址读的是它，
        // 两处对不上的表现是「上了锁的实例照旧在启动日志里印一个等同于口令的地址」
        properties.setPassword(hashed);
        closeOperatorTokenChannel();
        ConfigUiAuthService.SessionRotation rotation = authService.rotateSession(sessionId(request));
        int revoked = rotation.revoked();

        result.put("success", true);
        result.put("revoked", revoked);
        result.put("message", revoked > 0
                ? "密码已修改。其他设备上的 " + revoked + " 个登录已一并注销"
                : "密码已修改。下次登录请使用新密码");

        return withRenewedSession(result, rotation, request);
    }

    /**
     * 上锁之后关掉「忘记口令」的启动令牌通道
     * <p>
     * 那条通道<b>绕过口令与二次验证</b>，且令牌走地址栏、会进反向代理的访问日志。它存在的理由
     * 只有一个——忘记口令时还进得来；而人刚刚才设下一把口令，这个理由此刻正好不成立。
     * <p>
     * 不是「设了口令就永远不许开」：使用者随时可以把这一项改回 true 重启。关掉的是
     * <b>「上了锁却还留着一扇不问口令的门，而这件事没有任何现象」</b>那一形。
     * <p>
     * 写不进文件也照样关掉内存里那一位并写日志：门此刻确实关上了，只是重启后会回来——
     * 反过来（写成功了内存没关）才是真正说不清的那一种。
     */
    private void closeOperatorTokenChannel() {
        if (!properties.isOperatorToken()) {
            return;
        }

        properties.setOperatorToken(false);
        try {
            fileService.write(Map.of(ConfigUiAuthService.OPERATOR_TOKEN_PROPERTY, "false"));
            log.warn("配置界面: 已上锁, 「忘记口令」的启动令牌通道随之关闭");
        } catch (Exception e) {
            log.warn("配置界面: 「忘记口令」的启动令牌通道已在本次运行中关闭, 但没能写回配置文件, 重启后会重新打开: {}",
                    e.getMessage());
        }
    }

    /**
     * 暂不绑定
     * <p>
     * 只对本次登录有效。写进配置就成了永久关闭，而那是个该显式做出的决定。
     */
    @PostMapping("/totp/skip")
    public JSONObject totpSkip(HttpServletRequest request) {
        authService.validate(sessionId(request)).ifPresent(session -> session.setTotpSetupDismissed(true));

        JSONObject result = new JSONObject();
        result.put("success", true);

        return result;
    }

    /**
     * 登录
     * @param body 请求体，含 password 与可选的 code
     * @return 登录结果，成功时下发会话 Cookie 与 CSRF 令牌
     */
    @PostMapping("/login")
    public ResponseEntity<JSONObject> login(@RequestBody JSONObject body, HttpServletRequest request) {
        JSONObject result = new JSONObject();

        if (!authService.isEnabled()) {
            result.put("success", false);
            result.put("message", "未启用密码登录");
            return ResponseEntity.badRequest().body(result);
        }

        // 协议那道闸不在这里，而在这一步之后：先认出人，再问他同不同意。
        // 挡在登录之前的话，点同意的就未必是使用者本人了，而那行记录也就说明不了任何事。
        // 此刻发出去的会话除了看协议什么也打不开，安全过滤器那一层会把控制台一直关着
        char[] password = Optional.ofNullable(body.getString("password")).orElse("").toCharArray();
        try {
            ConfigUiAuthService.LoginResult outcome = authService.login(password, body.getString("code"), request.getRemoteAddr());

            if (!outcome.success()) {
                result.put("success", false);
                result.put("message", outcome.message());
                // 这一次是不是把自己锁进去了，由服务端说了算：界面自己数错误次数是数不准的，
                // 锁定按来源计，同一个来源上别的浏览器试错的那几次，这一边根本看不见。
                // 现算而不是拿 outcome.retryAfter()——刚好第 N 次失败时那一位还是零，
                // 而此刻锁定已经生效了
                result.put("lockedSeconds", remainingLockSeconds(request));
                // 这一趟是不是口令或验证码被拒。界面只在被拒时把输入框标成输错：
                // 已被锁、服务器正忙时没核口令，标了会让人以为自己输错了
                result.put("credentialsRejected", outcome.credentialsRejected());
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(result);
            }

            result.put("success", true);
            result.put("csrfToken", outcome.session().getCsrfToken());
            request.setAttribute(ConfigUiAccess.ACCOUNT, authService.account(outcome.session()));

            return ResponseEntity.ok()
                    .header(HttpHeaders.SET_COOKIE, sessionCookie(outcome.session().getId(), request).toString())
                    .body(result);
        } finally {
            // 明文口令用完即抹，不留在堆里等垃圾回收
            Arrays.fill(password, '\0');
        }
    }

    /**
     * 注销
     * @param all 是否注销全部设备上的会话
     */
    @PostMapping("/logout")
    public ResponseEntity<JSONObject> logout(@RequestParam(defaultValue = "false") boolean all, HttpServletRequest request) {
        JSONObject result = new JSONObject();
        result.put("success", true);

        if (all) {
            result.put("count", authService.logoutAll(sessionId(request)));
        } else {
            authService.logout(sessionId(request));
        }

        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, expiredCookie(request).toString())
                .body(result);
    }

    /**
     * 回包带上换出来的那一把会话：Cookie 走 Set-Cookie，CSRF 令牌放进回包
     * <p>
     * 两样必须同一趟交回：只换 Cookie 不给新令牌，界面之后的写请求一律被挡；
     * 旧标识又已经作废，拖到下一趟再给就只剩 401。
     * 没换成（认不出当前这一把）时两样都不给，界面照旧拿着手上那一份。
     */
    private ResponseEntity<JSONObject> withRenewedSession(JSONObject result, ConfigUiAuthService.SessionRotation rotation,
                                                         HttpServletRequest request) {
        ConfigUiSession session = rotation.session();
        if (session == null) {
            return ResponseEntity.ok(result);
        }

        result.put("csrfToken", session.getCsrfToken());
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, sessionCookie(session.getId(), request).toString())
                .body(result);
    }

    private String sessionId(HttpServletRequest request) {
        ConfigUiSession established = ConfigUiAccess.session(request);
        if (established != null) return established.getId();
        return Optional.ofNullable(request.getCookies())
                .flatMap(cookies -> Arrays.stream(cookies)
                        .filter(c -> ConfigUiSecurityFilter.SESSION_COOKIE.equals(c.getName()))
                        .findFirst())
                .map(jakarta.servlet.http.Cookie::getValue)
                .orElse(null);
    }

    /**
     * 构造会话 Cookie
     * <p>
     * {@code HttpOnly} 挡住页面脚本读取，{@code SameSite=Strict} 让跨站请求根本带不上它。
     * <p>
     * {@code Secure} 跟随当前连接是否为 https：面板部署在反向代理之后时，
     * 需要配置 {@code server.forward-headers-strategy}，否则这里看到的永远是明文连接，
     * Cookie 就不会带上 {@code Secure}。
     * <p>
     * Path 是「部署前缀 + {@code /config}」，前缀只取本程序的配置，见 {@link ConfigUiPrefix}。
     */
    private ResponseCookie sessionCookie(String value, HttpServletRequest request) {
        return ResponseCookie.from(ConfigUiSecurityFilter.SESSION_COOKIE, value)
                .httpOnly(true)
                .secure(request.isSecure())
                .sameSite("Strict")
                .path(ConfigUiPrefix.consolePath(request))
                .maxAge(Duration.ofHours(Math.max(1, properties.getSessionHours())))
                .build();
    }

    private ResponseCookie expiredCookie(HttpServletRequest request) {
        return ResponseCookie.from(ConfigUiSecurityFilter.SESSION_COOKIE, "")
                .httpOnly(true)
                .secure(request.isSecure())
                .sameSite("Strict")
                .path(ConfigUiPrefix.consolePath(request))
                .maxAge(0)
                .build();
    }
}
