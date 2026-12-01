package org.frostnova.nova.report.controller;

import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;

/** 报告版式各写操作在操作记录里的动作名；预览带了主播时记下是哪位主播 */
@NovaComponent
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ReportConsoleOperations implements ConfigUiOperationProvider {
    @Override
    public List<Operation> operations() {
        return List.of(
                new Operation("POST", "report/palettes/default", "PALETTE_SAVE", "保存报告默认配色").withTarget(),
                new Operation("POST", "report/preview", "REPORT_PREVIEW", "生成报告预览").withTarget());
    }
}
