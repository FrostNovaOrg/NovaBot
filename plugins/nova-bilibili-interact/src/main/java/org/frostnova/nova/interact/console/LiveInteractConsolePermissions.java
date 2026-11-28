package org.frostnova.nova.interact.console;

import org.frostnova.nova.core.config.ui.ConfigUiController;
import org.frostnova.nova.core.config.ui.ConfigUiPermissionProvider;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;

/** 直播间互动各控制台接口的访问权限：选发弹幕的账号、查房间字数上限、试发一条、设置与发送记录，只给管理员 */
@NovaComponent
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class LiveInteractConsolePermissions implements ConfigUiPermissionProvider {
    private static final String DANMAKU = ConfigUiController.BASE_PATH + "/api/interact/danmaku";

    @Override
    public List<Permission> permissions() {
        return List.of(
                Permission.admin("GET", DANMAKU + "/state"),
                Permission.admin("GET", DANMAKU + "/limit"),
                Permission.admin("POST", DANMAKU + "/test"),
                Permission.admin("GET", DANMAKU + "/settings"),
                Permission.admin("POST", DANMAKU + "/settings"),
                Permission.admin("GET", DANMAKU + "/history"));
    }
}
