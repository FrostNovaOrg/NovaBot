package org.frostnova.nova.console;

import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider;
import org.frostnova.nova.core.plugin.console.ConsolePaths;
import org.frostnova.nova.core.plugin.console.Subject;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;

/** 控制台产品页（推送、主播页、助手、运行状态、周报与直播报告、分析）各接口的访问权限 */
@NovaComponent
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConsolePluginPermissions implements ConfigUiPermissionProvider {
    private static final String API = ConsolePaths.BASE_PATH + "/api";
    private static final String STREAMER = API + "/streamers/{platform}/{uid}";

    @Override
    public List<Permission> permissions() {
        return List.of(
                // 推送：处理器与模板的清单人人一样；推送记录由 PushController 按账号过滤；开关与改模板管的是整个实例
                Permission.everyone("GET", API + "/handlers"),
                Permission.everyone("GET", API + "/templates"),
                Permission.filtered("GET", API + "/push-history"),
                Permission.admin("POST", API + "/push/toggle"),
                Permission.admin("POST", API + "/templates"),
                // 主播页：主播清单由 StreamerController 按账号过滤，其余只许名下的主播
                Permission.filtered("GET", API + "/streamers"),
                Permission.streamer("GET", STREAMER, Subject.PATH),
                Permission.streamer("GET", STREAMER + "/insights", Subject.PATH),
                Permission.streamer("GET", STREAMER + "/audience", Subject.PATH),
                Permission.streamer("GET", STREAMER + "/calendar", Subject.PATH),
                Permission.streamer("GET", STREAMER + "/fans", Subject.PATH),
                Permission.streamer("GET", STREAMER + "/sessions", Subject.PATH),
                Permission.streamer("GET", STREAMER + "/trend", Subject.PATH),
                Permission.streamer("GET", STREAMER + "/start-slots", Subject.PATH),
                Permission.streamer("GET", STREAMER + "/weekly-report", Subject.PATH),
                Permission.streamer("GET", STREAMER + "/live", Subject.PATH),
                Permission.streamer("GET", STREAMER + "/sessions/{start}/report", Subject.PATH),
                // 主播页里的助手：只许名下的主播
                Permission.streamer("POST", STREAMER + "/assistant/ask", Subject.PATH),
                Permission.streamer("GET", STREAMER + "/assistant/state", Subject.PATH),
                Permission.streamer("GET", STREAMER + "/assistant/memos", Subject.PATH),
                Permission.streamer("POST", STREAMER + "/assistant/memos", Subject.PATH),
                Permission.streamer("PUT", STREAMER + "/assistant/memos/{id}", Subject.PATH),
                Permission.streamer("DELETE", STREAMER + "/assistant/memos", Subject.PATH),
                Permission.streamer("DELETE", STREAMER + "/assistant/memos/{id}", Subject.PATH),
                // 主播名与查找：主播在查询参数或请求体里
                Permission.streamer("GET", API + "/streamer/name", Subject.QUERY),
                Permission.streamer("POST", API + "/streamer/lookup", Subject.LOOKUP),
                // 运行状态：总览由 RuntimeStateController 按账号过滤；订阅名单只许名下主播现有的通道；其余改的是整个实例
                Permission.filtered("GET", API + "/state"),
                Permission.streamer("POST", API + "/state/subscription", Subject.SUBSCRIPTION),
                Permission.admin("POST", API + "/state/command"),
                Permission.admin("POST", API + "/state/commands"),
                Permission.admin("POST", API + "/state/revenue"),
                Permission.admin("POST", API + "/state/quiet"),
                Permission.admin("POST", API + "/state/binding"),
                // 周报与直播报告：只许名下的主播；试发与发上一份还只许发到这位主播自己的通道
                Permission.streamer("GET", API + "/weekly-report/{platform}/{uid}/status", Subject.PATH),
                Permission.streamer("POST", API + "/weekly-report/{platform}/{uid}/preview", Subject.PATH),
                Permission.streamer("POST", API + "/weekly-report/{platform}/{uid}/trial", Subject.PATH).toOwnChannelOnly(),
                Permission.streamer("GET", API + "/live-report/{platform}/{uid}/latest", Subject.PATH),
                Permission.streamer("POST", API + "/live-report/{platform}/{uid}/send-latest", Subject.PATH).toOwnChannelOnly(),
                // 分析看的是全部主播
                Permission.admin("GET", API + "/analytics"),
                Permission.admin("GET", API + "/analytics/sessions"),
                // @全体额度由 AtAllQuotaController 按账号过滤
                Permission.filtered("GET", API + "/at-all/quota"));
    }
}
