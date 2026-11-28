package org.frostnova.nova.bilibili.controller;

import org.frostnova.nova.core.config.ui.ConfigUiController;
import org.frostnova.nova.core.config.ui.ConfigUiPermissionProvider;
import org.frostnova.nova.core.config.ui.ConfigUiPermissions.Subject;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;

/** 哔哩哔哩各控制台接口的访问权限：主播头像只给名下有这位主播的成员 */
@NovaComponent
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class BilibiliConsolePermissions implements ConfigUiPermissionProvider {
    @Override
    public List<Permission> permissions() {
        return List.of(Permission.streamer("GET",
                ConfigUiController.BASE_PATH + "/api/streamers/{platform}/{uid}/avatar", Subject.PATH));
    }
}
