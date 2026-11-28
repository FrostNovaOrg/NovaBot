package org.frostnova.nova.report.controller;

import org.frostnova.nova.core.config.ui.ConfigUiPermissionProvider;
import org.frostnova.nova.core.config.ui.ConfigUiPermissions.Subject;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;

/** 报告版式各控制台接口的访问权限 */
@NovaComponent
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ReportConsolePermissions implements ConfigUiPermissionProvider {
    @Override
    public List<Permission> permissions() {
        return List.of(
                // 版式项清单与配色清单人人一样
                Permission.everyone("GET", BilibiliReportLayoutController.LAYOUT_OPTIONS_PATH),
                Permission.everyone("GET", BilibiliReportLayoutController.PALETTES_PATH),
                // 预览带了主播（streamerPlatform、streamerUid）时只许名下的；两项都不带时不针对任何主播
                Permission.streamer("POST", BilibiliReportLayoutController.PREVIEW_PATH, Subject.PREVIEW),
                // 默认配色改的是整个实例
                Permission.admin("POST", BilibiliReportLayoutController.DEFAULT_PALETTE_PATH));
    }
}
