package org.frostnova.nova.adapter.qqbot;

import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.plugin.console.ConfigurationGroup;
import org.frostnova.nova.core.plugin.console.ConfigurationGroupContributor;

import java.util.Map;

/** QQ 官方机器人的代理设置归设置页的「服务」组。 */
@NovaComponent
public class QqBotConfigurationGroups implements ConfigurationGroupContributor {
    @Override
    public Map<String, ConfigurationGroup> prefixes() {
        return Map.of(QqBotProxyProperties.PREFIX, ConfigurationGroup.SERVICE);
    }
}
