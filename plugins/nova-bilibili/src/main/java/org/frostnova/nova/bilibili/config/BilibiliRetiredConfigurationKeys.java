package org.frostnova.nova.bilibili.config;

import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.plugin.console.RetiredConfigurationKeyContributor;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** B 站调度线程池、群内排行榜和事件流的旧配置。 */
@NovaComponent
public class BilibiliRetiredConfigurationKeys implements RetiredConfigurationKeyContributor {
    @Override
    public Map<String, String> retiredKeys() {
        String schedulerHint = "B 站这一池是定时调度器，只按「核心线程数」（core-pool-size）那一项开线程。这一行从来没起过作用，可以删掉";
        String rankingHint = "群内排行榜命令已取消。本场榜单可看「直播报告」，这一行可以删掉";
        Map<String, String> keys = new LinkedHashMap<>();
        keys.put("novabot.bilibili.bilibili-thread.max-pool-size", schedulerHint);
        keys.put("novabot.bilibili.bilibili-thread.queue-capacity", schedulerHint);
        keys.put("novabot.bilibili.bilibili-thread.keep-alive-seconds", schedulerHint);
        keys.put("novabot.bilibili.ranking.top-n", rankingHint);
        keys.put("novabot.bilibili.ranking.height-limit", rankingHint);
        return keys;
    }

    @Override
    public List<String> retiredPrefixes() {
        return List.of("novabot.bilibili.event-stream.");
    }
}
