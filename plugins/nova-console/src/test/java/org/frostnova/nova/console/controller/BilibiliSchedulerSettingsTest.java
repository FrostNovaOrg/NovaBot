package org.frostnova.nova.console.controller;

import com.alibaba.fastjson2.JSONObject;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.frostnova.nova.adapter.onebot.config.OneBotConfigurationGroups;
import org.frostnova.nova.adapter.outbox.OutboxPluginAutoConfiguration;
import org.frostnova.nova.bilibili.config.BilibiliConfigurationGroups;
import org.frostnova.nova.bilibili.config.BilibiliRetiredConfigurationKeys;
import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.bilibili.config.NovaBilibiliThreadPoolConfig;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.ConfigUiController;
import org.frostnova.nova.core.config.ui.ConfigUiControllerFixture;
import org.frostnova.nova.core.config.ui.ConfigurationDangerResolver;
import org.frostnova.nova.core.config.ui.ConfigurationEffectResolver;
import org.frostnova.nova.core.plugin.console.ConfigurationGroupContributor;
import org.frostnova.nova.core.config.ui.ConfigurationLabelResolver;
import org.frostnova.nova.core.config.ui.ConfigurationLevelResolver;
import org.frostnova.nova.core.config.ui.ConfigurationMetadataService;
import org.frostnova.nova.core.config.RetiredConfigurationKeyCheck;
import org.frostnova.nova.interact.config.InteractConfigurationGroups;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.frostnova.nova.core.config.ui.ConfigurationFileServiceFixture.configFiles;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@DisplayName("B站调度设置兼容旧配置")
class BilibiliSchedulerSettingsTest {
    private static final String PREFIX = "novabot.bilibili.bilibili-thread.";
    private static final List<String> RETIRED = List.of("max-pool-size", "queue-capacity", "keep-alive-seconds");
    private static final String CONFIG = """
            novabot:
              bilibili:
                bilibili-thread:
                  core-pool-size: 7
                  max-pool-size: 32 # keep maximum
                  queue-capacity: 256 # keep queue
                  keep-alive-seconds: 300 # keep idle
              core:
                config-ui:
                  enabled: true
            """;
    @TempDir Path dir;

    // Loaded explicitly by this test, outside the console plugin's component scan.
    @EnableConfigurationProperties(NovaBilibiliProperties.class)
    @Import({RetiredConfigurationKeyCheck.class, BilibiliRetiredConfigurationKeys.class, NovaBilibiliThreadPoolConfig.class})
    static class StartupConfiguration {}

    // 抓升级后旧行导致启动报错，或核心线程数无法绑定的故障。
    @Test
    @DisplayName("旧配置照常启动，核心线程数仍决定调度线程数")
    void oldConfigurationStarts() throws IOException {
        startAndWarnings(CONFIG, 7);
        startAndWarnings(CONFIG.replace("core-pool-size: 7", "core-pool-size: 1"), 2);
    }

    // 抓旧行默默失效、使用者仍以为它生效的故障；同时防止没有旧行时误报。
    @Test
    @DisplayName("三条旧行各提醒从未生效且可删除，没有旧行时不提醒")
    void warnsForEveryUnusedSettingOnlyWhenPresent() throws IOException {
        List<String> warnings = startAndWarnings(CONFIG, 7);
        assertEquals(3, warnings.size(), "三条旧行应各提醒一次");
        for (String key : RETIRED) {
            List<String> matching = warnings.stream().filter(line -> line.contains(PREFIX + key)).toList();
            assertEquals(1, matching.size(), key);
            for (String text : List.of("定时调度器", "核心线程数", "从来没起过作用", "可以删掉")) {
                assertTrue(matching.get(0).contains(text), matching.get(0));
            }
        }
        String currentOnly = CONFIG.lines().filter(line -> RETIRED.stream().noneMatch(line::contains))
                .collect(java.util.stream.Collectors.joining("\n"));
        assertEquals(List.of(), startAndWarnings(currentOnly, 7));
    }

    private List<String> startAndWarnings(String content, int poolSize) throws IOException {
        Path config = dir.resolve("startup.yml");
        Files.writeString(config, content);
        Logger logger = (Logger) LoggerFactory.getLogger(RetiredConfigurationKeyCheck.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        try {
            SpringApplication application = new SpringApplication(StartupConfiguration.class);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.setRegisterShutdownHook(false);
            application.setLogStartupInfo(false);
            application.addListeners((org.springframework.context.ApplicationListener<org.springframework.boot.context.event.ApplicationStartedEvent>)
                    event -> logger.addAppender(appender));
            try (var context = assertDoesNotThrow(() -> application.run(
                    "--spring.config.location=" + config.toUri(), "--spring.main.banner-mode=off"))) {
                assertEquals(content.contains("core-pool-size: 1") ? 1 : 7,
                        context.getBean(NovaBilibiliProperties.class).getBilibiliThread().getCorePoolSize());
                assertEquals(poolSize, context.getBean(org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler.class).getScheduledThreadPoolExecutor().getCorePoolSize());
            }
            return appender.list.stream().filter(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)
                    .map(ILoggingEvent::getFormattedMessage).toList();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    @DisplayName("设置页 schema 省去调度线程设置")
    void schemaOmitsSchedulerSettings() throws IOException {
        try (var context = context()) {
            JSONObject schema = controller(context, new ConfigurationMetadataService()).schema();
            List<JSONObject> fields = new ArrayList<>();
            for (Object group : schema.getJSONArray("groups")) {
                for (Object field : ((JSONObject) group).getJSONArray("fields")) {
                    JSONObject item = (JSONObject) field;
                    if (item.getString("name").startsWith(PREFIX)) fields.add(item);
                }
            }
            assertTrue(fields.isEmpty(), "调度线程设置仍在分组字段中");
            for (Object field : schema.getJSONArray("ungrouped")) {
                assertFalse(((JSONObject) field).getString("name").startsWith(PREFIX));
            }
        }
    }

    @Test
    @DisplayName("安装全部官方插件时，设置页省去 31 个只在配置文件中修改的项")
    void schemaOmitsAllFileOnlySettings() throws Exception {
        List<String> fileOnlyKeys = List.of(
                "novabot.core.config-ui.agreement.accepted-version",
                "novabot.core.config-ui.agreement.accepted-at",
                "novabot.core.config-ui.agreement.accepted-by",
                "novabot.core.config-ui.agreement.accepted-actor",
                "novabot.core.config-ui.agreement.accepted-actor-record",
                "novabot.core.config-ui.enabled",
                "novabot.core.sender",
                "novabot.core.alert.webhook-headers",
                "novabot.core.paint.extra-copyrights",
                "novabot.core.exec.rules",
                "novabot.core.paint.auto-expand-height",
                "novabot.core.network-thread.core-pool-size",
                "novabot.core.network-thread.max-pool-size",
                "novabot.core.network-thread.queue-capacity",
                "novabot.core.network-thread.keep-alive-seconds",
                "novabot.core.live.live-data-path",
                "novabot.core.datasource.json-path",
                "novabot.adapter.onebot.napcat.token-hash",
                "novabot.adapter.onebot.senders",
                "novabot.adapter.onebot.base-url",
                "novabot.adapter.onebot.websocket-thread.core-pool-size",
                "novabot.adapter.onebot.websocket-thread.max-pool-size",
                "novabot.adapter.onebot.websocket-thread.queue-capacity",
                "novabot.adapter.onebot.websocket-thread.keep-alive-seconds",
                "novabot.bilibili.bilibili-thread.core-pool-size",
                "novabot.bilibili.live.max-decompressed-bytes",
                "novabot.bilibili.live.max-decode-nesting-depth",
                "novabot.bilibili.account.cookie-path",
                "novabot.bilibili.account.key-path",
                "novabot.bilibili.interact.account.cookie-path",
                "novabot.bilibili.interact.account.key-path");

        try (var context = context()) {
            var beans = context.getBeanFactory();
            beans.registerSingleton("oneBotConfigurationGroups", new OneBotConfigurationGroups());
            beans.registerSingleton("outboxConfigurationGroups", new OutboxPluginAutoConfiguration());
            beans.registerSingleton("interactConfigurationGroups", new InteractConfigurationGroups());
            var mvc = MockMvcBuilders.standaloneSetup(controller(context, new ConfigurationMetadataService())).build();
            var response = mvc.perform(get("/config/api/schema")).andExpect(status().isOk());
            for (String key : fileOnlyKeys) {
                response.andExpect(jsonPath("$.groups[*].fields[*].name", not(hasItem(key))))
                        .andExpect(jsonPath("$.ungrouped[*].name", not(hasItem(key))));
            }
        }
    }

    // 抓保存别的设置时拒绝旧文件，或偷偷删除、改写旧行的故障。
    @Test
    @DisplayName("控制台保存其他项成功，三条旧行逐字保留")
    void consoleSavePreservesOldLines() throws IOException {
        try (var context = context()) {
            var controller = controller(context, new ConfigurationMetadataService());
            var response = controller.save(Map.of("novabot.core.config-ui.enabled", "false"));
            assertEquals(200, response.getStatusCode().value());
            assertTrue(response.getBody().getBooleanValue("success"), response.getBody().toString());
            String saved = Files.readString(dir.resolve("application.yml"));
            for (String line : CONFIG.lines().filter(line -> RETIRED.stream().anyMatch(line::contains)).toList()) {
                assertTrue(saved.lines().anyMatch(line::equals), line);
            }
            assertTrue(saved.contains("enabled: false"));
        }
    }

    private AnnotationConfigApplicationContext context() {
        return new AnnotationConfigApplicationContext(NovaCoreProperties.class, NovaBilibiliProperties.class,
                BilibiliConfigurationGroups.class);
    }
    @SuppressWarnings("unchecked")
    private ConfigUiController controller(AnnotationConfigApplicationContext context,
                                          ConfigurationMetadataService metadata) throws IOException {
        return controller(context, metadata, new ConfigurationLabelResolver(context));
    }

    @SuppressWarnings("unchecked")
    private ConfigUiController controller(AnnotationConfigApplicationContext context,
                                          ConfigurationMetadataService metadata,
                                          ConfigurationLabelResolver labelResolver) throws IOException {
        Path config = dir.resolve("application.yml");
        Files.writeString(config, CONFIG);
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(dir.resolve("data.json").toString());
        return ConfigUiControllerFixture.builder(properties)
                .metadataService(metadata)
                .fileService(configFiles(config))
                .levelResolver(new ConfigurationLevelResolver(context))
                .labelResolver(labelResolver)
                .effectResolver(new ConfigurationEffectResolver(context))
                .dangerResolver(new ConfigurationDangerResolver(context))
                .groupContributors(context.getBeanProvider(ConfigurationGroupContributor.class))
                .alertService(mock(org.frostnova.nova.core.alert.AlertService.class))
                .build();
    }

}
