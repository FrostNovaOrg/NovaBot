package org.frostnova.nova.adapter.onebot.config;

import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.plugin.console.RetiredConfigurationKeyContributor;

import java.util.List;

/** 告警收件人与 NapCat 设置从核心迁入 OneBot 的位置。 */
@NovaComponent
public class OneBotRetiredConfigurationKeys implements RetiredConfigurationKeyContributor {
    @Override
    public List<MovedSection> movedSections() {
        return List.of(
                new MovedSection("novabot.core.alert.qq-", OneBotPrefixes.ADAPTER_ALERT + ".",
                        "叶名 qq-platform 改 platform、qq-type 改 type、qq-num 改 num"),
                new MovedSection("novabot.core.config-ui.napcat.", OneBotPrefixes.ADAPTER_NAPCAT + ".", ""));
    }
}
