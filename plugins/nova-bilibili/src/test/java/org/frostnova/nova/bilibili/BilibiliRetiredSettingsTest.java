package org.frostnova.nova.bilibili;

import org.frostnova.nova.bilibili.config.BilibiliRetiredConfigurationKeys;
import org.frostnova.nova.core.config.RetiredConfigurationKeyCheck;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BilibiliRetiredSettingsTest {
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void startsWithRetiredEventSettings(@TempDir Path dir, CapturedOutput output) throws IOException {
        Path config = dir.resolve("application.yml");
        Files.writeString(config, """
                novabot:
                  core:
                    event-stream:
                      enabled: true
                      path: /legacy/events
                      require-token: true
                      allowed-origins:
                        - https://panel.example
                      buffer-size: 2000
                      max-connections: 256
                      max-pending-connections: 128
                      max-connections-per-source: 128
                      max-concurrent-handshakes: 64
                      handshake-timeout-ms: 10000
                      io-timeout-ms: 10000
                  bilibili:
                    event-stream:
                      allowed-origins:
                        - https://older.example
                """);
        SpringApplication application = new SpringApplication(
                RetiredConfigurationKeyCheck.class, BilibiliRetiredConfigurationKeys.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setRegisterShutdownHook(false);
        try (var context = application.run("--spring.config.location=" + config.toUri())) {
            assertTrue(context.isActive());
            for (String prefix : List.of("novabot.core.event-stream", "novabot.bilibili.event-stream")) {
                List<String> warnings = output.getAll().lines()
                        .filter(line -> line.contains("WARN") && line.contains(prefix)).toList();
                assertEquals(1, warnings.size(), prefix);
                assertTrue(warnings.get(0).contains("不再使用") && warnings.get(0).contains("可以删掉"),
                        warnings.get(0));
            }
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void warnsForRetiredRankingKeys(CapturedOutput output) {
        SpringApplication application = new SpringApplication(
                RetiredConfigurationKeyCheck.class, BilibiliRetiredConfigurationKeys.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setRegisterShutdownHook(false);
        try (var context = application.run("--novabot.bilibili.ranking.top-n=10",
                "--novabot.bilibili.ranking.height-limit=200")) {
            assertTrue(context.isActive());
            for (String leaf : List.of("top-n", "height-limit")) {
                String warning = "配置项 novabot.bilibili.ranking." + leaf
                        + " 已撤销: 群内排行榜命令已取消。本场榜单可看「直播报告」，这一行可以删掉";
                assertEquals(1, output.getAll().lines()
                        .filter(line -> line.contains("WARN") && line.endsWith(warning)).count(), leaf);
            }
        }
    }
}
