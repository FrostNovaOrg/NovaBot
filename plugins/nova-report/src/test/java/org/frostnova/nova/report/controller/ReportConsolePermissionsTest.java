package org.frostnova.nova.report.controller;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.ui.ConfigUiAccess;
import org.frostnova.nova.core.config.ui.ConfigUiApiInterceptor;
import org.frostnova.nova.core.config.ui.ConfigUiMemberBodyAdvice;
import org.frostnova.nova.core.config.ui.ConfigUiPermissionCheck;
import org.frostnova.nova.core.config.ui.ConfigUiPermissions;
import org.frostnova.nova.core.plugin.console.Access;
import org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider;
import org.frostnova.nova.core.config.ui.ConfigUiPermissions.Rule;
import org.frostnova.nova.core.plugin.console.Subject;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.ConfigurationClassPostProcessor;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.util.ClassUtils;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Controller;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ValueConstants;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 报告版式的控制台接口都在本插件的申报里；管理员、成员、未登录三种人各得到该得的 */
class ReportConsolePermissionsTest {
    /** 与搬出核心之前那张表逐条相同 */
    private static final Map<String, Rule> EXPECTED = rules("""
            EVERYONE GET report/layout-options
            EVERYONE GET report/palettes
            STREAMER/PREVIEW POST report/preview
            ADMIN POST report/palettes/default
            """);
    private static final ConfigUiPermissions PERMISSIONS = ConfigUiPermissions.merge(List.of(new ReportConsolePermissions()));
    private static final ConfigUiAccount MEMBER = new ConfigUiAccount("member", ConfigUiAccount.Role.MEMBER,
            ConfigUiAccount.Status.ENABLED, "Member", null, null, null, List.of("bilibili:1"), Instant.EPOCH, null, true);
    private static final ConfigUiAccount ADMIN = ConfigUiAccount.local(Instant.EPOCH);
    private static MockMvc mvc;
    private static Map<String, List<HandlerMethod>> provided;
    private static RequestMappingHandlerMapping mapping;

    @BeforeAll static void setup() throws Exception {
        // 本插件自己的控制器：与申报类出自同一处的那几个
        String own = location(ReportConsolePermissions.class);
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        var controllers = new ArrayList<Object>();
        for (var bean : scanner.findCandidateComponents("org.frostnova.nova")) {
            Class<?> type = Class.forName(bean.getBeanClassName());
            if (location(type).equals(own)) controllers.add(mock(type));
        }
        var platforms = mock(DataSourceServiceRegistry.class);
        when(platforms.platforms()).thenReturn(List.of("bilibili"));
        mvc = MockMvcBuilders.standaloneSetup(controllers.toArray())
                .addInterceptors(new ConfigUiApiInterceptor(mock(ConfigUiAuthService.class), null, platforms, PERMISSIONS))
                .setControllerAdvice(new ConfigUiMemberBodyAdvice(platforms, PERMISSIONS)).build();
        mapping = mvc.getDispatcherServlet().getWebApplicationContext().getBean(RequestMappingHandlerMapping.class);
        provided = ConfigUiPermissionCheck.handlers(mapping.getHandlerMethods());
    }

    // 本插件加了接口却没申报：它落到只给管理员，成员本该能用的被拒了；申报的档次与原先不同也在这里报出
    @Test void endpointMissingFromThisPluginsDeclaration() {
        assertEquals(EXPECTED.keySet(), provided.keySet(), "本插件提供的 /config 接口");
        var declared = new TreeMap<String, Rule>();
        PERMISSIONS.declarations().keySet().forEach(key -> declared.put(key, PERMISSIONS.entries().get(key)));
        assertEquals(EXPECTED, declared, "本插件申报的访问档与主播取法");
        var findings = ConfigUiPermissionCheck.check(PERMISSIONS, mapping.getHandlerMethods());
        assertEquals(List.of(), findings.warnings());
        assertEquals(List.of(), findings.failures());
    }

    // 成员碰到了不该碰的：默认配色改的是整个实例，只给管理员
    @Test void memberReachesAdminOnlyEndpoint() throws Exception {
        for (String route : routes(Access.ADMIN)) {
            mvc.perform(call(route, "1", MEMBER)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message").value(ConfigUiApiInterceptor.MEMBER_DENIED));
            mvc.perform(call(route, "1", ADMIN)).andExpect(status().isOk());
            mvc.perform(call(route, "1", null)).andExpect(status().isUnauthorized());
        }
    }

    // 成员本该能用的被拒了：版式项、配色清单，以及给名下主播画预览
    @Test void memberDeniedEndpointTheyMayUse() throws Exception {
        var shared = new ArrayList<>(routes(Access.FILTERED));
        shared.addAll(routes(Access.EVERYONE));
        shared.addAll(routes(Access.STREAMER));
        assertFalse(shared.isEmpty());
        for (String route : shared) {
            mvc.perform(call(route, "1", MEMBER)).andExpect(status().isOk());
            mvc.perform(call(route, "1", ADMIN)).andExpect(status().isOk());
            mvc.perform(call(route, "1", null)).andExpect(status().isUnauthorized());
        }
        // 预览两项都不带时不针对任何主播，成员照样能画
        mvc.perform(MockMvcRequestBuilders.post("/config/api/report/preview").requestAttr(ConfigUiAccess.ACCOUNT, MEMBER)
                .contentType("application/json").content("{}")).andExpect(status().isOk());
    }

    // 成员碰到了别人名下的主播：预览里带了别人的主播，与不存在的主播一样回 404
    @Test void memberReachesAnotherStreamer() throws Exception {
        var scoped = routes(Access.STREAMER);
        assertFalse(scoped.isEmpty());
        for (String route : scoped) {
            mvc.perform(call(route, "2", MEMBER)).andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.message").value(ConfigUiMemberBodyAdvice.MISSING_STREAMER));
            mvc.perform(call(route, "bad", MEMBER)).andExpect(status().isNotFound());
            mvc.perform(call(route, "2", ADMIN)).andExpect(status().isOk());
            mvc.perform(call(route, "1", null)).andExpect(status().isUnauthorized());
        }
    }

    // 插件装上了，它的申报类却没被装进运行环境：成员该用的版式项、配色清单与报告预览全成了只给管理员
    @Test void permissionsClassLeftOutOfTheRunningApplication() throws Exception {
        assertTrue(installedProviders(ReportConsolePermissions.class).contains(ReportConsolePermissions.class));
    }

    /**
     * 照 Spring Boot 启动时的找法，只从本插件自己的自动装配起一个运行环境，列出装进来的权限申报类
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
        return Arrays.stream(registry.getBeanNamesForType(ConfigUiPermissionProvider.class, true, false))
                .<Class<?>>map(bean -> registry.getType(bean, false)).toList();
    }

    private static List<String> routes(Access access) {
        return EXPECTED.entrySet().stream().filter(entry -> entry.getValue().access() == access).map(Map.Entry::getKey).toList();
    }

    private static MockHttpServletRequestBuilder call(String route, String uid, ConfigUiAccount account) {
        String[] pair = route.split(" ", 2);
        String path = pair[1].replace("{platform}", "bilibili").replace("{uid}", uid)
                .replace("{num}", "1001").replace("{segment}", "0").replace("{memberNum}", "1001");
        var request = MockMvcRequestBuilders.request(HttpMethod.valueOf(pair[0]), path).contentType("application/json");
        if (account != null) request.requestAttr(ConfigUiAccess.ACCOUNT, account);
        for (var parameter : provided.get(route).get(0).getMethodParameters()) {
            var annotation = parameter.getParameterAnnotation(RequestParam.class);
            if (annotation == null || !annotation.required() || !annotation.defaultValue().equals(ValueConstants.DEFAULT_NONE)) continue;
            String name = annotation.name().isEmpty() ? annotation.value() : annotation.name();
            request.param(name.isEmpty() ? parameter.getParameter().getName() : name, "1");
        }
        return request.content(JSONObject.of("platform", "bilibili", "uid", uid,
                "streamerPlatform", "bilibili", "streamerUid", uid).toJSONString());
    }

    /** 每行「访问档[/主播取法] 方法 路径」，路径不以 / 开头时接在 /config/api/ 之后 */
    private static Map<String, Rule> rules(String text) {
        var result = new TreeMap<String, Rule>();
        text.lines().map(String::trim).filter(line -> !line.isEmpty()).forEach(line -> {
            String[] parts = line.split(" ", 3);
            String[] level = parts[0].split("/");
            var rule = new Rule(Access.valueOf(level[0]), level.length > 1 ? Subject.valueOf(level[1]) : Subject.NONE);
            result.put(parts[1] + " " + (parts[2].startsWith("/") ? parts[2] : "/config/api/" + parts[2]), rule);
        });
        return result;
    }

    private static String location(Class<?> type) {
        return type.getProtectionDomain().getCodeSource().getLocation().toString();
    }
}
