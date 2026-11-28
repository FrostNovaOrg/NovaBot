package org.frostnova.nova.adapter.onebot.napcat;

import org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;

/** NapCat 引导页、续登脚本、配置状态与签发凭据的访问权限：能拿到 NapCat 管理页的登录凭据，只给管理员 */
@NovaComponent
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class NapCatConsolePermissions implements ConfigUiPermissionProvider {
    @Override
    public List<Permission> permissions() {
        return List.of(
                Permission.admin("GET", NapCatBootstrapController.PAGE_PATH),
                Permission.admin("GET", NapCatBootstrapController.PAGE_PATH + "/napcat-resume.js"),
                Permission.admin("GET", NapCatBootstrapController.CONSOLE_PATH),
                Permission.admin("POST", NapCatBootstrapController.CREDENTIAL_PATH));
    }
}
