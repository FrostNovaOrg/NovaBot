package org.frostnova.nova.console.controller;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.adapter.qqbot.QqBotConfigurationGroups;
import org.frostnova.nova.adapter.qqbot.QqBotProxyProperties;
import org.frostnova.nova.adapter.qqbot.QqBotRuntimeAppliers;
import org.frostnova.nova.bilibili.config.BilibiliConfigurationGroups;
import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.ConfigUiController;
import org.frostnova.nova.core.config.ui.ConfigUiControllerFixture;
import org.frostnova.nova.core.config.ui.ConfigurationEffectResolver;
import org.frostnova.nova.core.config.ui.ConfigurationLabelResolver;
import org.frostnova.nova.core.config.ui.ConfigurationMetadataService;
import org.frostnova.nova.core.config.ui.SensitiveFields;
import org.frostnova.nova.core.plugin.console.ConfigurationGroupContributor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.frostnova.nova.core.config.ui.ConfigurationFileServiceFixture.configFiles;
import static org.junit.jupiter.api.Assertions.*;

/** QQ 官方机器人代理的五项设置在设置页上的样子、保存检查和口令遮盖。 */
class QqBotProxySettingsTest {
    private static final String PREFIX = QqBotProxyProperties.PREFIX + ".";
    private static final String PASSWORD = "example-qqbot-console-pass";
    @TempDir Path dir;

    private static AnnotationConfigApplicationContext context() {
        return new AnnotationConfigApplicationContext(NovaBilibiliProperties.class, BilibiliConfigurationGroups.class,
                QqBotProxyProperties.class, QqBotConfigurationGroups.class);
    }

    @Test
    @DisplayName("五项都在「服务」组且排在一起，中文标签、重启生效，口令按保密字段遮盖，说明写清只管开放平台的连接")
    void fieldsAreServiceSettingsAndPasswordIsMasked() throws Exception {
        try (var context = context()) {
            Path file = dir.resolve("application.yml");
            Files.writeString(file, "novabot:\n  bilibili:\n    account:\n      anonymous: true\n");
            var controller = controller(context, file);
            var group = controller.schema().getList("groups", JSONObject.class).stream()
                    .filter(g -> "svc".equals(g.getString("group"))).findFirst().orElseThrow();
            var all = group.getList("fields", JSONObject.class);
            var fields = all.stream().filter(f -> f.getString("name").startsWith(PREFIX)).toList();
            assertEquals(List.of("enabled", "host", "port", "username", "password"),
                    fields.stream().map(f -> f.getString("name").substring(PREFIX.length())).toList());
            int first = all.indexOf(fields.get(0));
            assertEquals(fields, all.subList(first, first + fields.size()), "五项应排在一起");
            assertEquals("QQ 官方机器人代理 · 启用 SOCKS5", fields.get(0).getString("label"));
            assertEquals(false, fields.get(0).get("defaultValue"));
            assertEquals("1080", fields.get(2).get("defaultValue"));
            for (var field : fields) {
                assertEquals("RESTART", field.getString("effect"));
                assertTrue(field.getString("label").startsWith("QQ 官方机器人代理 · "), field::toJSONString);
                assertEquals(field.getString("name").endsWith(".password"), field.getBooleanValue("sensitive"));
            }
            String description = fields.get(0).getString("description");
            for (String point : List.of("QQ 开放平台的连接", "发图前下载图片不经代理", "不会改为直连")) {
                assertTrue(description.contains(point), "启用项的说明缺少：" + point);
            }

            var saved = controller.save(Map.of(PREFIX + "enabled", "true", PREFIX + "host", "proxy_service",
                    PREFIX + "port", "1080", PREFIX + "username", "sample", PREFIX + "password", PASSWORD));
            assertEquals(200, saved.getStatusCode().value());
            assertTrue(saved.getBody().getBooleanValue("success"), saved.getBody()::toString);
            assertEquals(5, saved.getBody().getJSONArray("restartRequired").size());
            assertFalse(saved.getBody().toJSONString().contains(PASSWORD), "保存回包里带出了代理口令");
            var values = controller.values();
            assertFalse(values.toJSONString().contains(PASSWORD), "设置页取值回包里带出了代理口令");
            assertEquals(SensitiveFields.MASK, values.getJSONObject("values").getString(PREFIX + "password"));
            assertEquals("sample", values.getJSONObject("values").getString(PREFIX + "username"));
        }
    }

    @Test
    @DisplayName("保存时拒收不合法的主机和端口，文件不动；主机清空可以保存；用户名与口令是否成对留到启动时判断")
    void hostAndPortAreCheckedOnSave() throws Exception {
        try (var context = context()) {
            Path file = dir.resolve("application.yml");
            Files.writeString(file, """
                    novabot:
                      adapter:
                        qqbot:
                          proxy:
                            enabled: true
                            host: gateway
                    """);
            var controller = controller(context, file);
            String host = PREFIX + "host";
            String port = PREFIX + "port";
            String before = Files.readString(file);
            for (String invalid : List.of("socks5://gateway", "gateway:1080", "gateway/path", "127.1", "主机",
                    "user@gateway", " ")) {
                var response = controller.save(Map.of(host, invalid));
                assertEquals(400, response.getStatusCode().value(), "不应接受主机 " + invalid);
                assertTrue(response.getBody().getString("message").contains("域名"));
                assertEquals(before, Files.readString(file));
            }
            for (String invalid : List.of("0", "65536", "x", "1.5")) {
                var response = controller.save(Map.of(port, invalid));
                assertEquals(400, response.getStatusCode().value(), "不应接受端口 " + invalid);
                assertTrue(response.getBody().getString("message").contains("65535"));
                assertEquals(before, Files.readString(file));
            }
            for (String valid : List.of("gateway_1", "xn--fsqu00a.example", "127.0.0.1", "[::1]")) {
                var saved = controller.save(Map.of(host, valid));
                assertEquals(200, saved.getStatusCode().value(), saved.getBody()::toJSONString);
                assertEquals(List.of(host), saved.getBody().getList("restartRequired", String.class));
            }
            for (String valid : List.of("1", "65535")) {
                assertEquals(200, controller.save(Map.of(port, valid)).getStatusCode().value());
            }

            var cleared = controller.save(Map.of(host, ""));
            assertEquals(200, cleared.getStatusCode().value(), cleared.getBody()::toJSONString);
            assertEquals("", configFiles(file).read().getOrDefault(host, ""));

            var unpaired = controller.save(Map.of(PREFIX + "username", "sample"));
            assertEquals(200, unpaired.getStatusCode().value(), unpaired.getBody()::toJSONString);
        }
    }

    static ConfigUiController controller(AnnotationConfigApplicationContext context, Path file) throws Exception {
        var core = new NovaCoreProperties();
        var config = configFiles(file);
        return ConfigUiControllerFixture.builder(core)
                .metadataService(new ConfigurationMetadataService()).fileService(config)
                .effectResolver(new ConfigurationEffectResolver(context))
                .labelResolver(new ConfigurationLabelResolver(context))
                .groupContributors(context.getBeanProvider(ConfigurationGroupContributor.class))
                .runtimeApplier(ConfigUiControllerFixture.runtimeApplier(core)
                        .configFile(config).contributors(List.of(new QqBotRuntimeAppliers())).build())
                .build();
    }
}
