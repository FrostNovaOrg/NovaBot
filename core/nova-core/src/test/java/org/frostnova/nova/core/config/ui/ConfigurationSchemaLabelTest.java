package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.plugin.account.BotConnectionTester;
import org.frostnova.nova.core.assistant.AssistantProperties;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.frostnova.nova.core.config.ui.ConfigurationFileServiceFixture.configFiles;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * schema 把中文名和单位交给界面
 * <p>
 * 标题不再是键名末段；单位从说明里抽出，说明原文不动。
 */
@DisplayName("设置页 schema 的中文名与单位")
class ConfigurationSchemaLabelTest {

    private static final String AGREEMENT_VERSION = "novabot.core.config-ui.agreement.accepted-version";
    private static final String LIVE_DATA_PATH = "novabot.core.live.live-data-path";

    @TempDir
    Path dir;

    @Test
    @DisplayName("只在配置文件中编辑的项不进入设置页字段清单")
    void schemaOmitsFileOnlySettings() throws Exception {
        try (var context = context()) {
            var mvc = MockMvcBuilders.standaloneSetup(controller(context, new ConfigurationMetadataService())).build();
            mvc.perform(get("/config/api/schema"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$..fields[*].name", not(hasItem(AGREEMENT_VERSION))))
                    .andExpect(jsonPath("$..fields[*].name", not(hasItem(LIVE_DATA_PATH))))
                    .andExpect(jsonPath("$.ungrouped[*].name", not(hasItem(AGREEMENT_VERSION))))
                    .andExpect(jsonPath("$.ungrouped[*].name", not(hasItem(LIVE_DATA_PATH))));
        }
    }

    @Test
    @DisplayName("只在配置文件中编辑的项仍从配置文件读回")
    void valuesReturnsFileOnlySettings() throws Exception {
        try (var context = context()) {
            var settings = controller(context, new ConfigurationMetadataService());
            Files.writeString(dir.resolve("application.yml"), """
                    novabot:
                      core:
                        config-ui:
                          agreement:
                            accepted-version: 1
                        live:
                          live-data-path: archive/live.json
                    """);
            var mvc = MockMvcBuilders.standaloneSetup(settings).build();
            mvc.perform(get("/config/api/values"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.values['" + AGREEMENT_VERSION + "']").value("1"))
                    .andExpect(jsonPath("$.values['" + LIVE_DATA_PATH + "']").value("archive/live.json"));
        }
    }

    @Test
    @DisplayName("quiet-start 中文名、convergence-interval 单位为秒、enabled 无单位")
    void schemaExposesChineseNameAndUnit() throws IOException {
        try (AnnotationConfigApplicationContext context = context()) {
            ConfigUiController controller = controller(context, new ConfigurationMetadataService());
            JSONObject schema = controller.schema();
            assertEquals("静音时段 · 开始",
                    field(schema, "novabot.core.push.quiet-start").getString("label"));
            assertEquals("秒",
                    field(schema, "novabot.core.alert.convergence-interval").getString("unit"));
            assertNull(field(schema, "novabot.core.push.enabled").get("unit"));
        }
    }

    @Test
    @DisplayName("两项日志级别带有序候选和显示名，避免只能手填、错到保存时才发现")
    void logLevelsCarryChoicesAndLabels() throws IOException {
        try (var context = context()) {
            JSONObject schema = controller(context, new ConfigurationMetadataService()).schema();
            var choices = List.of("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "OFF");
            for (String key : List.of("novabot.core.log.console", "novabot.core.log.file")) {
                JSONObject item = field(schema, key);
                assertEquals(choices, item.getList("choices", String.class), key);
                JSONObject labels = item.getJSONObject("choiceLabels");
                assertNotNull(labels, key);
                assertEquals(choices.size(), labels.size(), key);
                for (String choice : choices) {
                    String label = labels.getString(choice);
                    assertTrue(label != null && label.startsWith(choice) && label.matches(".*[\\p{IsHan}].*"), choice);
                }
            }
        }
    }

    @Test
    @DisplayName("日志配置缺项时下拉框以 INFO 为当前值，避免误显示首项 TRACE")
    void unsetLogLevelsProvideAnInfoDefault() throws IOException {
        try (var context = context()) {
            var settings = controller(context, new ConfigurationMetadataService());
            JSONObject values = settings.values().getJSONObject("values");
            JSONObject schema = settings.schema();
            for (String key : List.of("novabot.core.log.console", "novabot.core.log.file")) {
                assertFalse(values.containsKey(key), key);
                assertEquals("INFO", field(schema, key).getString("defaultValue"), key);
            }
        }
    }

    @Test
    @DisplayName("Webhook 请求方式明确列出 POST、GET，避免通用设置只能手填")
    void webhookMethodCarriesChoices() throws IOException {
        try (var context = context()) {
            JSONObject schema = controller(context, new ConfigurationMetadataService()).schema();
            JSONObject item = field(schema, "novabot.core.alert.webhook-method");
            assertEquals(List.of("POST", "GET"), item.getList("choices", String.class));
        }
    }

    @Test
    @DisplayName("智能助手六项金额都是数字框，单位沿用现有显示")
    void assistantAmountsUseNumberWidgets() throws IOException {
        try (var context = context()) {
            JSONObject schema = controller(context, new ConfigurationMetadataService()).schema();
            for (String suffix : List.of("weekly-budget-yuan", "streamer-daily-budget-yuan",
                    "streamer-weekly-budget-yuan", "price-input-yuan-per-million",
                    "price-cached-input-yuan-per-million", "price-output-yuan-per-million")) {
                JSONObject item = field(schema, "novabot.assistant." + suffix);
                assertEquals("number", item.getString("widget"), suffix);
                assertEquals(suffix.startsWith("price-") ? "元／百万" : null, item.getString("unit"), suffix);
            }
        }
    }

    @Test
    @DisplayName("总额度与主播额度在智能助手普通设置中相邻，保存后即时生效")
    void assistantBudgetsAppearTogether() throws IOException {
        var metadata = new ConfigurationMetadataService();
        String template = ConfigurationTemplate.render(metadata.getFields(), Map.of());
        try (var context = context();
             var baseline = getClass().getResourceAsStream("/configuration-baseline/assistant-budget-schema.txt")) {
            JSONObject schema = controller(context, metadata).schema();
            String prefix = "novabot.assistant.";
            int order = field(schema, prefix + "weekly-budget-yuan").getIntValue("order") - 1;
            for (String line : new String(baseline.readAllBytes(), StandardCharsets.UTF_8).lines().toList()) {
                String key = line.substring(0, line.indexOf('|'));
                JSONObject item = field(schema, prefix + key);
                assertTrue(template.contains(key), key);
                assertEquals("assistant", item.getString("group"), key);
                assertEquals(++order, item.getIntValue("order"), key);
                assertEquals(line, String.join("|", key, item.getString("label"), item.getString("level"),
                        item.getString("effect"), item.getString("widget"), item.getString("description")));
            }
        }
    }

    /**
     * 抓的用户故障：常用的整组掉进高级（新标注没进 schema、或核心那几节的级别落了空），
     * 行内短说明与问号里的整段说明对不上号，静音时段认不出是时刻、只能手敲。
     * 没标短说明的项两栏都是 null，界面照旧在行内摆整段说明——插件不标也不少字。
     */
    @Test
    @DisplayName("schema 带出级别、短说明、问号里的整段说明与值的种类；没标的为 null")
    void schemaExposesLevelSummaryAndFormat() throws IOException {
        try (AnnotationConfigApplicationContext context = context()) {
            JSONObject schema = controller(context, new ConfigurationMetadataService()).schema();

            JSONObject quietStart = field(schema, "novabot.core.push.quiet-start");
            assertEquals("COMMON", quietStart.getString("level"));
            assertEquals("TIME_OF_DAY", quietStart.getString("format"));
            assertEquals(quietStart.getString("description"), quietStart.getString("help"),
                    "问号里放的就是整段说明");

            JSONObject queue = field(schema, "novabot.core.alert.retry-queue-size");
            assertEquals("ADVANCED", queue.getString("level"));
            assertEquals("队列满后丢弃最旧的告警，并记录日志。", queue.getString("summary"));
            assertNull(queue.get("help"), "标了不给问号的，help 为 null");

            // novacore 的直播数据字段也能解析到级别。
            assertEquals("COMMON", field(schema, "novabot.core.live.save-live-data").getString("level"));

            JSONObject port = field(schema, "server.port");
            assertNull(port.get("summary"), "没标短说明：summary 为 null，界面照旧摆整段说明");
            assertNull(port.get("help"));
            assertNull(port.get("format"));
        }
    }

    @Test
    @DisplayName("插件项的中文名与单位原样进 schema（名字来路由插件模块自证）")
    void pluginLabelAndUnitPassThroughSchema() throws IOException {
        ConfigurationMetadataService metadata = mock(ConfigurationMetadataService.class);
        when(metadata.getFields()).thenReturn(List.of(
                new ConfigurationMetadataService.ConfigurationField(
                        "novabot.bilibili.account.anonymous",
                        "java.lang.Boolean",
                        "完全不使用登录凭据运行",
                        false),
                new ConfigurationMetadataService.ConfigurationField(
                        "novabot.bilibili.network.api-retry-interval",
                        "java.lang.Integer",
                        "接口请求失败后的重试间隔，单位：毫秒",
                        3000)));
        try (AnnotationConfigApplicationContext context = context()) {
            ConfigurationLabelResolver labels = new ConfigurationLabelResolver(context) {
                @Override
                public Map<String, String> getLabels() {
                    Map<String, String> result = new HashMap<>(super.getLabels());
                    result.put("novabot.bilibili.account.anonymous", "匿名模式");
                    return Map.copyOf(result);
                }
            };
            JSONObject schema = controller(context, metadata, labels).schema();
            assertEquals("匿名模式",
                    field(schema, "novabot.bilibili.account.anonymous").getString("label"));
            assertEquals("毫秒",
                    field(schema, "novabot.bilibili.network.api-retry-interval").getString("unit"));
        }
    }

    private AnnotationConfigApplicationContext context() {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.register(NovaCoreProperties.class, AssistantProperties.class);
        context.refresh();
        return context;
    }

    @Test
    @DisplayName("连接卡负责的开关不出现在设置页，其它布尔项仍可编辑")
    void channelSwitchHasOneEditor() throws IOException {
        String channelKey = "novabot.core.sender.example.enabled";
        String otherKey = "novabot.core.sender.example.detect.enabled";
        var metadata = mock(ConfigurationMetadataService.class);
        when(metadata.getFields()).thenReturn(List.of(
                new ConfigurationMetadataService.ConfigurationField(channelKey, "java.lang.Boolean", "", true),
                new ConfigurationMetadataService.ConfigurationField(otherKey, "java.lang.Boolean", "", true)));
        try (var context = context()) {
            var controller = controller(context, metadata);
            assertEquals("boolean", field(controller.schema(), channelKey).getString("widget"));
            var tester = mock(BotConnectionTester.class);
            when(tester.channelSwitch()).thenReturn(Optional.of(
                    new BotConnectionTester.ChannelSwitch(channelKey, "示例", true, "", List.of())));
            context.getBeanFactory().registerSingleton("tester", tester);
            var schema = controller.schema();
            assertFalse(schema.toJSONString().contains(channelKey), "设置页仍有连接卡上的开关");
            assertEquals("boolean", field(schema, otherKey).getString("widget"));
        }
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
        Files.writeString(config, "novabot:\n  core:\n    config-ui:\n      enabled: true\n",
                StandardCharsets.UTF_8);
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(dir.resolve("data.json").toString());
        return ConfigUiControllerFixture.builder(properties)
                .metadataService(metadata)
                .fileService(configFiles(config))
                .levelResolver(new ConfigurationLevelResolver(context))
                .labelResolver(labelResolver)
                .effectResolver(new ConfigurationEffectResolver(context))
                .dangerResolver(new ConfigurationDangerResolver(context))
                .connectionTesters(context.getBeanProvider(BotConnectionTester.class))
                .build();
    }

    private static JSONObject field(JSONObject schema, String name) {
        JSONArray groups = schema.getJSONArray("groups");
        for (int i = 0; i < groups.size(); i++) {
            JSONArray fields = groups.getJSONObject(i).getJSONArray("fields");
            for (int j = 0; j < fields.size(); j++) {
                JSONObject item = fields.getJSONObject(j);
                if (name.equals(item.getString("name"))) {
                    return item;
                }
            }
        }
        JSONArray ungrouped = schema.getJSONArray("ungrouped");
        if (ungrouped != null) {
            for (int i = 0; i < ungrouped.size(); i++) {
                JSONObject item = ungrouped.getJSONObject(i);
                if (name.equals(item.getString("name"))) {
                    return item;
                }
            }
        }
        throw new AssertionError("schema 里没有 " + name);
    }
}
