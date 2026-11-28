package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.ConsolePaths;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.config.ui.auth.passkey.PasskeyRelyingParty;
import org.frostnova.nova.core.config.ui.auth.passkey.PasskeyService;
import org.frostnova.nova.core.config.ui.auth.passkey.PasskeyStore;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;

/**
 * 通行密钥接口
 * <p>
 * 四条路分成两类，<b>身份要求不同</b>，因此没有并进 {@link ConfigUiAuthController}：
 * <ul>
 *   <li>{@code passkey/register/*} 与 {@code passkeys}——<b>要先进得来</b>。
 *       登记一把钥匙等于给这台机器多配一把能开门的钥匙，签这个字的人必须先被认出来。
 *       这一条由安全过滤器保证：它们不在放行名单里</li>
 *   <li>{@code passkey/login/*}——<b>不要求已登录</b>，它本身就是进门的那一步。
 *       这两条写在安全过滤器的放行名单里，与口令登录那一条并列</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping(ConsolePaths.BASE_PATH + "/api/auth")
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiPasskeyController {
    private final PasskeyService passkeyService;

    private final NovaCoreProperties.ConfigUi.Auth properties;

    private final ConfigUiAuthService authService;

    public ConfigUiPasskeyController(PasskeyService passkeyService, NovaCoreProperties properties,
                                     ConfigUiAuthService authService) {
        this.passkeyService = passkeyService;
        this.properties = properties.getConfigUi().getAuth();
        this.authService = authService;
    }

    /**
     * 取登记一把新钥匙所需的参数
     * <p>
     * <b>先核一次现在的密码。</b>登记一把钥匙等于给这台机器多配一把能开门的钥匙，
     * 签这个字的人必须拿出现在的密码。只核这一步、不核提交那一步：参数取到之后
     * 浏览器会去问认证器，输错的人在认证器里留下一把没人认领的钥匙，比多问一次更糟。
     * @param body 请求体，current 为现在的密码
     * @param request 用来认会话与来源地址
     * @return 过闸之后交给浏览器的那份参数；没过闸时是拒
     */
    @PostMapping("/passkey/register/options")
    public ResponseEntity<JSONObject> registerOptions(@RequestBody(required = false) JSONObject body,
                                                      HttpServletRequest request) {
        Optional<ResponseEntity<JSONObject>> denied =
                CurrentPasswordGate.require(authService, body, request, "再登记");
        if (denied.isPresent()) {
            return denied.get();
        }
        return ResponseEntity.ok(passkeyService.registerOptions(PasskeyRelyingParty.of(request)));
    }

    /**
     * 提交认证器建好的钥匙
     * @param body 客户端回传的响应，含 name 与 response
     * @return 登记结果
     */
    @PostMapping("/passkey/register/verify")
    public JSONObject registerVerify(@RequestBody JSONObject body, HttpServletRequest request) {
        return passkeyService.registerVerify(body, PasskeyRelyingParty.of(request));
    }

    /**
     * 取用通行密钥登录所需的参数
     * @return 交给浏览器的那份参数
     */
    @PostMapping("/passkey/login/options")
    public JSONObject loginOptions(HttpServletRequest request) {
        // 来源地址与过滤器认白名单的是同一个，不另起一套
        return passkeyService.loginOptions(PasskeyRelyingParty.of(request), request.getRemoteAddr());
    }

    /**
     * 用通行密钥登录
     * <p>
     * 成功时下发的东西与口令登录<b>一模一样</b>：一枚会话 Cookie 加一个 CSRF 令牌。
     * 两条路走到这一步之后就没有区别了——区别只在于它<b>不经二次验证</b>。
     * @param body 客户端回传的响应
     * @return 登录结果
     */
    @PostMapping("/passkey/login/verify")
    public ResponseEntity<JSONObject> loginVerify(@RequestBody JSONObject body, HttpServletRequest request) {
        PasskeyService.PasskeyLogin outcome =
                passkeyService.loginVerify(body, PasskeyRelyingParty.of(request), request.getRemoteAddr());

        JSONObject result = new JSONObject();
        if (!outcome.success()) {
            result.put("success", false);
            result.put("message", outcome.message());
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(result);
        }

        result.put("success", true);
        result.put("csrfToken", outcome.session().getCsrfToken());
        request.setAttribute(ConfigUiAccess.ACCOUNT, authService.account(outcome.session()));

        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, sessionCookie(outcome.session().getId(), request).toString())
                .body(result);
    }

    /**
     * 已登记的通行密钥
     * <p>
     * 顺带回这个访问地址能不能登记：设置页进页就要知道登记按钮该不该置灰。
     * 判法与登记参数那一条是同一份，进页说用不了，点下去也必然用不了。
     * @return 名字、登记时间与上次使用时间；用不了时另带一句给使用者看的原因
     */
    @GetMapping("/passkeys")
    public JSONObject list(HttpServletRequest request) {
        PasskeyRelyingParty relyingParty = PasskeyRelyingParty.of(request);
        JSONObject result = new JSONObject();
        result.put("success", true);
        result.put("passkeys", passkeyService.list());
        result.put("nameLimit", PasskeyService.MAX_NAME_LENGTH);
        result.put("usable", relyingParty.usable());
        result.put("unusableReason", relyingParty.unusableReason());
        return result;
    }

    /**
     * 删掉一把，并注销用它登录的其他会话
     * <p>
     * 删不存在的那一把回 404 而不是「成功」：使用者点的是列表里看得见的一条，
     * 删完却什么都没变的话，他会以为自己撤销了一台已经丢掉的设备。
     * <p>
     * 连带注销只算<b>别的</b>会话：发起删除的那一把照常用，删的人在场、刚过了登录，
     * 不把自己踢下线。回包文案照实说注销了几个，前端照回包显示。
     * @param id 凭据 ID
     * @param request 用来认发起删除的会话
     * @return 删除结果
     */
    @DeleteMapping("/passkeys/{id}")
    public ResponseEntity<JSONObject> delete(@PathVariable String id, HttpServletRequest request) {
        JSONObject result = new JSONObject();

        PasskeyService.PasskeyDeletion deletion = passkeyService.delete(id, sessionId(request));
        if (deletion.outcome() == PasskeyStore.Removal.ABSENT) {
            result.put("success", false);
            result.put("message", "这把通行密钥已经不在了，可能刚在别处删过");
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(result);
        }

        if (deletion.outcome() == PasskeyStore.Removal.NOT_PERSISTED) {
            // 不报「已删除」：盘上那份还带着这把钥匙，重启后它会恢复可用
            result.put("success", false);
            result.put("message", "这把通行密钥已在本次运行中停用"
                    + (deletion.revokedSessions() > 0
                            ? "，用它登录的其他 " + deletion.revokedSessions() + " 个会话已退出" : "")
                    + "，但没能写进磁盘。磁盘恢复后，下一次自动保存会补上；在那之前重启，这把钥匙会恢复可用。原因见日志");
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(result);
        }

        result.put("success", true);
        result.put("message", deletion.revokedSessions() > 0
                ? "已删除。用这把钥匙登录的其他 " + deletion.revokedSessions()
                        + " 个会话已退出，这台设备之后只能用密码登录"
                : "已删除。这台设备之后只能用密码登录");
        return ResponseEntity.ok(result);
    }

    /**
     * 构造会话 Cookie
     * <p>
     * 与口令登录那一份保持一致：{@code HttpOnly} 挡住页面脚本读取，
     * {@code SameSite=Strict} 让跨站请求根本带不上它，{@code Secure} 跟随当前连接是否为 https。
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

    /**
     * 回包里那枚会话 Cookie 的值，没带时为 null
     */
    private static String sessionId(HttpServletRequest request) {
        if (request.getCookies() == null) {
            return null;
        }
        return Arrays.stream(request.getCookies())
                .filter(c -> ConfigUiSecurityFilter.SESSION_COOKIE.equals(c.getName()))
                .findFirst()
                .map(Cookie::getValue)
                .orElse(null);
    }
}
