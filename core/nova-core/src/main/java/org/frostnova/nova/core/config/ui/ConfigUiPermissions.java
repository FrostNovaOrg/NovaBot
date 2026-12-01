package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.Access;
import org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider;
import org.frostnova.nova.core.plugin.console.Subject;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.util.ClassUtils;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Permissions for the method and path pattern selected by Spring MVC.
 * <p>
 * 核心只在下面这张表里登记核心自己的控制器；插件的接口由插件经 {@link ConfigUiPermissionProvider} 自己申报，
 * 启动时用 {@link #merge} 合成一张（见 {@link ConfigUiPermissionConfiguration}）。没登记的一律只给管理员。
 * 各档的含义见 {@link ConfigUiPermissionProvider}。
 */
public final class ConfigUiPermissions {
    /**
     * 一个接口的判法
     * @param access         访问档
     * @param subject        主播取法
     * @param ownChannelOnly 成员还要把查询参数指的通道核成这位主播的，见 {@link ConfigUiPermissionProvider.Permission#ownChannelOnly}
     */
    public record Rule(Access access, Subject subject, boolean ownChannelOnly) {
        public Rule(Access access, Subject subject) {
            this(access, subject, false);
        }
    }
    private static final Rule DEFAULT = new Rule(Access.ADMIN, Subject.NONE);
    private static final Map<String, Rule> CORE;
    static {
        var entries = new LinkedHashMap<String, Rule>();
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/assets/{name}");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/assets/{version}/{name}");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/manual/{name}");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/manual/images/{name}");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/api/auth/state");
        add(entries, Access.EVERYONE, Subject.NONE, "POST /config/api/auth/login");
        add(entries, Access.EVERYONE, Subject.NONE, "POST /config/api/auth/logout");
        add(entries, Access.EVERYONE, Subject.NONE, "POST /config/api/auth/passkey/login/options");
        add(entries, Access.EVERYONE, Subject.NONE, "POST /config/api/auth/passkey/login/verify");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/api/oidc/login");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/api/oidc/callback");
        add(entries, Access.EVERYONE, Subject.NONE, "POST /config/api/oidc/backchannel-logout");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/api/auth/agreement");
        add(entries, Access.FILTERED, Subject.NONE, "GET /config/api/pages");
        // 访问令牌：人人给自己签；成员只看得到、只吊销得了自己的，由控制器按账号过滤
        add(entries, Access.FILTERED, Subject.NONE, "GET /config/api/api-tokens");
        add(entries, Access.EVERYONE, Subject.NONE, "POST /config/api/api-tokens");
        add(entries, Access.EVERYONE, Subject.NONE, "POST /config/api/api-tokens/{id}/revoke");
        // 从别的机器访问：哪几组接口对任何地址开放、各该怎么连。管的是整个实例，只给管理员
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/api-tokens/remote-access");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/api-tokens/remote-access");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/api/vocab");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/api/platforms");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/api/session-check");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/api/setup/state");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/datasource/users/{platform}/{uid}");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/datasource/users/{platform}/{uid}/version");
        add(entries, Access.STREAMER, Subject.PATH, "POST /config/api/datasource/users/{platform}/{uid}");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/auth/agreement/accept");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/auth/agreement/revoke");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/auth/totp/setup");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/auth/totp/enroll");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/auth/totp/disable");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/auth/totp/skip");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/auth/password/set");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/auth/password/change");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/auth/password/reset");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/auth/passkey/register/options");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/auth/passkey/register/verify");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/auth/passkeys");
        add(entries, Access.ADMIN, Subject.NONE, "DELETE /config/api/auth/passkeys/{id}");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/accounts");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/accounts/{id}/enable");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/accounts/{id}/disable");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/accounts/{id}/role");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/accounts/{id}/streamers");
        add(entries, Access.ADMIN, Subject.NONE, "DELETE /config/api/accounts/{id}");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/accounts/local/bind");
        add(entries, Access.ADMIN, Subject.NONE, "DELETE /config/api/accounts/local/binding");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/admin-session-check");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/schema");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/values");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/values");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/setup/bot");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/setup/bot");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/setup/test-bot");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/login");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/login/logout");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/login/start");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/test-message");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/datasource");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/datasource");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/datasource/users");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/datasource/users/{platform}/{uid}/delete");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/version/skip");
        add(entries, Access.FILTERED, Subject.NONE, "GET /config/api/datasource/users");
        add(entries, Access.FILTERED, Subject.NONE, "GET /config/api/status");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/alert/channels");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/alert/test");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/setup/test-sent");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/setup/rerun");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/setup/rerun/consumed");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/engineering-log");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/timeline/days");
        add(entries, Access.FILTERED, Subject.NONE, "GET /config/api/timeline");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/state/copy-to-official-group");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/bot/targets");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/bot/targets/refresh");
        add(entries, Access.FILTERED, Subject.NONE, "GET /config/api/bot/targets/lookup");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/exec/notice");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/assistant/status");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/assistant/key");
        add(entries, Access.ADMIN, Subject.NONE, "DELETE /config/api/assistant/key");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/assistant/test");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/assistant/acknowledge");
        CORE = Collections.unmodifiableMap(entries);
    }
    private static final ConfigUiPermissions CORE_ONLY = new ConfigUiPermissions(CORE, Map.of(), Map.of());

    private final Map<String, Rule> entries;
    private final Map<String, String> declaredBy;
    private final Map<String, Class<?>> declaringTypes;

    private ConfigUiPermissions(Map<String, Rule> entries, Map<String, String> declaredBy, Map<String, Class<?>> declaringTypes) {
        this.entries = Collections.unmodifiableMap(entries);
        this.declaredBy = Collections.unmodifiableMap(declaredBy);
        this.declaringTypes = Collections.unmodifiableMap(declaringTypes);
    }

    private static void add(Map<String, Rule> entries, Access access, Subject subject, String endpoint) {
        if (entries.put(endpoint, new Rule(access, subject)) != null) throw new IllegalStateException(endpoint);
    }

    /** 核心自己登记的接口，不含任何插件的申报 */
    public static Map<String, Rule> coreEntries() { return CORE; }

    /** 只有核心那一张的表：没有任何插件申报时就是它 */
    public static ConfigUiPermissions core() { return CORE_ONLY; }

    /**
     * 把核心的表与各插件的申报合成一张
     * <p>
     * 插件不能申报核心表里已有的接口，两处也不能申报同一个接口，申报的路径不能在未登录可用的公开名单上；
     * 遇到就抛 {@link IllegalStateException}，报错写明申报类与那一条，启动随之失败。
     * 申报的是不是申报者自己的接口，要对照实际装上的处理器才答得出，由 {@link ConfigUiPermissionCheck} 在启动时核。
     * @param providers 各插件的申报
     * @return 合成后的表
     */
    public static ConfigUiPermissions merge(Collection<? extends ConfigUiPermissionProvider> providers) {
        var entries = new LinkedHashMap<>(CORE);
        var declaredBy = new LinkedHashMap<String, String>();
        var declaringTypes = new LinkedHashMap<String, Class<?>>();
        for (var provider : providers) {
            Class<?> type = ClassUtils.getUserClass(provider);
            String source = type.getName();
            java.util.List<ConfigUiPermissionProvider.Permission> declared;
            try {
                declared = provider.permissions();
            } catch (IllegalArgumentException malformed) {
                throw new IllegalStateException("控制台接口权限申报有误：" + source + "：" + malformed.getMessage(), malformed);
            }
            if (declared == null) throw new IllegalStateException("控制台接口权限申报有误：" + source + " 的 permissions() 返回了 null");
            for (var permission : declared) {
                if (permission == null) throw new IllegalStateException("控制台接口权限申报有误：" + source + " 的申报里有一条是 null");
                String key = permission.key();
                if (CORE.containsKey(key)) {
                    throw new IllegalStateException("控制台接口权限申报冲突：" + source + " 申报了「" + key
                            + "」，这一条已由核心登记，插件不能改核心接口的权限");
                }
                if (ConfigUiSecurityFilter.PUBLIC_API.contains(permission.path())) {
                    throw new IllegalStateException("控制台接口权限申报冲突：" + source + " 申报了「" + key
                            + "」，这条路径未登录也能访问，只有核心能登记它");
                }
                String earlier = declaredBy.putIfAbsent(key, source);
                if (earlier != null) {
                    throw new IllegalStateException("控制台接口权限申报冲突：「" + key + "」"
                            + (earlier.equals(source) ? "在 " + source + " 里申报了两次" : "被 " + earlier + " 与 " + source + " 重复申报"));
                }
                declaringTypes.put(key, type);
                entries.put(key, new Rule(permission.access(), permission.subject(), permission.ownChannelOnly()));
            }
        }
        return new ConfigUiPermissions(entries, declaredBy, declaringTypes);
    }

    /** 合成后的全部登记：键为「方法 + 空格 + 路径模式」 */
    public Map<String, Rule> entries() { return entries; }

    /** 插件申报的那几条：键 → 申报类的类名 */
    public Map<String, String> declarations() { return declaredBy; }

    /**
     * 申报这一条的类，启动时据它核对申报的是不是申报者自己的接口（见 {@link ConfigUiPermissionCheck}）
     * @param key 方法 + 空格 + 路径模式
     * @return 申报类；核心登记的与没登记的为 {@code null}
     */
    public Class<?> declaringType(String key) { return declaringTypes.get(key); }

    public Rule rule(HttpServletRequest request) {
        String method = request.getMethod().equals("HEAD") ? "GET" : request.getMethod();
        return entries.getOrDefault(method + " " + pattern(request), DEFAULT);
    }

    public static String pattern(HttpServletRequest request) {
        Object matched = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return matched == null ? "" : matched.toString();
    }
}
