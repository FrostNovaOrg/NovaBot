package org.frostnova.nova.console.controller;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.adapter.onebot.extension.napcat.config.NapcatHttpAdapterRegistrar;
import org.frostnova.nova.adapter.onebot.extension.napcat.http.NapcatHttpAdapter;
import org.frostnova.nova.adapter.onebot.model.OneBotSender;
import org.frostnova.nova.bilibili.config.BilibiliConfigurationGroups;
import org.frostnova.nova.bilibili.config.BilibiliNetworkClients;
import org.frostnova.nova.bilibili.config.BilibiliRuntimeAppliers;
import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.core.alert.WebhookAlertChannel;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.NovaCoreThreadPoolConfig;
import org.frostnova.nova.core.config.RestTemplateConfig;
import org.frostnova.nova.core.config.ui.ConfigUiController;
import org.frostnova.nova.core.config.ui.ConfigUiControllerFixture;
import org.frostnova.nova.core.config.ui.ConfigurationEffectResolver;
import org.frostnova.nova.core.config.ui.ConfigurationLabelResolver;
import org.frostnova.nova.core.config.ui.ConfigurationMetadataService;
import org.frostnova.nova.core.config.ui.SensitiveFields;
import org.frostnova.nova.core.plugin.console.ConfigurationGroupContributor;
import org.frostnova.nova.core.util.HttpUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.ConfigurationPropertiesBindingPostProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.frostnova.nova.core.config.ui.ConfigurationFileServiceFixture.configFiles;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class BilibiliProxySettingsTest {
    private static final String PREFIX = "novabot.bilibili.network.proxy.";
    @TempDir Path dir;

    @Test
    @DisplayName("五个设置都在服务组，保存后提示重启，回包不暴露代理口令")
    void fieldsAndValuesProtectPassword() throws Exception {
        try (var context = new AnnotationConfigApplicationContext(NovaBilibiliProperties.class, BilibiliConfigurationGroups.class)) {
            Path file = dir.resolve("application.yml");
            Files.writeString(file, "novabot:\n  bilibili:\n    account:\n      anonymous: true\n");
            var controller = controller(context, file);
            var schema = controller.schema();
            var group = schema.getList("groups", JSONObject.class).stream()
                    .filter(g -> "svc".equals(g.getString("group"))).findFirst().orElseThrow();
            var fields = group.getList("fields", JSONObject.class).stream()
                    .filter(f -> f.getString("name").startsWith(PREFIX)).toList();
            assertEquals(List.of("enabled", "host", "port", "username", "password"),
                    fields.stream().map(f -> f.getString("name").substring(PREFIX.length())).toList());
            assertEquals(false, fields.get(0).get("defaultValue"));
            for (var field : fields) {
                assertEquals("RESTART", field.getString("effect"));
                assertTrue(field.getString("label").contains("代理"));
                assertEquals(field.getString("name").endsWith(".password"), field.getBooleanValue("sensitive"));
            }
            var password = "example-console-pass";
            var saved = controller.save(Map.of(PREFIX + "enabled", "true", PREFIX + "host", "proxy_service",
                    PREFIX + "port", "1080", PREFIX + "username", "sample", PREFIX + "password", password));
            assertEquals(200, saved.getStatusCode().value());
            assertTrue(saved.getBody().getBooleanValue("success"), saved.getBody()::toString);
            assertEquals(5, saved.getBody().getJSONArray("restartRequired").size());
            assertFalse(saved.getBody().toJSONString().contains(password));
            var values = controller.values();
            assertFalse(values.toJSONString().contains(password));
            assertEquals(SensitiveFields.MASK, values.getJSONObject("values").getString(PREFIX + "password"));

            String before = Files.readString(file);
            for (var bad : List.of(Map.of(PREFIX + "port", "65536"), Map.of(PREFIX + "host", "user@host"))) {
                var response = controller.save(bad);
                assertEquals(400, response.getStatusCode().value());
                String message = response.getBody().getString("message");
                assertTrue(message.contains(bad.containsKey(PREFIX + "port") ? "65535" : "域名"));
                assertEquals(before, Files.readString(file));
            }
        }
    }

    @Test
    @DisplayName("设置页允许清空已填写的代理主机，保存后文件里的主机也为空")
    void clearsPreviouslySavedProxyHost() throws Exception {
        try (var context = new AnnotationConfigApplicationContext(NovaBilibiliProperties.class, BilibiliConfigurationGroups.class)) {
            Path file = dir.resolve("application.yml");
            Files.writeString(file, """
                    novabot:
                      bilibili:
                        network:
                          proxy:
                            enabled: true
                            host: gateway
                    """);
            String host = PREFIX + "host";
            var saved = controller(context, file).save(Map.of(host, ""));
            assertEquals(200, saved.getStatusCode().value(), saved.getBody()::toJSONString);
            assertTrue(saved.getBody().getBooleanValue("success"));
            assertEquals(List.of(host), saved.getBody().getList("restartRequired", String.class));
            var stored = configFiles(file).read();
            assertEquals("", stored.getOrDefault(host, ""));
            assertEquals("true", stored.get(PREFIX + "enabled"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"1080", "bad-port"})
    @DisplayName("绑定有效或损坏的 B 站代理配置后仍能启动，NapCat 和 Webhook 使用唯一的全局客户端")
    void napcatAndWebhookKeepGlobalClient(String port) {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("settings", Map.of(
                    PREFIX + "enabled", "true", PREFIX + "host", "gateway", PREFIX + "port", port)));
            ConfigurationPropertiesBindingPostProcessor.register(context);
            context.register(NovaCoreProperties.class, NovaCoreThreadPoolConfig.class, RestTemplateConfig.class,
                    HttpUtil.class, NovaBilibiliProperties.class, BilibiliNetworkClients.class,
                    NapcatHttpAdapterRegistrar.class, WebhookAlertChannel.class);
            context.refresh();
            var network = context.getBean(BilibiliNetworkClients.class);
            assertEquals(1, context.getBeansOfType(HttpUtil.class).size());
            assertEquals(1, context.getBeansOfType(RestTemplate.class).size());
            if (port.equals("1080")) {
                assertNotSame(context.getBean(HttpUtil.class), network.http());
            } else {
                assertNotNull(network.configurationProblem());
            }
            var server = MockRestServiceServer.bindTo(context.getBean(RestTemplate.class)).build();
            server.expect(requestTo("http://napcat.example:3000/get_group_at_all_remain"))
                    .andRespond(withSuccess("{\"retcode\":0,\"data\":{}}", null));
            server.expect(requestTo("https://notify.example/hook")).andRespond(withSuccess());
            var sender = new OneBotSender();
            sender.setOneBotAddress("napcat.example");
            sender.setOneBotHttpPort(3000);
            context.getBean(NapcatHttpAdapter.class).getGroupAtAllRemain(sender, new JSONObject());
            context.getBean(NovaCoreProperties.class).getAlert().setWebhookUrl("https://notify.example/hook");
            context.getBean(WebhookAlertChannel.class).send("测试", "测试");
            server.verify();
        }
    }

    static ConfigUiController controller(AnnotationConfigApplicationContext context, Path file) throws Exception {
        var core = new NovaCoreProperties();
        var config = configFiles(file);
        var appliers = new BilibiliRuntimeAppliers(context.getBean(NovaBilibiliProperties.class));
        return ConfigUiControllerFixture.builder(core)
                .metadataService(new ConfigurationMetadataService()).fileService(config)
                .effectResolver(new ConfigurationEffectResolver(context))
                .labelResolver(new ConfigurationLabelResolver(context))
                .groupContributors(context.getBeanProvider(ConfigurationGroupContributor.class))
                .runtimeApplier(ConfigUiControllerFixture.runtimeApplier(core)
                        .configFile(config).contributors(List.of(appliers)).build())
                .build();
    }
}
