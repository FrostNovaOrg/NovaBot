package org.frostnova.nova.report.controller;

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

/** 报告版式的写操作在操作记录里由本插件自己申报：动作名、说明照旧，主播照旧记下 */
class ReportConsoleOperationsTest {
    @TempDir Path directory;

    /** 与本插件控制器同样的路径模式；只回成功 */
    @RestController static class Endpoints {
        @PostMapping({BilibiliReportLayoutController.DEFAULT_PALETTE_PATH, BilibiliReportLayoutController.PREVIEW_PATH})
        JSONObject change(@RequestBody(required = false) JSONObject body) {
            return JSONObject.of("success", true);
        }
    }

    @DisplayName("管理员在操作记录里看不出这次配色或预览是对哪位主播做的：各写一行并保留身份与对象")
    @ParameterizedTest @CsvSource({
        "report/palettes/default,PALETTE_SAVE,保存报告默认配色", "report/preview,REPORT_PREVIEW,生成报告预览"
    })
    void recordsEachOperation(String route, String action, String description) throws Exception {
        var properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(directory.resolve("live.json").toString());
        var mvc = MockMvcBuilders.standaloneSetup(new Endpoints())
                .setControllerAdvice(new ConfigUiOperationAdvice(ConfigUiPermissions.merge(List.of(new ReportConsolePermissions()))))
                .addFilters(new ConfigUiOperationFilter(new ConfigUiOperationStore(properties),
                        List.of(new ReportConsoleOperations()))).build();
        mvc.perform(post("/config/api/" + route).requestAttr(ConfigUiAccess.ACCOUNT, ConfigUiAccount.local(Instant.EPOCH))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"bilibili\",\"uid\":123,\"type\":1,\"num\":456,\"streamerPlatform\":\"bilibili\",\"streamerUid\":124}"))
                .andExpect(status().isOk());
        List<JSONObject> rows = new ArrayList<>();
        try (var files = Files.list(directory.resolve("console-audit"))) {
            for (Path file : files.toList()) for (String line : Files.readAllLines(file)) rows.add(JSONObject.parseObject(line));
        }
        assertEquals(1, rows.size(), "一次操作只能写一行");
        JSONObject row = rows.get(0);
        assertEquals(action, row.getString("action"));
        assertEquals(description, row.getString("description"));
        assertEquals("SUCCESS", row.getString("result"));
        var target = row.getJSONObject("target");
        assertTrue(target.getJSONArray("streamers").contains(JSONObject.of("platform", "bilibili", "uid", "124")), target.toJSONString());
        assertTrue(target.getJSONArray("streamers").contains(JSONObject.of("platform", "bilibili", "uid", "123")), target.toJSONString());
        assertTrue(target.getJSONArray("channels").contains(JSONObject.of("platform", "bilibili", "type", "1", "num", "456")), target.toJSONString());
    }

    // 插件装上了，它的操作申报却没被装进运行环境：改默认配色、生成预览都记成笼统的「控制台操作」
    @Test void operationsClassLeftOutOfTheRunningApplication() {
        assertTrue(installedProviders(ReportConsoleOperations.class).contains(ReportConsoleOperations.class));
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
