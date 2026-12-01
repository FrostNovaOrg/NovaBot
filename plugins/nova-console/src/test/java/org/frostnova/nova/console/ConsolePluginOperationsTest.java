package org.frostnova.nova.console;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.ConfigUiAccess;
import org.frostnova.nova.core.config.ui.ConfigUiOperationAdvice;
import org.frostnova.nova.core.config.ui.ConfigUiOperationFilter;
import org.frostnova.nova.core.config.ui.ConfigUiOperationStore;
import org.frostnova.nova.core.config.ui.ConfigUiPermissions;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.ConfigurationClassPostProcessor;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.ClassUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 本插件的写操作在操作记录里由本插件自己申报：动作名、说明照旧，主播与通道照旧记下 */
class ConsolePluginOperationsTest {
    @TempDir Path directory;

    /**
     * 与本插件控制器同样的路径模式，只回成功。依附测试实例，让插件的组件扫描跳过它。
     */
    @RestController
    private class Endpoints {
        @PostMapping({"/config/api/push/toggle", "/config/api/templates", "/config/api/state/command",
                "/config/api/state/commands", "/config/api/state/revenue", "/config/api/state/quiet",
                "/config/api/state/subscription", "/config/api/state/binding",
                "/config/api/streamers/{platform}/{uid}/assistant/ask", "/config/api/streamer/lookup",
                "/config/api/weekly-report/{platform}/{uid}/trial", "/config/api/weekly-report/{platform}/{uid}/preview",
                "/config/api/live-report/{platform}/{uid}/send-latest"})
        JSONObject change(@RequestBody(required = false) JSONObject body) {
            return JSONObject.of("success", true, "token", "secret-response-value");
        }
    }

    // 搬出核心之前，这些路由在核心的目录里；搬过来之后动作名、说明与记下的主播和通道都不能变
    @DisplayName("管理员在操作记录里看不出这次操作是对哪位主播、哪个通道做的：每类操作各写一行并保留身份与对象")
    @ParameterizedTest @CsvSource({
        "push/toggle,PUSH_TOGGLE,暂停或恢复全局推送", "templates,TEMPLATE_SAVE,保存默认模板",
        "state/command,COMMAND_SAVE,调整通道命令", "state/commands,COMMANDS_SAVE,批量调整通道命令",
        "state/revenue,REVENUE_SAVE,调整通道金额可见性", "state/quiet,QUIET_SAVE,调整通道静音时段",
        "state/subscription,SUBSCRIPTION_REMOVE,移除或清空订阅", "state/binding,BINDING_SAVE,调整通道主播绑定",
        "streamers/bilibili/123/assistant/ask,ASSISTANT_ASK,使用主播智能助手", "streamer/lookup,STREAMER_LOOKUP,查询主播",
        "weekly-report/bilibili/123/trial,WEEKLY_REPORT_SEND,发送运营周报",
        "weekly-report/bilibili/123/preview,WEEKLY_REPORT_PREVIEW,生成运营周报预览",
        "live-report/bilibili/123/send-latest,LIVE_REPORT_SEND,发送直播报告"
    })
    void recordsEachOperation(String route, String action, String description) throws Exception {
        JSONObject row = record(route, "{\"platform\":\"bilibili\",\"uid\":123,\"type\":1,\"num\":456}");
        assertEquals(action, row.getString("action"));
        assertEquals(description, row.getString("description"));
        assertEquals("local-admin", row.getJSONObject("actor").getString("id"));
        assertEquals("SUCCESS", row.getString("result"));
        assertFalse(row.containsKey("reason"));
        var target = row.getJSONObject("target");
        assertTrue(target.getJSONArray("streamers").contains(JSONObject.of("platform", "bilibili", "uid", "123")), target.toJSONString());
        assertTrue(target.getJSONArray("channels").contains(JSONObject.of("platform", "bilibili", "type", "1", "num", "456")), target.toJSONString());
        assertFalse(row.toJSONString().contains("secret-response-value"));
    }

    @Test @DisplayName("保存默认模板后，操作记录里看不出保存的是哪个模板：请求体里的模板类名记作操作对象")
    void templateSaveRecordsWhichTemplate() throws Exception {
        JSONObject row = record("templates", "{\"className\":\"org.example.LiveHandler\",\"params\":{\"title\":\"开播了\"}}");
        assertEquals("TEMPLATE_SAVE", row.getString("action"));
        assertEquals("org.example.LiveHandler", row.getJSONObject("target").getString("template"), row.toJSONString());
        assertFalse(row.toJSONString().contains("开播了"), "模板正文不进操作记录");
    }

    /** 以本机管理员发一次请求，取操作记录里这次写下的那一行 */
    private JSONObject record(String route, String body) throws Exception {
        var properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(directory.resolve("live.json").toString());
        var permissions = ConfigUiPermissions.merge(List.of(new ConsolePluginPermissions()));
        var mvc = MockMvcBuilders.standaloneSetup(new Endpoints())
                .setControllerAdvice(new ConfigUiOperationAdvice(permissions))
                .addFilters(new ConfigUiOperationFilter(new ConfigUiOperationStore(properties),
                        List.of(new ConsolePluginOperations()))).build();
        mvc.perform(post("/config/api/" + route).requestAttr(ConfigUiAccess.ACCOUNT, ConfigUiAccount.local(Instant.EPOCH))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        List<JSONObject> rows = new ArrayList<>();
        try (var files = Files.list(directory.resolve("console-audit"))) {
            for (Path file : files.toList()) for (String line : Files.readAllLines(file)) rows.add(JSONObject.parseObject(line));
        }
        assertEquals(1, rows.size(), "一次操作只能写一行");
        return rows.get(0);
    }

    // 插件装上了，它的操作申报却没被装进运行环境：推送开关、通道命令、订阅、周报试发全记成笼统的「控制台操作」
    @Test void operationsClassLeftOutOfTheRunningApplication() {
        assertTrue(installedProviders(ConsolePluginOperations.class).contains(ConsolePluginOperations.class));
    }

    /**
     * 照 Spring Boot 启动时的找法，只从本插件自己的自动装配起一个运行环境，列出装进来的操作申报类
     * <p>
     * 只走启动时登记组件的那一步（自动装配类上的组件扫描与条件），不建出任何组件：建它们要整台程序的依赖，这里只问装进了哪些。
     */
    private static List<Class<?>> installedProviders(Class<?> own) {
        var registry = new DefaultListableBeanFactory();
        var reader = new AnnotatedBeanDefinitionReader(registry);
        int registered = 0;
        for (String name : ImportCandidates.load(AutoConfiguration.class, own.getClassLoader())) {
            if (!name.startsWith("org.frostnova.")) continue;
            Class<?> type = ClassUtils.resolveClassName(name, own.getClassLoader());
            if (!location(type).equals(location(own))) continue;
            reader.register(type);
            registered++;
        }
        assertTrue(registered > 0, "类路径上的自动装配清单里没有本插件的");
        var configuration = new ConfigurationClassPostProcessor();
        configuration.setEnvironment(new StandardEnvironment());
        configuration.setBeanClassLoader(own.getClassLoader());
        configuration.postProcessBeanDefinitionRegistry(registry);
        return Arrays.stream(registry.getBeanNamesForType(ConfigUiOperationProvider.class, true, false))
                .<Class<?>>map(bean -> registry.getType(bean, false)).toList();
    }

    private static String location(Class<?> type) {
        return type.getProtectionDomain().getCodeSource().getLocation().toString();
    }
}
