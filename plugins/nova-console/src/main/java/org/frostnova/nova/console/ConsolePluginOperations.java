package org.frostnova.nova.console;

import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;

/** 控制台产品页（推送、运行状态、主播页、周报与直播报告）各写操作在操作记录里的动作名，并记下是对哪位主播、哪个通道做的 */
@NovaComponent
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConsolePluginOperations implements ConfigUiOperationProvider {
    @Override
    public List<Operation> operations() {
        return List.of(
                // 推送页：全局开关与默认模板（请求体的 className 记为模板）
                new Operation("POST", "push/toggle", "PUSH_TOGGLE", "暂停或恢复全局推送").withTarget(),
                new Operation("POST", "templates", "TEMPLATE_SAVE", "保存默认模板").withTarget(),
                // 运行状态：通道在请求体里；订阅名单按权限申报的订阅名单形状读
                new Operation("POST", "state/command", "COMMAND_SAVE", "调整通道命令").withTarget(),
                new Operation("POST", "state/commands", "COMMANDS_SAVE", "批量调整通道命令").withTarget(),
                new Operation("POST", "state/revenue", "REVENUE_SAVE", "调整通道金额可见性").withTarget(),
                new Operation("POST", "state/quiet", "QUIET_SAVE", "调整通道静音时段").withTarget(),
                new Operation("POST", "state/subscription", "SUBSCRIPTION_REMOVE", "移除或清空订阅").withTarget(),
                new Operation("POST", "state/binding", "BINDING_SAVE", "调整通道主播绑定").withTarget(),
                // 主播页：主播在路径或请求体里
                new Operation("POST", "streamers/{platform}/{uid}/assistant/ask", "ASSISTANT_ASK", "使用主播智能助手").withTarget(),
                new Operation("POST", "streamer/lookup", "STREAMER_LOOKUP", "查询主播").withTarget(),
                // 周报与直播报告：主播在路径里，发往的通道在查询参数里
                new Operation("POST", "weekly-report/{platform}/{uid}/trial", "WEEKLY_REPORT_SEND", "发送运营周报").withTarget(),
                new Operation("POST", "weekly-report/{platform}/{uid}/preview", "WEEKLY_REPORT_PREVIEW", "生成运营周报预览").withTarget(),
                new Operation("POST", "live-report/{platform}/{uid}/send-latest", "LIVE_REPORT_SEND", "发送直播报告").withTarget());
    }
}
