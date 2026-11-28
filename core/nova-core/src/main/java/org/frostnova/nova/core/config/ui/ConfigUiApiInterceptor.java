package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.Access;
import org.frostnova.nova.core.plugin.console.ConsolePaths;
import org.frostnova.nova.core.plugin.console.Subject;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.config.ui.auth.ConfigUiStreamerId;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.frostnova.nova.core.service.DatasourceChannelStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/** Authorize the handler Spring actually matched, including decoded request paths. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiApiInterceptor implements HandlerInterceptor, WebMvcConfigurer {
    public static final String MEMBER_DENIED = "成员不能使用这一项";
    static final String SESSION_CHECK_USED = "novabot.config-ui.session-check-used";
    private static final String CONNECTION_INSTRUCTIONS = "如用 NovaBot 会话接入管理后端，请将代理的会话检查地址改为 /config/api/admin-session-check"
            + "（有部署前缀时，例如 /novabot，填写 /novabot/config/api/admin-session-check），"
            + "并保留后端自身的登录与角色检查；改好代理配置并重启 NovaBot 后提示消失。";
    private final java.util.concurrent.atomic.AtomicBoolean sessionCheckUsed = new java.util.concurrent.atomic.AtomicBoolean();
    private final ConfigUiAuthService auth;
    private final NovaCoreProperties properties;
    private final DataSourceServiceRegistry platforms;
    private final ConfigUiPermissions permissions;

    public ConfigUiApiInterceptor(ConfigUiAuthService auth) {
        this(auth, null, new DataSourceServiceRegistry(java.util.List.of()));
    }

    /** 只按核心那一张表判，不含任何插件的申报 */
    public ConfigUiApiInterceptor(ConfigUiAuthService auth, NovaCoreProperties properties, DataSourceServiceRegistry platforms) {
        this(auth, properties, platforms, ConfigUiPermissions.core());
    }

    /** @param permissions 核心与各插件申报合成后的表 */
    @Autowired
    public ConfigUiApiInterceptor(ConfigUiAuthService auth, NovaCoreProperties properties, DataSourceServiceRegistry platforms,
                                  ConfigUiPermissions permissions) {
        this.auth = auth;
        this.properties = properties;
        this.platforms = platforms;
        this.permissions = permissions;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this);
    }

    void recordSessionCheckUse() {
        if (sessionCheckUsed.compareAndSet(false, true)) {
            org.slf4j.LoggerFactory.getLogger(ConfigUiApiInterceptor.class).warn(CONNECTION_INSTRUCTIONS);
        }
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        String path = ConfigUiPermissions.pattern(request);
        if (!path.equals(ConsolePaths.BASE_PATH) && !path.startsWith(ConsolePaths.BASE_PATH + "/")) return true;
        if (path.equals(ConsolePaths.BASE_PATH + "/api/auth/state") && sessionCheckUsed.get()) {
            request.setAttribute(SESSION_CHECK_USED, true);
        }
        request.setAttribute(ConfigUiAccess.PLATFORMS, platforms);
        var rule = permissions.rule(request);
        if (auth.isEnabled() && ConfigUiSecurityFilter.PUBLIC_API.contains(path)
                && rule.access() == Access.EVERYONE) return true;
        if (!(request.getAttribute(ConfigUiAccess.ACCOUNT) instanceof ConfigUiAccount account)) {
            return reject(request, response, 401, "尚未登录");
        }
        if (account.role() != ConfigUiAccount.Role.MEMBER) return true;
        if (rule.access() == Access.ADMIN) {
            return reject(request, response, 403, MEMBER_DENIED);
        }
        if (rule.access() != Access.STREAMER) return true;
        String platform;
        Long uid;
        if (rule.subject() == Subject.PATH) {
            @SuppressWarnings("unchecked")
            var variables = (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
            platform = variables.get("platform");
            // Datasource handlers read strings; the other handlers bind uid as a Long using Spring conversion.
            uid = path.startsWith(ConsolePaths.BASE_PATH + "/api/datasource/")
                    ? ConfigUiStreamerId.positiveDecimal(variables.get("uid")) : mvcLong(variables.get("uid"));
        } else if (rule.subject() == Subject.QUERY) {
            platform = mvcParameter(request, "platform", String.class);
            uid = mvcParameter(request, "uid", Long.class);
        } else return true; // Body subjects are checked after HTTP message conversion.
        if (!ConfigUiStreamerId.owns(account, platform, uid, platforms.platforms())) {
            return reject(request, response, 404, ConfigUiMemberBodyAdvice.MISSING_STREAMER);
        }
        if ((path.equals(ConsolePaths.BASE_PATH + "/api/weekly-report/{platform}/{uid}/trial")
                || path.equals(ConsolePaths.BASE_PATH + "/api/live-report/{platform}/{uid}/send-latest"))
                && !ownTarget(platform, uid, request)) {
            return reject(request, response, 403, "只能发送到这位主播自己的通道");
        }
        return true;
    }

    private static Long mvcLong(String raw) {
        try { return DefaultConversionService.getSharedInstance().convert(raw, Long.class); }
        catch (RuntimeException malformed) { return null; }
    }

    private static <T> T mvcParameter(HttpServletRequest request, String name, Class<T> type) {
        String[] values = request.getParameterValues(name);
        Object raw = values == null ? null : values.length == 1 ? values[0] : values;
        try { return DefaultConversionService.getSharedInstance().convert(raw, type); }
        catch (RuntimeException malformed) { return null; }
    }

    /** Read configured targets, including disabled streamers and targets omitted by the live datasource. */
    private boolean ownTarget(String platform, Long uid, HttpServletRequest request) {
        synchronized (DatasourceChannelStore.LOCK) {
            if (properties == null) return false;
            try {
                String content = Files.readString(Path.of(properties.getDatasource().getJsonPath()));
                if (content.startsWith("\uFEFF")) content = content.substring(1);
                JSONArray users = JSONArray.parseArray(content.isBlank() ? "[]" : content);
                String pushPlatform = mvcParameter(request, "pushPlatform", String.class);
                Long num = mvcParameter(request, "num", Long.class);
                Integer code = mvcParameter(request, "type", Integer.class);
                PushTargetType type = code == null ? null : PushTargetType.fromCode(code);
                if (pushPlatform == null || num == null || type == null || users == null) return false;
                for (Object entry : users) {
                    var user = (JSONObject) entry;
                    if (!Objects.equals(platform, user.getString("platform")) || !Objects.equals(uid, user.getLong("uid"))) continue;
                    JSONArray targets = user.getJSONArray("targets");
                    if (targets == null) continue;
                    for (Object value : targets) {
                        var target = (JSONObject) value;
                        if (Objects.equals(pushPlatform, target.getString("platform"))
                                && Objects.equals(type.getCode(), target.getInteger("type"))
                                && Objects.equals(num, target.getLong("num"))) return true;
                    }
                }
            } catch (java.io.IOException | RuntimeException malformed) {
                return false;
            }
            return false;
        }
    }

    private boolean reject(HttpServletRequest request, HttpServletResponse response, int status, String message) throws Exception {
        request.setAttribute(ConfigUiOperationFilter.REASON, message);
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        JSONObject result = new JSONObject();
        result.put("success", false);
        result.put("message", message);
        response.getWriter().write(result.toJSONString());
        return false;
    }
}
