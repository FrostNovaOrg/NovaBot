package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 固定动作名与路由对应；从不把原始 URL 或查询串当作说明写盘。
 * <p>
 * 这里只登记核心自己的接口；插件的接口由插件经 {@link ConfigUiOperationProvider} 申报，先于这张表匹配。
 * 启动时 {@link ConfigUiOperationCheck} 核对：这里的每一条都得由核心自己的代码处理，插件的申报不得与这里的重复。
 */
final class ConfigUiOperationCatalog {
    /** 这次请求命中的插件申报（{@link Entry}） */
    static final String REGISTERED_ENTRY = "nova.console.audit.registered-entry";

    record Action(String name, String description, Map<String, String> variables, boolean actionOnly) {
        Action(String name, String description, Map<String, String> variables) {
            this(name, description, variables, false);
        }
    }
    record Entry(String method, String route, Pattern pattern, List<String> variables, String name,
                 String description, boolean actionOnly) {
        Action action(Map<String, String> values) {
            return new Action(name, description, values, actionOnly);
        }

        /** 与权限表同样的键：方法 + 空格 + 路径模式，启动核对据它找处理方法（见 {@link ConfigUiOperationCheck}） */
        String key() {
            return method + " " + route;
        }

        boolean matches(HttpServletRequest request) {
            return method.equals(request.getMethod())
                    && (route.equals(ConfigUiPermissions.pattern(request)) || pattern.matcher(path(request)).matches());
        }

        /** 路径变量：MVC 已选中这条路由时取它解析好的值，否则按路径本身截；只记动作的一条不取 */
        Action resolve(HttpServletRequest request) {
            if (actionOnly) return action(Map.of());
            Map<String, String> values = new LinkedHashMap<>();
            if (route.equals(ConfigUiPermissions.pattern(request))) {
                Object bound = request.getAttribute(org.springframework.web.servlet.HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
                if (bound instanceof Map<?, ?> resolved) for (String name : variables)
                    if (resolved.get(name) instanceof String value) values.put(name, value);
                return action(values);
            }
            var match = pattern.matcher(path(request));
            if (match.matches())
                for (int i = 0; i < variables.size(); i++) values.put(variables.get(i), match.group(i + 1));
            return action(values);
        }
    }
    private static final List<Entry> ENTRIES = new ArrayList<>();
    static {
        add("POST", "values", "SETTINGS_SAVE", "保存控制台设置");
        add("POST", "setup/bot", "BOT_SAVE", "保存机器人连接");
        add("POST", "setup/test-bot", "BOT_TEST", "测试机器人连接");
        add("POST", "login/logout", "PLATFORM_LOGOUT", "退出平台登录");
        add("POST", "test-message", "MESSAGE_TEST", "发送测试消息");
        add("POST", "datasource", "DATASOURCE_SAVE", "保存整份推送配置");
        add("POST", "datasource/users", "STREAMER_ADD", "添加主播");
        add("POST", "datasource/users/{platform}/{uid}", "STREAMER_SAVE", "保存主播与推送通道");
        add("POST", "datasource/users/{platform}/{uid}/delete", "STREAMER_DELETE", "删除主播");
        add("POST", "state/copy-to-official-group", "PUSH_TARGET_MIGRATE", "把推送目标换成官方机器人");
        add("POST", "alert/test", "ALERT_TEST", "试发告警");
        add("POST", "accounts/{id}/enable", "ACCOUNT_ENABLE", "启用成员");
        add("POST", "accounts/{id}/disable", "ACCOUNT_DISABLE", "停用成员");
        add("POST", "accounts/{id}/role", "ACCOUNT_ROLE", "修改成员角色");
        add("POST", "accounts/{id}/streamers", "ACCOUNT_STREAMERS", "分配成员主播");
        add("DELETE", "accounts/{id}", "ACCOUNT_DELETE", "删除成员");
        add("POST", "accounts/local/bind", "ACCOUNT_BIND", "开始绑定本地管理员");
        add("DELETE", "accounts/local/binding", "ACCOUNT_UNBIND", "解除本地管理员绑定");
        add("POST", "auth/login", "LOGIN", "登录控制台");
        add("POST", "auth/logout", "LOGOUT", "退出控制台");
        add("GET", "oidc/login", "OIDC_LOGIN_START", "开始统一登录");
        add("GET", "oidc/callback", "OIDC_LOGIN", "完成统一登录或账号登记");
        add("POST", "oidc/backchannel-logout", "OIDC_LOGOUT", "接收统一登录注销");
        add("POST", "auth/passkey/login/options", "PASSKEY_LOGIN_START", "开始通行密钥登录");
        add("POST", "auth/passkey/login/verify", "PASSKEY_LOGIN", "完成通行密钥登录");
        add("POST", "auth/passkey/register/options", "PASSKEY_REGISTER_START", "开始登记通行密钥");
        add("POST", "auth/passkey/register/verify", "PASSKEY_REGISTER", "登记通行密钥");
        add("DELETE", "auth/passkeys/{id}", "PASSKEY_DELETE", "删除通行密钥");
        add("GET", "auth/totp/setup", "TOTP_SETUP", "开始绑定验证器");
        add("POST", "auth/totp/enroll", "TOTP_ENROLL", "绑定验证器");
        add("POST", "auth/totp/disable", "TOTP_DISABLE", "关闭二次验证");
        add("POST", "auth/totp/skip", "TOTP_SKIP", "跳过绑定验证器");
        add("POST", "auth/password/set", "PASSWORD_SET", "设置登录口令");
        add("POST", "auth/password/change", "PASSWORD_CHANGE", "修改登录口令");
        add("POST", "auth/password/reset", "PASSWORD_RESET", "重设登录口令");
        add("POST", "auth/agreement/accept", "AGREEMENT_ACCEPT", "同意使用协议");
        add("POST", "auth/agreement/revoke", "AGREEMENT_REVOKE", "撤回使用协议");
        add("POST", "api-tokens", "API_TOKEN_ISSUE", "签发访问令牌");
        add("POST", "api-tokens/{id}/revoke", "API_TOKEN_REVOKE", "吊销访问令牌");
        add("POST", "api-tokens/remote-access", "API_REMOTE_ACCESS_SAVE", "调整程序接口对任何地址开放的组");
        add("POST", "version/skip", "VERSION_SKIP", "跳过版本提醒");
        add("POST", "setup/test-sent", "SETUP_TEST_SENT", "记录初始测试发送");
        add("POST", "setup/rerun", "SETUP_RERUN", "重开设置引导");
        add("POST", "setup/rerun/consumed", "SETUP_RERUN_CONSUME", "确认重开设置引导");
        add("POST", "bot/targets/refresh", "TARGETS_REFRESH", "刷新机器人会话");
        add("POST", "assistant/key", "ASSISTANT_KEY_SAVE", "保存智能助手密钥");
        add("DELETE", "assistant/key", "ASSISTANT_KEY_DELETE", "清除智能助手密钥");
        add("POST", "assistant/test", "ASSISTANT_TEST", "测试智能助手连接");
        add("POST", "assistant/acknowledge", "ASSISTANT_ACKNOWLEDGE", "确认智能助手提示");
    }
    private ConfigUiOperationCatalog() { }

    private static void add(String method, String route, String name, String description) {
        ENTRIES.add(entry(method, route, name, description, false));
    }

    /** 核心自己登记的条目，不含任何插件的申报 */
    static List<Entry> coreEntries() {
        return Collections.unmodifiableList(ENTRIES);
    }

    /** 插件申报的条目：四个参数的写法只记动作，加了 {@code withTarget()} 的与核心条目一样记对象 */
    static List<Entry> pluginEntries(List<ConfigUiOperationProvider> providers) {
        return providers.stream().flatMap(provider -> provider.operations().stream())
                .map(ConfigUiOperationCatalog::entry).toList();
    }

    /** 插件申报的一条转成条目 */
    static Entry entry(ConfigUiOperationProvider.Operation op) {
        return entry(op.method(), op.route(), op.name(), op.description(), !op.recordsTarget());
    }

    private static Entry entry(String method, String route, String name, String description, boolean actionOnly) {
        List<String> variables = new ArrayList<>();
        StringBuilder regex = new StringBuilder("^/config/api");
        for (String part : route.split("/")) {
            regex.append('/');
            if (part.startsWith("{")) {
                variables.add(part.substring(1, part.length() - 1));
                regex.append("([^/]+)");
            } else regex.append(Pattern.quote(part));
        }
        return new Entry(method, "/config/api/" + route, Pattern.compile(regex + "/?$"), variables, name, description,
                actionOnly);
    }

    static Action action(HttpServletRequest request) {
        if (request.getAttribute(REGISTERED_ENTRY) instanceof Entry registered) return registered.resolve(request);
        var builtIn = find(request, ENTRIES);
        return builtIn != null ? builtIn : new Action("CONSOLE_OPERATION", "执行控制台操作", Map.of());
    }

    /** 按先后取第一条认得这次请求的 */
    static Entry match(HttpServletRequest request, List<Entry> entries) {
        for (Entry entry : entries) if (entry.matches(request)) return entry;
        return null;
    }

    static Action find(HttpServletRequest request, List<Entry> entries) {
        Entry entry = match(request, entries);
        return entry == null ? null : entry.resolve(request);
    }

    private static String path(HttpServletRequest request) {
        return request.getRequestURI().substring(request.getContextPath().length());
    }

    static boolean operation(HttpServletRequest request) {
        return !Set.of("GET", "HEAD", "OPTIONS").contains(request.getMethod())
                || !action(request).name.equals("CONSOLE_OPERATION");
    }
}
