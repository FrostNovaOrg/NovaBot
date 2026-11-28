package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.Access;
import org.frostnova.nova.core.plugin.console.Subject;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.config.ui.auth.ConfigUiStreamerId;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;

import java.lang.reflect.Type;

/**
 * Authorize the converted JSON object that the controller will actually read.
 * <p>
 * 只核类型恰为 {@code JSONObject} 的 {@code @RequestBody} 参数，别的类型直接放过；
 * 启动时据 {@link #checks} 拒绝「主播在请求体里、请求体却不是这种」的登记，见 {@link ConfigUiPermissionCheck}。
 */
@RestControllerAdvice
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiMemberBodyAdvice extends RequestBodyAdviceAdapter {
    public static final String MISSING_STREAMER = "没有这位主播";
    private final DataSourceServiceRegistry platforms;
    private final ConfigUiPermissions permissions;

    /** 推送配置里各主播配着哪些通道；没有它时成员的订阅名单一律不放行 */
    @Autowired(required = false)
    private ConfigUiConfiguredUsers configured;

    /** 只按核心那一张表判，不含任何插件的申报 */
    public ConfigUiMemberBodyAdvice(DataSourceServiceRegistry platforms) {
        this(platforms, ConfigUiPermissions.core());
    }

    /** @param permissions 核心与各插件申报合成后的表 */
    @Autowired
    public ConfigUiMemberBodyAdvice(DataSourceServiceRegistry platforms, ConfigUiPermissions permissions) {
        this.platforms = platforms;
        this.permissions = permissions;
    }

    @Override
    public boolean supports(MethodParameter parameter, Type targetType,
                            Class<? extends HttpMessageConverter<?>> converterType) {
        return reads(parameter);
    }

    private static boolean reads(MethodParameter parameter) {
        return JSONObject.class.equals(parameter.getParameterType());
    }

    /**
     * 这个处理器的请求体本类核得了核不了
     * <p>
     * 要有一个类型恰为 {@code JSONObject} 的 {@code @RequestBody} 参数（与 {@link #supports} 同一条判据）。
     * LOOKUP 与 SUBSCRIPTION 还要求它必填：选填时空请求体不经本类就进了处理器，等于没核；
     * PREVIEW 不带主播本来就放行，选填无妨。
     * @param handler 处理器
     * @param subject 主播取法
     * @return 核得了时为真
     */
    public static boolean checks(HandlerMethod handler, Subject subject) {
        for (MethodParameter parameter : handler.getMethodParameters()) {
            RequestBody body = parameter.getParameterAnnotation(RequestBody.class);
            if (body != null && reads(parameter) && (body.required() || subject == Subject.PREVIEW)) return true;
        }
        return false;
    }

    @Override
    public Object afterBodyRead(Object body, HttpInputMessage input, MethodParameter parameter, Type targetType,
                                Class<? extends HttpMessageConverter<?>> converterType) {
        var request = ConfigUiAccess.request();
        if (request == null || !ConfigUiAccess.member(request)) return body;
        var rule = permissions.rule(request);
        if (rule.access() != Access.STREAMER) return body;
        var account = (ConfigUiAccount) request.getAttribute(ConfigUiAccess.ACCOUNT);
        var json = (JSONObject) body;
        boolean allowed;
        try {
            allowed = switch (rule.subject()) {
                case LOOKUP -> ConfigUiStreamerId.owns(account, json.getString("platform"),
                        ConfigUiStreamerId.positiveDecimal(json.getString("uid") == null ? null : json.getString("uid").trim()), platforms.platforms());
                case SUBSCRIPTION -> ownsSubscription(account, json);
                case PREVIEW -> !json.containsKey("streamerPlatform") && !json.containsKey("streamerUid")
                        || ConfigUiStreamerId.owns(account, json.getString("streamerPlatform"), json.getLong("streamerUid"), platforms.platforms());
                default -> true;
            };
        } catch (RuntimeException malformed) {
            allowed = false;
        }
        if (!allowed) throw new MissingStreamer();
        return body;
    }

    /**
     * 订阅名单：主播得是本人名下的，(推送平台, 群, 号码) 还得是这位主播现在配着的通道
     * <p>
     * 名单不随通道移除而删，只核主播的话，配上任意群号就能清掉不是这位主播通道的群里的名单。
     * 通道与「只能发送到这位主播自己的通道」按同一条判（{@link ConfigUiConfiguredUsers#hasTarget}）；
     * 「@我」订阅只在群里办，名单的键里没有会话类型，按群判。读不到推送配置时不放行。
     * 主播仍只按 uid 认（请求体里没有主播平台），逐个已加载的平台看本人名下有没有、配没配着。
     */
    private boolean ownsSubscription(ConfigUiAccount account, JSONObject json) {
        Long uid = ConfigUiStreamerId.positiveDecimal(json.get("streamerUid"));
        if (!ConfigUiStreamerId.ownsUid(account, uid, platforms.platforms())) return false;
        if (configured == null) return false;
        var users = configured.raw();
        String pushPlatform = json.getString("platform");
        Long num = ConfigUiStreamerId.positiveDecimal(json.get("num"));
        for (String platform : platforms.platforms()) {
            if (ConfigUiStreamerId.owns(account, platform, uid, platforms.platforms())
                    && ConfigUiConfiguredUsers.hasTarget(users, platform, uid, pushPlatform,
                    org.frostnova.nova.core.enums.PushTargetType.GROUP, num)) return true;
        }
        return false;
    }

    public static final class MissingStreamer extends RuntimeException { }

    @ExceptionHandler(MissingStreamer.class)
    public ResponseEntity<String> missingStreamer() {
        return ResponseEntity.status(404).contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(JSONObject.of("success", false, "message", MISSING_STREAMER).toJSONString());
    }
}
