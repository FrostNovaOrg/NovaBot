package org.frostnova.nova.adapter.outbox;

import org.frostnova.nova.core.config.ui.ConfigUiController;
import org.frostnova.nova.core.config.ui.ConfigUiPermissionProvider;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;

/** 外发箱各控制台接口的访问权限 */
@NovaComponent
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxConsolePermissions implements ConfigUiPermissionProvider {
    private static final String OUTBOX = ConfigUiController.BASE_PATH + "/api/outbox";

    @Override
    public List<Permission> permissions() {
        return List.of(
                // 外发记录、概况与记录里的图：成员只拿得到名下主播的那几条，由 OutboxRecordController 按账号过滤
                Permission.filtered("GET", OUTBOX + "/records"),
                Permission.filtered("GET", OUTBOX + "/summary"),
                Permission.filtered("GET", OUTBOX + "/records/{num}/images/{segment}"),
                Permission.admin("POST", OUTBOX + "/records/{num}/requeue"),
                Permission.admin("POST", OUTBOX + "/records/{num}/void"),
                // 会话清单：成员只拿得到挂在自己名下主播上的那几个，由 OutboxConversationController 按账号过滤；
                // 新建、修改、停用只给管理员
                Permission.filtered("GET", OUTBOX + "/conversations"),
                Permission.admin("POST", OUTBOX + "/conversations"),
                Permission.admin("PUT", OUTBOX + "/conversations/{num}"),
                Permission.admin("POST", OUTBOX + "/conversations/{num}/disable"));
    }
}
