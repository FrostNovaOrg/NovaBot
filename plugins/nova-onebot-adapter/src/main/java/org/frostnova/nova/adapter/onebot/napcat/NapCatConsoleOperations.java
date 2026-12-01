package org.frostnova.nova.adapter.onebot.napcat;

import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import java.util.List;

/** 签发 NapCat 管理页登录凭据在操作记录里的动作名 */
@NovaComponent
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class NapCatConsoleOperations implements ConfigUiOperationProvider {
    @Override
    public List<Operation> operations() {
        return List.of(new Operation("POST", "napcat/credential", "NAPCAT_CREDENTIAL", "换取机器人管理凭据").withTarget());
    }
}
