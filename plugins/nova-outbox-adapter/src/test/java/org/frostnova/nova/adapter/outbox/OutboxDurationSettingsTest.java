package org.frostnova.nova.adapter.outbox;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.ConfigUiController;
import org.frostnova.nova.core.config.ui.ConfigUiControllerFixture;
import org.frostnova.nova.core.config.ui.ConfigurationMetadataService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.frostnova.nova.core.config.ui.ConfigurationFileServiceFixture.configFiles;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

class OutboxDurationSettingsTest {
    private static final String PREFIX = "novabot.adapter.outbox.";
    private static final String EXAMPLES = "10m、6h、14d";
    private static final List<String> DURATIONS = List.of("live-on-ttl", "live-off-ttl", "dynamic-ttl",
            "live-report-ttl", "reward-digest-ttl", "default-ttl", "claim-timeout", "retention");

    @TempDir Path directory;
    private Path config;
    private ConfigUiController settings;

    @BeforeEach
    void setup() throws IOException {
        config = directory.resolve("application.yml");
        Files.writeString(config, """
                novabot:
                  adapter:
                    outbox:
                      live-on-ttl: PT30M
                      pickup-alert-minutes: 5
                """);
        var files = configFiles(config);
        var core = new NovaCoreProperties();
        settings = ConfigUiControllerFixture.builder(core)
                .metadataService(new ConfigurationMetadataService())
                .fileService(files)
                .runtimeApplier(ConfigUiControllerFixture.runtimeApplier(core).configFile(files)
                        .contributors(List.of(new OutboxRuntimeAppliers())).build())
                .build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"10分钟", "abc"})
    @DisplayName("无法绑定的时长当场拒绝并给出示例，避免配置写坏后下次启动失败")
    void invalidDurationDoesNotReachDisk(String value) throws IOException {
        assertRejected(value, EXAMPLES);
    }

    @Test
    @DisplayName("纯数字须带单位，避免 10 被当成毫秒使通知几乎立刻过期")
    void bareDurationNeedsAUnit() throws IOException {
        assertRejected("10", "单位", "毫秒", EXAMPLES);
    }

    @Test
    @DisplayName("带单位及标准时长都能存入八个字段，并在启动时按原意绑定")
    void supportedSpellingsBindAfterSave() throws IOException {
        var saved = save(Map.of(PREFIX + "live-on-ttl", "10m", PREFIX + "live-off-ttl", "6h",
                PREFIX + "dynamic-ttl", "14d", PREFIX + "live-report-ttl", "90s",
                PREFIX + "reward-digest-ttl", "PT10M", PREFIX + "default-ttl", "1ms",
                PREFIX + "claim-timeout", "PT0.5S", PREFIX + "retention", "P2D"));
        assertTrue(saved.getBooleanValue("success"), saved::toJSONString);
        var rebound = new OutboxSettings();
        new Binder(new MapConfigurationPropertySource(configFiles(config).readAsLoaded()))
                .bind("novabot.adapter.outbox", Bindable.ofInstance(rebound));
        rebound.validate();
        assertEquals(List.of(Duration.ofMinutes(10), Duration.ofHours(6), Duration.ofDays(14),
                        Duration.ofSeconds(90), Duration.ofMinutes(10), Duration.ofMillis(1),
                        Duration.ofMillis(500), Duration.ofDays(2)),
                List.of(rebound.getLiveOnTtl(), rebound.getLiveOffTtl(), rebound.getDynamicTtl(),
                        rebound.getLiveReportTtl(), rebound.getRewardDigestTtl(), rebound.getDefaultTtl(),
                        rebound.getClaimTimeout(), rebound.getRetention()));
    }

    @Test
    @DisplayName("清空已保存的时长可以保存，重启后恢复缺省值")
    void clearingSavedDurationRestoresDefault() throws Exception {
        for (String name : DURATIONS.subList(1, DURATIONS.size())) {
            var saved = save(Map.of(PREFIX + name, "PT31M"));
            assertTrue(saved.getBooleanValue("success"), saved::toJSONString);
        }

        var mvc = MockMvcBuilders.standaloneSetup(settings).build();
        for (String name : DURATIONS) {
            var response = mvc.perform(post("/config/api/values").contentType("application/json")
                    .content(JSONObject.of(PREFIX + name, "").toJSONString())).andReturn().getResponse();
            var result = JSON.parseObject(response.getContentAsByteArray());
            assertEquals(200, response.getStatus(), result::toJSONString);
            assertTrue(result.getBooleanValue("success"), result::toJSONString);
            assertEquals(1, result.getIntValue("changed"), result::toJSONString);
            assertTrue(Files.readAllLines(config).stream().map(String::strip).anyMatch((name + ":")::equals), name);
        }

        var rebound = new OutboxSettings();
        new Binder(new MapConfigurationPropertySource(configFiles(config).readAsLoaded()))
                .bind("novabot.adapter.outbox", Bindable.ofInstance(rebound));
        rebound.validate();
        assertEquals(Duration.ofMinutes(10), rebound.getLiveOnTtl());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0s", "-10m", "1ns"})
    @DisplayName("外发箱拒绝启动时也会拒绝的时长，避免记录立即过期或启动失败")
    void outboxKeepsItsMinimumDuration(String value) throws IOException {
        String before = Files.readString(config);
        for (String name : DURATIONS) {
            var rejected = save(Map.of(PREFIX + name, value));
            assertFalse(rejected.getBooleanValue("success"), name + " " + rejected);
            assertTrue(rejected.getString("message").contains("1 毫秒"), rejected::toJSONString);
            assertEquals(before, Files.readString(config));
        }
    }

    @Test
    @DisplayName("旧的纯数字和原有写法照常显示，原样随其他设置保存时不误拒或改写")
    void unchangedDurationsKeepTheirFileSpelling() throws IOException {
        Files.writeString(config, Files.readString(config).replace("live-on-ttl: PT30M", """
                live-on-ttl:    10 # 原值
                      live-off-ttl: 'PT30M'"""));
        var values = settings.values().getJSONObject("values");
        assertEquals("10", values.getString(PREFIX + "live-on-ttl"));
        assertEquals("PT30M", values.getString(PREFIX + "live-off-ttl"));
        var saved = save(Map.of(PREFIX + "live-on-ttl", "10", PREFIX + "live-off-ttl", "PT30M",
                PREFIX + "pickup-alert-minutes", "6"));
        assertTrue(saved.getBooleanValue("success"), saved::toJSONString);
        assertEquals(1, saved.getIntValue("changed"));
        assertTrue(Files.readString(config).contains("live-on-ttl:    10 # 原值\n      live-off-ttl: 'PT30M'"));
        assertEquals("6", configFiles(config).read().get(PREFIX + "pickup-alert-minutes"));
    }

    @Test
    @DisplayName("每个时长框都有可见的填写示例，已有值时也知道单位怎么写")
    void durationFieldsAdvertiseExamples() {
        var schema = settings.schema();
        var fields = schema.getJSONArray("ungrouped").toList(JSONObject.class);
        for (String name : DURATIONS) {
            var field = fields.stream().filter(item -> (PREFIX + name).equals(item.getString("name")))
                    .findFirst().orElseThrow();
            assertEquals("string", field.getString("widget"));
            String summary = field.getString("summary");
            String visible = summary == null ? field.getString("description") : summary;
            assertTrue(visible.contains(EXAMPLES), field::toJSONString);
        }
    }

    private void assertRejected(String value, String... words) throws IOException {
        String before = Files.readString(config);
        var response = settings.save(Map.of(PREFIX + "live-on-ttl", value, PREFIX + "pickup-alert-minutes", "6"), false);
        var result = response.getBody();
        assertFalse(result.getBooleanValue("success"), result::toJSONString);
        assertEquals(400, response.getStatusCode().value());
        for (String word : words) {
            assertTrue(result.getString("message").contains(word), result::toJSONString);
        }
        assertEquals(before, Files.readString(config));
    }

    private JSONObject save(Map<String, String> changes) {
        return settings.save(changes, false).getBody();
    }
}
