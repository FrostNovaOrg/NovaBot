package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.frostnova.nova.core.plugin.account.AccountLoginProvider;
import org.frostnova.nova.core.plugin.console.ConsolePaths;
import org.frostnova.nova.core.util.QrCodeUtil;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Optional;

/** 查询各平台的账号登录状态，发起扫码或退出登录。 */
@Slf4j
@RestController
@RequestMapping(ConsolePaths.BASE_PATH)
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiAccountLoginController {
    /**
     * 界面上展示的二维码边长，单位：像素
     * <p>
     * 终端里打印时用的是 62，那是为了让每个码元恰好占一个字符位；网页上若沿用该值，
     * 每个码元只有一个像素，放大后模糊到扫不出来。此处按实际显示尺寸取值。
     */
    private static final int QR_CODE_IMAGE_SIZE = 320;

    private final ObjectProvider<AccountLoginProvider> loginProviders;

    public ConfigUiAccountLoginController(ObjectProvider<AccountLoginProvider> loginProviders) {
        this.loginProviders = loginProviders;
    }

    /**
     * 账号登录状态
     * <p>
     * 二维码在服务端渲染成图片返回：界面页面刻意不引入任何外部依赖，客户端无法自行绘制二维码。
     * @return 各平台的登录状态与待扫描的二维码
     */
    @GetMapping("/api/login")
    public JSONObject login() {
        JSONObject result = new JSONObject();
        result.put("success", true);

        JSONArray accounts = new JSONArray();
        loginProviders.orderedStream().forEach(provider -> {
            JSONObject item = new JSONObject();
            item.put("platform", provider.platform());
            // 同一个平台上可以有几个账号，界面按 id 把账号与连接卡配上对、按 id 退出登录
            item.put("id", accountIdOf(provider));
            item.put("optional", provider.optional());
            item.put("onDemand", provider.loginOnDemand());
            item.put("notice", provider.loginNotice().orElse(null));
            item.put("displayName", provider.displayName());
            item.put("loggedIn", provider.isLoggedIn());
            item.put("accountId", provider.accountId().orElse(null));
            item.put("accountName", provider.accountName().orElse(null));
            item.put("disabledReason", provider.disabledReason().orElse(null));
            // 凭据还能用多久，以及到期之后会不会自己续上。答不上的平台给 null，
            // 界面那一侧就不写「还剩几天」——两个字段都写死成一个字段的话，
            // 「没有到期时刻」与「到期时刻是 0」在浏览器里长得一样
            item.put("expiresAt", provider.credentialExpiresAt().map(Instant::toEpochMilli).orElse(null));
            item.put("credentialNote", provider.credentialNote().orElse(null));

            provider.pendingQrCodeContent()
                    .flatMap(content -> QrCodeUtil.generateQrCodeAndGetBase64(content, QR_CODE_IMAGE_SIZE))
                    .ifPresent(base64 -> item.put("qrCode", base64));

            accounts.add(item);
        });

        result.put("accounts", accounts);
        return result;
    }

    /**
     * 退出登录
     * <p>
     * 按账号标识找人。请求里只有 platform 时（早先的页面脚本就是这么发的），把它当作标识：
     * 平台主账号的标识缺省就是平台名，这样找到的仍是原来那一个，而不是同一平台上恰好排在前面的另一个账号。
     * @param body 请求体，id 字段为账号标识；没有 id 时读 platform
     * @return 退出结果
     */
    @PostMapping("/api/login/logout")
    public JSONObject logout(@RequestBody JSONObject body) {
        JSONObject result = new JSONObject();
        String id = accountIdOf(body);

        Optional<AccountLoginProvider> provider = loginProvider(id);

        if (provider.isEmpty()) {
            result.put("success", false);
            result.put("message", "未找到平台 " + id);
            return result;
        }

        try {
            AccountLoginProvider account = provider.get();
            // 按需扫码的账号被配置停用时，退出什么都不做：如实说没清，不说「已清除」
            Optional<String> disabled = account.loginOnDemand() ? account.disabledReason() : Optional.empty();
            account.logout();
            result.put("success", true);
            result.put("message", disabled.isPresent()
                    ? "这个账号已停用，没有清除任何东西：" + disabled.get()
                    : account.loginOnDemand()
                    ? "已退出登录，本机保存的凭据已清除"
                    : "已退出登录，请扫描新的二维码重新登录");
            log.info("{} 退出了平台 {} 的登录", ConfigUiAccess.actor(), id);
        } catch (Exception e) {
            log.error("退出 {} 的登录失败", id, e);
            result.put("success", false);
            result.put("message", "退出登录失败: " + e.getMessage());
        }

        return result;
    }

    /**
     * 开始一轮扫码登录
     * <p>
     * 只给按需扫码的账号用（见 {@link AccountLoginProvider#loginOnDemand()}）：它们平时不备二维码，
     * 有人点了才去取。立即返回，二维码随后出现在 {@code /api/login} 里。
     * @param body 请求体，id 字段为账号标识
     * @return 结果
     */
    @PostMapping("/api/login/start")
    public JSONObject startLogin(@RequestBody JSONObject body) {
        JSONObject result = new JSONObject();
        String id = accountIdOf(body);

        Optional<AccountLoginProvider> provider = loginProvider(id);
        if (provider.isEmpty() || !provider.get().loginOnDemand()) {
            result.put("success", false);
            result.put("message", provider.isEmpty() ? "未找到账号 " + id : "这个账号无需在此发起扫码");
            return result;
        }

        try {
            result.put("message", provider.get().startLogin());
            result.put("success", true);
            log.info("{} 发起了账号 {} 的扫码登录", ConfigUiAccess.actor(), id);
        } catch (Exception e) {
            log.error("发起 {} 的扫码登录失败", id, e);
            result.put("success", false);
            result.put("message", "发起扫码登录失败: " + e.getMessage());
        }
        return result;
    }

    private static String accountIdOf(JSONObject body) {
        if (body == null) {
            return "";
        }
        String id = body.getString("id");
        return id == null || id.isBlank() ? String.valueOf(body.getString("platform")) : id;
    }

    private Optional<AccountLoginProvider> loginProvider(String id) {
        return loginProviders.orderedStream()
                .filter(item -> accountIdOf(item).equals(id))
                .findFirst();
    }

    /**
     * 账号标识；实现没给（返回空）时退回平台名，与接口的缺省一致
     */
    private static String accountIdOf(AccountLoginProvider provider) {
        String id = provider.id();
        return id == null || id.isBlank() ? String.valueOf(provider.platform()) : id;
    }
}
