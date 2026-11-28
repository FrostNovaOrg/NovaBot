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
 * 核心的接口登记在下面这张表里；插件的接口由插件经 {@link ConfigUiPermissionProvider} 自己申报，
 * 启动时用 {@link #merge} 合成一张（见 {@link ConfigUiPermissionConfiguration}）。没登记的一律只给管理员。
 * 各档的含义见 {@link ConfigUiPermissionProvider}。
 */
public final class ConfigUiPermissions {
    public record Rule(Access access, Subject subject) { }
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
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/api/handlers");
        add(entries, Access.EVERYONE, Subject.NONE, "GET /config/api/templates");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/datasource/users/{platform}/{uid}");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/datasource/users/{platform}/{uid}/version");
        add(entries, Access.STREAMER, Subject.PATH, "POST /config/api/datasource/users/{platform}/{uid}");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/streamers/{platform}/{uid}");
        add(entries, Access.STREAMER, Subject.PATH, "POST /config/api/streamers/{platform}/{uid}/assistant/ask");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/streamers/{platform}/{uid}/assistant/state");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/streamers/{platform}/{uid}/assistant/memos");
        add(entries, Access.STREAMER, Subject.PATH, "POST /config/api/streamers/{platform}/{uid}/assistant/memos");
        add(entries, Access.STREAMER, Subject.PATH, "PUT /config/api/streamers/{platform}/{uid}/assistant/memos/{id}");
        add(entries, Access.STREAMER, Subject.PATH, "DELETE /config/api/streamers/{platform}/{uid}/assistant/memos");
        add(entries, Access.STREAMER, Subject.PATH, "DELETE /config/api/streamers/{platform}/{uid}/assistant/memos/{id}");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/streamers/{platform}/{uid}/insights");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/streamers/{platform}/{uid}/audience");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/streamers/{platform}/{uid}/calendar");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/streamers/{platform}/{uid}/fans");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/streamers/{platform}/{uid}/sessions");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/streamers/{platform}/{uid}/trend");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/streamers/{platform}/{uid}/start-slots");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/streamers/{platform}/{uid}/weekly-report");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/streamers/{platform}/{uid}/live");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/streamers/{platform}/{uid}/sessions/{start}/report");
        add(entries, Access.STREAMER, Subject.QUERY, "GET /config/api/streamer/name");
        add(entries, Access.STREAMER, Subject.LOOKUP, "POST /config/api/streamer/lookup");
        add(entries, Access.STREAMER, Subject.SUBSCRIPTION, "POST /config/api/state/subscription");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/weekly-report/{platform}/{uid}/status");
        add(entries, Access.STREAMER, Subject.PATH, "POST /config/api/weekly-report/{platform}/{uid}/preview");
        add(entries, Access.STREAMER, Subject.PATH, "POST /config/api/weekly-report/{platform}/{uid}/trial");
        add(entries, Access.STREAMER, Subject.PATH, "GET /config/api/live-report/{platform}/{uid}/latest");
        add(entries, Access.STREAMER, Subject.PATH, "POST /config/api/live-report/{platform}/{uid}/send-latest");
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
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/push/toggle");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/templates");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/state/command");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/state/commands");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/state/revenue");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/state/quiet");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/state/copy-to-official-group");
        add(entries, Access.ADMIN, Subject.NONE, "POST /config/api/state/binding");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/analytics");
        add(entries, Access.ADMIN, Subject.NONE, "GET /config/api/analytics/sessions");
        add(entries, Access.FILTERED, Subject.NONE, "GET /config/api/streamers");
        add(entries, Access.FILTERED, Subject.NONE, "GET /config/api/state");
        add(entries, Access.FILTERED, Subject.NONE, "GET /config/api/push-history");
        add(entries, Access.FILTERED, Subject.NONE, "GET /config/api/at-all/quota");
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
    private static final ConfigUiPermissions CORE_ONLY = new ConfigUiPermissions(CORE, Map.of());

    private final Map<String, Rule> entries;
    private final Map<String, String> declaredBy;

    private ConfigUiPermissions(Map<String, Rule> entries, Map<String, String> declaredBy) {
        this.entries = Collections.unmodifiableMap(entries);
        this.declaredBy = Collections.unmodifiableMap(declaredBy);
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
     * @param providers 各插件的申报
     * @return 合成后的表
     */
    public static ConfigUiPermissions merge(Collection<? extends ConfigUiPermissionProvider> providers) {
        var entries = new LinkedHashMap<>(CORE);
        var declaredBy = new LinkedHashMap<String, String>();
        for (var provider : providers) {
            String source = ClassUtils.getUserClass(provider).getName();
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
                entries.put(key, new Rule(permission.access(), permission.subject()));
            }
        }
        return new ConfigUiPermissions(entries, declaredBy);
    }

    /** 合成后的全部登记：键为「方法 + 空格 + 路径模式」 */
    public Map<String, Rule> entries() { return entries; }

    /** 插件申报的那几条：键 → 申报类的类名 */
    public Map<String, String> declarations() { return declaredBy; }

    public Rule rule(HttpServletRequest request) {
        String method = request.getMethod().equals("HEAD") ? "GET" : request.getMethod();
        return entries.getOrDefault(method + " " + pattern(request), DEFAULT);
    }

    public static String pattern(HttpServletRequest request) {
        Object matched = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        return matched == null ? "" : matched.toString();
    }
}
