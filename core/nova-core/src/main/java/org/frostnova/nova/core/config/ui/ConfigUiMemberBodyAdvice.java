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
                case SUBSCRIPTION -> ConfigUiStreamerId.ownsUid(account,
                        ConfigUiStreamerId.positiveDecimal(json.get("streamerUid")), platforms.platforms());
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

    public static final class MissingStreamer extends RuntimeException { }

    @ExceptionHandler(MissingStreamer.class)
    public ResponseEntity<String> missingStreamer() {
        return ResponseEntity.status(404).contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(JSONObject.of("success", false, "message", MISSING_STREAMER).toJSONString());
    }
}
