package org.frostnova.nova.bilibili.config;

import org.frostnova.nova.core.plugin.console.ConfigurationGroup;
import org.frostnova.nova.core.plugin.console.ConfigurationGroupContributor;
import org.frostnova.nova.core.config.ui.ConfigurationGroups;
import org.frostnova.nova.core.plugin.NovaComponent;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 哔哩哔哩插件申报给设置页的配置分组前缀
 * <p>
 * 此前这八条写死在核心的分组表里，于是没装本插件的实例也背着这些键名。
 * 装了本插件才把账号／直播／动态等前缀登记进对应的组；插件挪走，前缀跟着消失。
 */
@NovaComponent
public class BilibiliConfigurationGroups implements ConfigurationGroupContributor {
    private static final String PREFIX = "novabot.bilibili";

    @Override
    public Map<String, ConfigurationGroup> prefixes() {
        Map<String, ConfigurationGroup> prefixes = new LinkedHashMap<>();
        prefixes.put(PREFIX + ".account", ConfigurationGroups.COLLECT);
        prefixes.put(PREFIX + ".live", ConfigurationGroups.COLLECT);
        prefixes.put(PREFIX + ".dynamic", ConfigurationGroups.COLLECT);
        prefixes.put(PREFIX + ".live.report-logo-path", ConfigurationGroups.REPORT);
        prefixes.put(PREFIX + ".live.word-cloud-exclude-uids", ConfigurationGroups.REPORT);
        prefixes.put(PREFIX + ".live.word-cloud-block-words", ConfigurationGroups.REPORT);
        prefixes.put(PREFIX + ".dynamic.logo-path", ConfigurationGroups.REPORT);
        prefixes.put(PREFIX + ".debug", ConfigurationGroups.LOG_DEBUG);
        prefixes.put(PREFIX + ".bilibili-thread", ConfigurationGroups.SERVICE);
        prefixes.put(PREFIX + ".network", ConfigurationGroups.SERVICE);
        return prefixes;
    }
}
