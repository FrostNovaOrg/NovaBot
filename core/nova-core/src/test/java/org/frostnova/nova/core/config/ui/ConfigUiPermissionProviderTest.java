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
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

import java.nio.file.Files;
import java.nio.file.Path;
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

    // —— 只能申报自己的接口 ——

    @RestController static class OtherPluginController {
        @PostMapping(BASE + "/other/reset") String reset() { return "{}"; }
    }

    static class OpensOtherPluginsReset implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() { return List.of(Permission.everyone("POST", BASE + "/other/reset")); }
    }

    // 一个插件把另一个插件只给管理员的接口申报成人人可用：成员碰到了不该碰的。
    // 两种运行方式各走一遍：各插件各是一个 jar（发行包），各插件各是一个类目录（从目录运行）。必须启动失败
    @ParameterizedTest @ValueSource(booleans = {true, false})
    void pluginDeclaringAnotherPluginsEndpointFailsStartup(boolean jar, @TempDir Path dir) throws Exception {
        Class<?> controller = installed(dir.resolve("other-plugin"), jar, OtherPluginController.class)[0];
        Class<?> thief = installed(dir.resolve("thief-plugin"), jar, OpensOtherPluginsReset.class)[0];
        String failure = startupFailure(controller, thief);
        assertTrue(failure.contains(OpensOtherPluginsReset.class.getName()), failure);
        assertTrue(failure.contains("POST " + BASE + "/other/reset"), failure);
        assertTrue(failure.contains(OtherPluginController.class.getName() + "#reset"), failure);
        assertTrue(failure.contains(ConfigUiPermissionCheck.origin(controller)), failure);
        assertTrue(failure.contains("插件只能申报自己的接口"), failure);
        // 从目录运行时也一样：申报类在测试类目录里，接口在另一个类目录里
        String fromDirectory = startupFailure(installed(dir.resolve("other-classes"), false, OtherPluginController.class)[0],
                OpensOtherPluginsReset.class);
        assertTrue(fromDirectory.contains(OpensOtherPluginsReset.class.getName()), fromDirectory);
        assertTrue(fromDirectory.contains(OtherPluginController.class.getName() + "#reset"), fromDirectory);
    }

    // 插件在自己的 jar 里申报自己的接口，却被误判成越界：成员本该能用的接口让整个程序起不来
    @ParameterizedTest @ValueSource(booleans = {true, false})
    void pluginDeclaringItsOwnEndpointFromItsOwnPackageStarts(boolean jar, @TempDir Path dir) throws Exception {
        var mvc = start(installed(dir.resolve("sample-plugin"), jar, SampleController.class, SamplePermissions.class));
        as(mvc, MEMBER, get(BASE + "/options")).andExpect(status().isOk());
        as(mvc, MEMBER, post(BASE + "/reset")).andExpect(status().isForbidden());
    }

    /** 插件在核心表已有的路径上加处理方法：方法与路径模式相同，只多一个附加条件 */
    @RestController static class OnCoreStatus {
        @GetMapping(path = "/config/api/status", params = "plugin") String status() { return "{}"; }
    }

    @RestController static class OnCoreValues {
        @PostMapping(path = "/config/api/values", headers = "X-Plugin") String values() { return "{}"; }
    }

    // 插件的处理方法占了核心表里的路径：成员走 FILTERED 的「运行状态」那一档碰到了插件的接口，程序却照常启动。必须启动失败
    @ParameterizedTest @ValueSource(booleans = {true, false})
    void pluginHandlerOnACoreTablePathFailsStartup(boolean jar, @TempDir Path dir) throws Exception {
        String core = ConfigUiPermissionCheck.origin(ConfigUiPermissions.class);
        for (Class<?> type : List.of(OnCoreStatus.class, OnCoreValues.class)) {
            Class<?> plugin = installed(dir.resolve(type.getSimpleName()), jar, type)[0];
            String failure = startupFailure(plugin);
            String method = type == OnCoreStatus.class ? "#status" : "#values";
            String key = type == OnCoreStatus.class ? "GET /config/api/status" : "POST /config/api/values";
            assertTrue(failure.contains("核心的权限表"), failure);
            assertTrue(failure.contains("「" + key + "」"), failure);
            assertTrue(failure.contains(type.getName() + method), failure);
            assertTrue(failure.contains(ConfigUiPermissionCheck.origin(plugin)), failure);
            assertTrue(failure.contains(core), failure);
        }
        // 从目录运行时也一样：测试类目录不是核心的类目录
        String fromDirectory = startupFailure(OnCoreStatus.class);
        assertTrue(fromDirectory.contains(OnCoreStatus.class.getName() + "#status"), fromDirectory);
    }

    /** 抢了样例插件已申报的路径的控制器：方法与路径模式相同，多一个附加条件 */
    @RestController static class TakesSampleOptions {
        @GetMapping(path = BASE + "/options", params = "mine") String options() { return "{}"; }
    }

    // 别的控制器抢了插件已申报的路径：报错把责任推给了申报方，查的人去改了无辜的插件。必须指向抢路径的处理类
    @ParameterizedTest @ValueSource(booleans = {true, false})
    void controllerTakingAPluginsDeclaredPathIsNamed(boolean jar, @TempDir Path dir) throws Exception {
        Class<?>[] sample = installed(dir.resolve("sample-plugin"), jar, SampleController.class, SamplePermissions.class);
        Class<?> taker = installed(dir.resolve("taker-plugin"), jar, TakesSampleOptions.class)[0];
        String failure = startupFailure(sample[0], sample[1], taker);
        assertTrue(failure.contains("「GET " + BASE + "/options」"), failure);
        assertTrue(failure.contains(TakesSampleOptions.class.getName() + "#options"), failure);
        assertTrue(failure.contains(ConfigUiPermissionCheck.origin(taker)), failure);
        assertTrue(failure.contains("路径被占"), failure);
        assertFalse(failure.contains("申报越界"), failure);
        assertFalse(failure.contains(SampleController.class.getName() + "#options"), failure);
    }

    /**
     * 把几个类原样拷进一个独立的 jar（或类目录），用只从那里装这几个类的类加载器装进来：模拟各插件各是一个包文件
     * <p>
     * 内嵌类连同外层类一起拷、一起从那里装：JVM 要内嵌类与外层类出自同一个类加载器，才认它们是一家。
     * @return 装进来的类，与参数同序
     */
    static Class<?>[] installed(Path where, boolean jar, Class<?>... types) throws Exception {
        var copied = new java.util.LinkedHashSet<Class<?>>();
        for (Class<?> type : types) {
            for (Class<?> c = type; c != null; c = c.getEnclosingClass()) copied.add(c);
        }
        var names = new java.util.HashSet<String>();
        for (Class<?> type : copied) names.add(type.getName());
        java.net.URL url;
        if (jar) {
            Path file = Path.of(where + ".jar");
            try (var out = new java.util.jar.JarOutputStream(Files.newOutputStream(file))) {
                for (Class<?> type : copied) {
                    out.putNextEntry(new java.util.jar.JarEntry(type.getName().replace('.', '/') + ".class"));
                    out.write(bytes(type));
                    out.closeEntry();
                }
            }
            url = file.toUri().toURL();
        } else {
            for (Class<?> type : copied) {
                Path file = where.resolve(type.getName().replace('.', '/') + ".class");
                Files.createDirectories(file.getParent());
                Files.write(file, bytes(type));
            }
            url = where.toUri().toURL();
        }
        var loader = new java.net.URLClassLoader(new java.net.URL[]{url}, ConfigUiPermissionProviderTest.class.getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!names.contains(name)) return super.loadClass(name, resolve);
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    return loaded != null ? loaded : findClass(name);
                }
            }
        };
        var result = new Class<?>[types.length];
        for (int i = 0; i < types.length; i++) {
            result[i] = loader.loadClass(types[i].getName());
            assertEquals(url.toExternalForm(), result[i].getProtectionDomain().getCodeSource().getLocation().toExternalForm());
        }
        return result;
    }

    private static byte[] bytes(Class<?> type) throws java.io.IOException {
        try (var in = type.getClassLoader().getResourceAsStream(type.getName().replace('.', '/') + ".class")) {
            return in.readAllBytes();
        }
    }

    // —— 只许发到这位主播自己的通道 ——

    @RestController static class SendController {
        @PostMapping(BASE + "/streamers/{platform}/{uid}/send")
        String send(@PathVariable("platform") String platform, @PathVariable("uid") long uid,
                    @RequestParam("pushPlatform") String pushPlatform, @RequestParam("type") int type,
                    @RequestParam("num") long num) { return "{}"; }
    }

    static class SendToOwnChannelOnly implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() {
            return List.of(Permission.streamer("POST", BASE + "/streamers/{platform}/{uid}/send", Subject.PATH).toOwnChannelOnly());
        }
    }

    static class SendAnywhere implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() {
            return List.of(Permission.streamer("POST", BASE + "/streamers/{platform}/{uid}/send", Subject.PATH));
        }
    }

    private MockMvc startWithChannels(Path dir, Class<?> permissions) throws Exception {
        var mvc = start(SendController.class, permissions);
        Path datasource = dir.resolve("datasource.json");
        Files.writeString(datasource, """
                [{"platform":"bilibili","uid":1,"targets":[{"platform":"qq-onebot","type":1,"num":1001}]},
                 {"platform":"bilibili","uid":2,"targets":[{"platform":"qq-onebot","type":1,"num":2002}]}]
                """);
        context.getBean(NovaCoreProperties.class).getDatasource().setJsonPath(datasource.toString());
        return mvc;
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder send(String uid, String... query) {
        var request = post(BASE + "/streamers/bilibili/" + uid + "/send");
        for (int i = 0; i + 1 < query.length; i += 2) request.param(query[i], query[i + 1]);
        return request;
    }

    // 插件标了「只许发到这位主播自己的通道」，成员却能把东西发到别人的群里
    @Test void memberSendsToAChannelThatIsNotTheStreamers(@TempDir Path dir) throws Exception {
        var mvc = startWithChannels(dir, SendToOwnChannelOnly.class);
        assertTrue(context.getBean(ConfigUiPermissions.class).entries().get("POST " + BASE + "/streamers/{platform}/{uid}/send").ownChannelOnly());
        as(mvc, MEMBER, send("1", "pushPlatform", "qq-onebot", "type", "1", "num", "1001")).andExpect(status().isOk());
        var refused = List.of(
                send("1", "pushPlatform", "qq-onebot", "type", "1", "num", "2002"),
                send("1", "pushPlatform", "other", "type", "1", "num", "1001"),
                send("1", "pushPlatform", "qq-onebot", "type", "0", "num", "1001"),
                send("1", "pushPlatform", "qq-onebot", "type", "1"),
                send("1", "pushPlatform", "qq-onebot", "type", "x", "num", "1001"));
        for (var request : refused) {
            as(mvc, MEMBER, request).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.message").value(ConfigUiApiInterceptor.OWN_CHANNEL_ONLY));
        }
        // 主播不是本人的照旧先回「没有这位主播」，不透露通道归属；管理员不受通道限制
        as(mvc, MEMBER, send("2", "pushPlatform", "qq-onebot", "type", "1", "num", "2002")).andExpect(status().isNotFound());
        as(mvc, ADMIN, send("1", "pushPlatform", "qq-onebot", "type", "1", "num", "9999")).andExpect(status().isOk());
        // 没标的接口不核通道：标记只对申报了它的那一条起作用
        var unmarked = startWithChannels(dir, SendAnywhere.class);
        as(unmarked, MEMBER, send("1", "pushPlatform", "qq-onebot", "type", "1", "num", "2002")).andExpect(status().isOk());
    }

    static class MarksALookup implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() {
            return List.of(Permission.streamer("POST", BASE + "/preview", Subject.PREVIEW).toOwnChannelOnly());
        }
    }

    static class MarksAnAdminEndpoint implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() {
            return List.of(new Permission("POST", BASE + "/reset", Access.ADMIN, Subject.NONE, true));
        }
    }

    // 通道标记加在认不出主播的申报上：核心无从核起，成员的请求等于没人核通道。必须启动失败并说明原因
    @Test void ownChannelMarkOutsideStreamerFromPathFailsStartup() {
        for (Class<?> provider : List.of(MarksALookup.class, MarksAnAdminEndpoint.class)) {
            String failure = startupFailure(SampleController.class, provider);
            assertTrue(failure.contains(provider.getName()), failure);
            assertTrue(failure.contains("只能用在按路径取主播的 STREAMER 档上"), failure);
        }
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
