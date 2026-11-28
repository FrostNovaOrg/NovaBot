package org.frostnova.nova.console.controller;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.adapter.onebot.config.OneBotAdapterPluginProperties;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.ConfigUiController;
import org.frostnova.nova.core.config.ui.ConfigUiControllerFixture;
import org.frostnova.nova.core.config.ui.ConfigurationDangerResolver;
import org.frostnova.nova.core.config.ui.ConfigurationEffectResolver;
import org.frostnova.nova.core.config.ui.ConfigurationLabelResolver;
import org.frostnova.nova.core.config.ui.ConfigurationLevelResolver;
import org.frostnova.nova.core.config.ui.ConfigurationMetadataService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.frostnova.nova.core.config.ui.ConfigurationFileServiceFixture.configFiles;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** 设置页收到的 schema 必须带出真字段的候选项及显示名。 */
@DisplayName("扫码登录方式的候选写法送到设置页")
class QrLoginModeChoicesTest {
    @TempDir
    Path dir;

    @Test
    @DisplayName("扫码登录方式带出 tv、web 两项，凭据文件路径不带")
    void qrLoginModeCarriesItsChoices() throws IOException {
        try (var context = context()) {
            JSONObject schema = controller(context, new ConfigurationMetadataService()).schema();
            assertEquals(List.of("tv", "web"), field(schema,
                    "novabot.bilibili.account.qr-code-login-mode").getJSONArray("choices").toJavaList(String.class));
            assertNull(field(schema, "novabot.bilibili.account.cookie-path").get("choices"));
        }
    }

    @Test
    @DisplayName("告警目标显示群和好友，取值仍为 1 和 0")
    void alertTypeCarriesValuesAndLabels() throws IOException {
        try (var context = context()) {
            JSONObject item = field(controller(context, new ConfigurationMetadataService()).schema(),
                    "novabot.adapter.onebot.alert.type");
            assertEquals(List.of("1", "0"), item.getJSONArray("choices").toJavaList(String.class));
            assertEquals(JSONObject.of("1", "群", "0", "好友"), item.getJSONObject("choiceLabels"));
            assertNull(item.get("unit"));
            assertFalse(item.getString("description").contains("不要填 2"));
        }
    }

    @Test
    @DisplayName("版本号、端口、数据库编号与收件号码没有计量单位")
    void identifiersHaveNoUnit() throws IOException {
        try (var context = context()) {
            JSONObject schema = controller(context, new ConfigurationMetadataService()).schema();
            for (String name : List.of("novabot.core.config-ui.agreement.accepted-version",
                    "spring.mail.port", "server.port",
                    "novabot.adapter.onebot.alert.num")) {
                JSONObject item = field(schema, name);
                assertNull(item.get("unit"), name);
                assertFalse(item.getString("description").contains("单位："), name);
            }
        }
    }

    private static AnnotationConfigApplicationContext context() {
        var context = new AnnotationConfigApplicationContext();
        context.register(NovaCoreProperties.class, NovaBilibiliProperties.class, OneBotAdapterPluginProperties.class);
        context.refresh();
        return context;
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
