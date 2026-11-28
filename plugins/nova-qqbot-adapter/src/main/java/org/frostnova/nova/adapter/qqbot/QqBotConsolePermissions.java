package org.frostnova.nova.adapter.qqbot;

import org.frostnova.nova.core.config.ui.ConfigUiController;
import org.frostnova.nova.core.config.ui.ConfigUiPermissionProvider;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;

/** QQ 官方机器人各控制台接口的访问权限：凭据、发送间隔、欢迎语、群备注与管理员认领管的是整个实例，只给管理员 */
@NovaComponent
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class QqBotConsolePermissions implements ConfigUiPermissionProvider {
    private static final String QQBOT = ConfigUiController.BASE_PATH + "/api/qqbot";

    @Override
    public List<Permission> permissions() {
        return List.of(
                Permission.admin("GET", QQBOT + "/state"),
                Permission.admin("POST", QQBOT + "/credentials"),
                Permission.admin("POST", QQBOT + "/interval"),
                Permission.admin("GET", QQBOT + "/welcome"),
                Permission.admin("POST", QQBOT + "/welcome"),
                Permission.admin("POST", QQBOT + "/groups/{num}/remark"),
                Permission.admin("POST", QQBOT + "/admin-claims/code"),
                Permission.admin("POST", QQBOT + "/admin-claims/{memberNum}/revoke"));
    }
}
