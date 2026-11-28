package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider.Permission;
import org.frostnova.nova.core.plugin.console.Access;
import org.frostnova.nova.core.plugin.console.Subject;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 插件经 {@link ConfigUiPermissionProvider} 申报权限：启动时合成、核对，拦截器与请求体核查照合成后的表判 */
class ConfigUiPermissionProviderTest {
    private static final String BASE = "/config/api/sample-plugin";
    private static final ConfigUiAccount MEMBER = new ConfigUiAccount("member", ConfigUiAccount.Role.MEMBER,
            ConfigUiAccount.Status.ENABLED, "Member", null, null, null, List.of("bilibili:1"), Instant.EPOCH, null, true);
    private static final ConfigUiAccount ADMIN = ConfigUiAccount.local(Instant.EPOCH);
    private AnnotationConfigWebApplicationContext context;

    @AfterEach void close() {
        if (context != null) context.close();
    }

    // —— 一个第三方插件：自己的控制器与自己的申报 ——

    @RestController static class SampleController {
        @GetMapping(BASE + "/options") String options() { return "{}"; }
        @GetMapping(BASE + "/streamers/{platform}/{uid}/card")
        String card(@PathVariable("platform") String platform, @PathVariable("uid") long uid) { return "{}"; }
        @PostMapping(BASE + "/preview") String preview(@RequestBody(required = false) JSONObject body) { return "{}"; }
        @PostMapping(BASE + "/reset") String reset() { return "{}"; }
    }

    static class SamplePermissions implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() {
            return List.of(Permission.everyone("GET", BASE + "/options"),
                    Permission.streamer("GET", BASE + "/streamers/{platform}/{uid}/card", Subject.PATH),
                    Permission.streamer("POST", BASE + "/preview", Subject.PREVIEW));
            // reset 故意不申报
        }
    }

    @Configuration @EnableWebMvc
    @Import({ConfigUiPermissionConfiguration.class, ConfigUiApiInterceptor.class, ConfigUiMemberBodyAdvice.class})
    static class Console {
        @Bean NovaCoreProperties properties() { return new NovaCoreProperties(); }
        @Bean DataSourceServiceRegistry platforms() {
            var platforms = mock(DataSourceServiceRegistry.class);
            when(platforms.platforms()).thenReturn(List.of("bilibili"));
            return platforms;
        }
    }

    private MockMvc start(Class<?>... plugin) {
        close();
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        // 现成的单例不经自动装配：登录服务的那几个设值注入这里用不到
        context.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("auth", mock(ConfigUiAuthService.class)));
        context.register(Console.class);
        if (plugin.length > 0) context.register(plugin);
        context.refresh();
        return MockMvcBuilders.webAppContextSetup(context).build();
    }

    private ResultActions as(MockMvc mvc, ConfigUiAccount account, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request)
            throws Exception {
        if (account != null) request.requestAttr(ConfigUiAccess.ACCOUNT, account);
        return mvc.perform(request.contentType("application/json"));
    }

    /** 启动失败时，把起因链上的报错连起来，好对着断言 */
    private String startupFailure(Class<?>... plugin) {
        var failure = assertThrows(RuntimeException.class, () -> start(plugin));
        context = null;
        var messages = new ArrayList<String>();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) messages.add(cause.getMessage());
        String text = String.join(" <- ", messages);
        System.out.println("startup failure: " + text);
        return text;
    }

    // —— 申报生效 ——

    // 第三方插件申报了「成员可用」，成员却被拒：申报必须真的进了拦截器读的那张表
    @Test void memberDeniedAnEndpointThePluginOpenedToMembers() throws Exception {
        var mvc = start(SampleController.class, SamplePermissions.class);
        as(mvc, MEMBER, get(BASE + "/options")).andExpect(status().isOk());
        as(mvc, ADMIN, get(BASE + "/options")).andExpect(status().isOk());
        as(mvc, null, get(BASE + "/options")).andExpect(status().isUnauthorized());
        as(mvc, MEMBER, get(BASE + "/streamers/bilibili/1/card")).andExpect(status().isOk());
        as(mvc, MEMBER, post(BASE + "/preview").content("{\"streamerPlatform\":\"bilibili\",\"streamerUid\":1}"))
                .andExpect(status().isOk());
        as(mvc, MEMBER, post(BASE + "/preview").content("{}")).andExpect(status().isOk());
        assertEquals(new ConfigUiPermissions.Rule(Access.EVERYONE, Subject.NONE),
                context.getBean(ConfigUiPermissions.class).entries().get("GET " + BASE + "/options"));
    }

    // 按路径或请求体里的主播限制：成员碰到了别人名下的主播
    @Test void memberReachesAnotherStreamerThroughAPluginEndpoint() throws Exception {
        var mvc = start(SampleController.class, SamplePermissions.class);
        as(mvc, MEMBER, get(BASE + "/streamers/bilibili/2/card")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value(ConfigUiMemberBodyAdvice.MISSING_STREAMER));
        as(mvc, MEMBER, get(BASE + "/streamers/bilibili/bad/card")).andExpect(status().isNotFound());
        as(mvc, MEMBER, post(BASE + "/preview").content("{\"streamerPlatform\":\"bilibili\",\"streamerUid\":2}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.message").value(ConfigUiMemberBodyAdvice.MISSING_STREAMER));
        as(mvc, ADMIN, get(BASE + "/streamers/bilibili/2/card")).andExpect(status().isOk());
        as(mvc, null, get(BASE + "/streamers/bilibili/1/card")).andExpect(status().isUnauthorized());
    }

    // 插件没申报的接口：成员碰到了不该碰的
    @Test void memberReachesAPluginEndpointNobodyDeclared() throws Exception {
        var mvc = start(SampleController.class, SamplePermissions.class);
        as(mvc, MEMBER, post(BASE + "/reset")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value(ConfigUiApiInterceptor.MEMBER_DENIED));
        as(mvc, ADMIN, post(BASE + "/reset")).andExpect(status().isOk());
        // 插件拿掉申报（或整件拿掉）：它的接口一并只给管理员，核心照常启动
        var bare = start(SampleController.class);
        as(bare, MEMBER, get(BASE + "/options")).andExpect(status().isForbidden());
        assertEquals(Map.of(), context.getBean(ConfigUiPermissions.class).declarations());
        assertEquals(ConfigUiPermissions.coreEntries(), context.getBean(ConfigUiPermissions.class).entries());
    }

    // —— 合并规则 ——

    static class OpensCoreSettings implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() { return List.of(Permission.everyone("POST", "/config/api/values")); }
    }

    // 插件把核心的管理员接口改成成员可用：成员碰到了不该碰的。必须启动失败
    @Test void pluginRedeclaringACoreEndpointFailsStartup() {
        String failure = startupFailure(OpensCoreSettings.class);
        assertTrue(failure.contains(OpensCoreSettings.class.getName()), failure);
        assertTrue(failure.contains("POST /config/api/values"), failure);
        assertTrue(failure.contains("已由核心登记"), failure);
    }

    static class SampleAgain implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() {
            return List.of(Permission.admin("GET", BASE + "/options"));
        }
    }

    // 两个插件对同一个接口各说各的：判哪一条全看装配顺序。必须启动失败
    @Test void twoPluginsDeclaringTheSameEndpointFailStartup() {
        String failure = startupFailure(SampleController.class, SamplePermissions.class, SampleAgain.class);
        assertTrue(failure.contains(SamplePermissions.class.getName()), failure);
        assertTrue(failure.contains(SampleAgain.class.getName()), failure);
        assertTrue(failure.contains("GET " + BASE + "/options"), failure);
        assertTrue(failure.contains("重复申报"), failure);
    }

    static class OpensLoginState implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() { return List.of(Permission.everyone("POST", "/config/api/auth/state")); }
    }

    // 公开名单上的路径换个方法申报成 EVERYONE：未登录的人碰到了不该碰的。必须启动失败
    @Test void pluginCannotMakeAnEndpointReachableWithoutLogin() {
        String failure = startupFailure(OpensLoginState.class);
        assertTrue(failure.contains(OpensLoginState.class.getName()), failure);
        assertTrue(failure.contains("POST /config/api/auth/state"), failure);
        assertTrue(failure.contains("未登录也能访问"), failure);
    }

    static class DeclaresMissingEndpoint implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() {
            return List.of(Permission.everyone("GET", BASE + "/options"), Permission.everyone("GET", BASE + "/optoins"));
        }
    }

    // 申报写错路径：成员本该能用的被拒了，而没人知道为什么。告警点名，不拦启动
    @Test void declarationWithoutEndpointWarnsAndStillStarts() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(ConfigUiPermissionCheck.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var mvc = start(SampleController.class, DeclaresMissingEndpoint.class);
            as(mvc, MEMBER, get(BASE + "/options")).andExpect(status().isOk());
        } finally {
            logger.detachAppender(appender);
        }
        var warnings = appender.list.stream().filter(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList();
        System.out.println("startup warning: " + warnings);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains(DeclaresMissingEndpoint.class.getName()), warnings.get(0));
        assertTrue(warnings.get(0).contains("GET " + BASE + "/optoins"), warnings.get(0));
        assertTrue(warnings.get(0).contains("没有这个接口"), warnings.get(0));
    }

    @RestController static class MapBodyController {
        @PostMapping(BASE + "/lookup") String lookup(@RequestBody Map<String, Object> body) { return "{}"; }
        @PostMapping(BASE + "/optional-lookup") String optional(@RequestBody(required = false) JSONObject body) { return "{}"; }
    }

    static class DeclaresMapBody implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() {
            return List.of(Permission.streamer("POST", BASE + "/lookup", Subject.LOOKUP));
        }
    }

    static class DeclaresOptionalBody implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() {
            return List.of(Permission.streamer("POST", BASE + "/optional-lookup", Subject.SUBSCRIPTION));
        }
    }

    // 登记了按请求体里的主播限制，请求体却不是核查认得的类型：成员碰到了别人名下的主播而没人核。必须启动失败
    @Test void bodySubjectThatTheBodyCheckCannotReadFailsStartup() {
        String failure = startupFailure(MapBodyController.class, DeclaresMapBody.class);
        assertTrue(failure.contains(DeclaresMapBody.class.getName()), failure);
        assertTrue(failure.contains("POST " + BASE + "/lookup"), failure);
        assertTrue(failure.contains(MapBodyController.class.getName() + "#lookup"), failure);
        assertTrue(failure.contains("JSONObject"), failure);
        String optional = startupFailure(MapBodyController.class, DeclaresOptionalBody.class);
        assertTrue(optional.contains("POST " + BASE + "/optional-lookup"), optional);
        assertTrue(optional.contains("必填"), optional);
    }

    // —— 申报本身写错 ——

    static class StreamerWithoutSubject implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() {
            return List.of(new Permission("GET", BASE + "/options", Access.STREAMER, Subject.NONE));
        }
    }

    // STREAMER 档不带主播取法时拦截器无从核起，会放成员过去：成员碰到了不该碰的
    @Test void malformedDeclarationsAreRejected() {
        String failure = assertThrows(IllegalStateException.class,
                () -> ConfigUiPermissions.merge(List.of(new StreamerWithoutSubject()))).getMessage();
        System.out.println("malformed: " + failure);
        assertTrue(failure.contains(StreamerWithoutSubject.class.getName()), failure);
        assertTrue(failure.contains("STREAMER 档必须带主播取法"), failure);
        assertThrows(IllegalArgumentException.class, () -> new Permission("GET", BASE + "/x", Access.ADMIN, Subject.PATH));
        assertThrows(IllegalArgumentException.class, () -> Permission.streamer("GET", BASE + "/{platform}/x", Subject.PATH));
        assertThrows(IllegalArgumentException.class, () -> Permission.everyone("GET", "/api/elsewhere"));
        assertThrows(IllegalArgumentException.class, () -> Permission.everyone("get", BASE + "/options"));
        assertThrows(IllegalArgumentException.class, () -> Permission.everyone("HEAD", BASE + "/options"));
        assertThrows(IllegalStateException.class, () -> ConfigUiPermissions.merge(List.of(() -> null)));
    }
}
