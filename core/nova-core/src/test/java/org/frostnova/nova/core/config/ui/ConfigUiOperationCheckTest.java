package org.frostnova.nova.core.config.ui;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.fastjson2.JSONObject;
import jakarta.servlet.Filter;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider;
import org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider.Operation;
import org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider;
import org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider.Permission;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.frostnova.nova.core.config.ui.ConfigUiPermissionProviderTest.installed;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 启动时核对操作记录的条目：插件只能给自己的接口申报操作，核心的目录只登记核心自己的接口 */
class ConfigUiOperationCheckTest {
    private static final String BASE = "/config/api/sample-ops";
    @TempDir Path directory;
    private AnnotationConfigWebApplicationContext context;

    @AfterEach void close() {
        if (context != null) context.close();
        context = null;
    }

    /** 只装操作记录这一道核对；要权限核对一起跑的，把 {@link ConfigUiPermissionConfiguration} 当插件一起传进来 */
    @Configuration @EnableWebMvc
    @Import({ConfigUiOperationConfiguration.class, ConfigUiOperationStore.class})
    static class Console { }

    private MockMvc start(Class<?>... plugin) {
        close();
        var properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(directory.resolve("live.json").toString());
        context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("properties", properties));
        context.register(Console.class);
        if (plugin.length > 0) context.register(plugin);
        context.refresh();
        var builder = MockMvcBuilders.webAppContextSetup(context);
        context.getBeansOfType(FilterRegistrationBean.class).values().stream()
                .sorted(Comparator.comparingInt(FilterRegistrationBean::getOrder))
                .forEach(bean -> builder.addFilters((Filter) bean.getFilter()));
        return builder.build();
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

    // —— 一个第三方插件：自己的控制器、自己的权限与操作申报 ——

    @RestController static class SampleController {
        @PostMapping({BASE + "/reset", BASE + "/streamers/{platform}/{uid}/send"})
        JSONObject change(@RequestBody(required = false) JSONObject body) { return JSONObject.of("success", true); }
    }

    static class SampleOperations implements ConfigUiOperationProvider {
        @Override public List<Operation> operations() {
            try {
                // 照旧接口编译的插件调用的是四个参数的构造器：反射去找它，没了就红在这里，而不是红在编译上
                var legacy = Operation.class.getConstructor(String.class, String.class, String.class, String.class)
                        .newInstance("POST", "sample-ops/reset", "SAMPLE_RESET", "重置样例");
                return List.of(legacy, new Operation("POST", "sample-ops/streamers/{platform}/{uid}/send", "SAMPLE_SEND",
                        "试发一条样例").withTarget());
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static class SamplePermissions implements ConfigUiPermissionProvider {
        @Override public List<Permission> permissions() {
            return List.of(Permission.admin("POST", BASE + "/reset"), Permission.admin("POST", BASE + "/streamers/{platform}/{uid}/send"));
        }
    }

    private List<JSONObject> rows() throws Exception {
        List<JSONObject> rows = new ArrayList<>();
        try (var files = Files.list(directory.resolve("console-audit"))) {
            for (Path file : files.toList()) for (String line : Files.readAllLines(file)) rows.add(JSONObject.parseObject(line));
        }
        return rows;
    }

    // 只管自己接口的第三方插件被新核对误判，整个程序起不来；起来了，申报也照常记下（旧写法只记动作，新写法记对象）。
    // 各插件各是一个 jar（发行包）、各是一个类目录（从目录运行）两种方式各走一遍
    @ParameterizedTest @ValueSource(booleans = {true, false})
    void pluginDeclaringItsOwnOperationsStarts(boolean jar, @TempDir Path dir) throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(ConfigUiOperationCheck.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        Level level = logger.getLevel();
        logger.setLevel(Level.INFO);
        MockMvc mvc;
        try {
            var plugin = installed(dir.resolve("sample-plugin"), jar, SampleController.class, SampleOperations.class,
                    SamplePermissions.class);
            mvc = start(ConfigUiPermissionConfiguration.class, plugin[0], plugin[1], plugin[2]);
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(level);
        }
        assertEquals(List.of(), appender.list.stream().filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList());
        var summary = appender.list.stream().map(ILoggingEvent::getFormattedMessage).filter(text -> text.startsWith("控制台操作记录"))
                .toList();
        System.out.println("operation check: " + summary);
        assertEquals(List.of("控制台操作记录：核心目录 " + ConfigUiOperationCatalog.coreEntries().size() + " 条，插件申报 2 条"), summary);
        for (String path : List.of(BASE + "/reset", BASE + "/streamers/bilibili/123/send")) {
            mvc.perform(post(path).requestAttr(ConfigUiAccess.ACCOUNT, ConfigUiAccount.local(Instant.EPOCH))
                    .contentType(MediaType.APPLICATION_JSON).content("{\"platform\":\"bilibili\",\"uid\":123}")).andExpect(status().isOk());
        }
        var rows = rows();
        assertEquals(List.of("SAMPLE_RESET", "SAMPLE_SEND"), rows.stream().map(row -> row.getString("action")).toList());
        assertEquals(new JSONObject(), rows.get(0).getJSONObject("target"));
        assertTrue(rows.get(1).getJSONObject("target").getJSONArray("streamers")
                .contains(JSONObject.of("platform", "bilibili", "uid", "123")), rows.get(1).toJSONString());
    }

    // —— 申报到别人的接口上 ——

    static class RecordsCoreSettings implements ConfigUiOperationProvider {
        @Override public List<Operation> operations() {
            return List.of(new Operation("POST", "values", "PLUGIN_SETTINGS", "插件记下的设置保存"));
        }
    }

    // 插件申报了与核心同「方法 + 路由」的操作，把核心那条的记录方式盖成只记动作，程序却照常启动。必须启动失败
    @Test void pluginOperationOnACoreRouteFailsStartup() {
        String failure = startupFailure(RecordsCoreSettings.class);
        assertTrue(failure.contains(RecordsCoreSettings.class.getName()), failure);
        assertTrue(failure.contains("「POST /config/api/values」"), failure);
        assertTrue(failure.contains("核心的操作目录"), failure);
    }

    @RestController static class OtherPluginController {
        @PostMapping(BASE + "/other/reset") String reset() { return "{}"; }
    }

    static class RecordsOtherPluginsReset implements ConfigUiOperationProvider {
        @Override public List<Operation> operations() {
            return List.of(new Operation("POST", "sample-ops/other/reset", "THIEF_RESET", "别人的重置"));
        }
    }

    // 一个插件给另一个插件的接口申报操作，把那个插件的记录方式盖掉，程序却照常启动。必须启动失败
    @ParameterizedTest @ValueSource(booleans = {true, false})
    void pluginOperationOnAnotherPluginsEndpointFailsStartup(boolean jar, @TempDir Path dir) throws Exception {
        Class<?> controller = installed(dir.resolve("other-plugin"), jar, OtherPluginController.class)[0];
        Class<?> thief = installed(dir.resolve("thief-plugin"), jar, RecordsOtherPluginsReset.class)[0];
        String failure = startupFailure(controller, thief);
        assertTrue(failure.contains(RecordsOtherPluginsReset.class.getName()), failure);
        assertTrue(failure.contains("「POST " + BASE + "/other/reset」"), failure);
        assertTrue(failure.contains(OtherPluginController.class.getName() + "#reset"), failure);
        assertTrue(failure.contains(ConfigUiPermissionCheck.origin(controller)), failure);
        assertTrue(failure.contains(ConfigUiPermissionCheck.origin(thief)), failure);
        assertTrue(failure.contains("插件只能申报自己的接口"), failure);
    }

    static class RecordsSampleResetToo implements ConfigUiOperationProvider {
        @Override public List<Operation> operations() {
            return List.of(new Operation("POST", "sample-ops/reset", "OTHER_RESET", "另一处记下的重置").withTarget());
        }
    }

    static class RecordsResetTwice implements ConfigUiOperationProvider {
        @Override public List<Operation> operations() {
            return List.of(new Operation("POST", "sample-ops/reset", "SAMPLE_RESET", "重置样例"),
                    new Operation("POST", "sample-ops/reset", "SAMPLE_RESET_AGAIN", "再重置样例").withTarget());
        }
    }

    // 两处申报了同一条操作、或同一处写了两遍：记成哪一条全看装配顺序。必须启动失败
    @Test void sameOperationDeclaredTwiceFailsStartup() {
        String failure = startupFailure(SampleController.class, SampleOperations.class, RecordsSampleResetToo.class);
        assertTrue(failure.contains(SampleOperations.class.getName()), failure);
        assertTrue(failure.contains(RecordsSampleResetToo.class.getName()), failure);
        assertTrue(failure.contains("「POST " + BASE + "/reset」"), failure);
        assertTrue(failure.contains("重复申报"), failure);
        String twice = startupFailure(SampleController.class, RecordsResetTwice.class);
        assertTrue(twice.contains(RecordsResetTwice.class.getName() + " 里申报了两次"), twice);
        assertTrue(twice.contains("「POST " + BASE + "/reset」"), twice);
    }

    // —— 核心的目录只登记核心自己的接口 ——

    @RestController static class TemplatesController {
        @PostMapping("/config/api/templates") String save(@RequestBody(required = false) JSONObject body) { return "{}"; }
    }

    @RestController static class OnCoreVersionSkip {
        @PostMapping(path = "/config/api/version/skip", params = "plugin") String skip() { return "{}"; }
    }

    // 核心又替插件写了操作记录条目（把搬走的「保存默认模板」写回核心的目录），没人发现。必须核出来
    @Test void coreCatalogEntryForAPluginEndpointFails() {
        var mapping = MockMvcBuilders.standaloneSetup(new TemplatesController()).build().getDispatcherServlet()
                .getWebApplicationContext().getBean(org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping.class);
        var core = new ArrayList<>(ConfigUiOperationCatalog.coreEntries());
        core.add(ConfigUiOperationCatalog.entry(new Operation("POST", "templates", "TEMPLATE_SAVE", "保存默认模板").withTarget()));
        var findings = ConfigUiOperationCheck.check(core, List.of(), mapping.getHandlerMethods());
        System.out.println("core catalog: " + findings);
        assertEquals(1, findings.failures().size(), findings.toString());
        String failure = findings.failures().get(0);
        assertTrue(failure.contains("核心的操作目录"), failure);
        assertTrue(failure.contains("「POST /config/api/templates」"), failure);
        assertTrue(failure.contains(TemplatesController.class.getName() + "#save"), failure);
        assertTrue(failure.contains(ConfigUiPermissionCheck.origin(TemplatesController.class)), failure);
        assertTrue(failure.contains(ConfigUiPermissionCheck.origin(ConfigUiPermissions.class)), failure);
        // 照现在的目录：一条也不是插件的接口
        assertEquals(List.of(), ConfigUiOperationCheck.check(List.of(), mapping.getHandlerMethods()).failures());
    }

    // 插件的处理方法落在核心目录里的路由上，操作记录照核心那条记，程序却照常启动。必须启动失败
    @Test void pluginHandlerOnACoreOperationRouteFailsStartup() {
        String failure = startupFailure(OnCoreVersionSkip.class);
        assertTrue(failure.contains("核心的操作目录"), failure);
        assertTrue(failure.contains("「POST /config/api/version/skip」"), failure);
        assertTrue(failure.contains(OnCoreVersionSkip.class.getName() + "#skip"), failure);
    }

    // —— 申报写错 ——

    static class RecordsMissingEndpoint implements ConfigUiOperationProvider {
        @Override public List<Operation> operations() {
            return List.of(new Operation("POST", "sample-ops/rest", "SAMPLE_RESET", "重置样例"));
        }
    }

    // 申报写错路由：这条核不了归属。告警点名，不拦启动
    @Test void operationWithoutEndpointWarnsAndStillStarts() {
        var logger = (Logger) LoggerFactory.getLogger(ConfigUiOperationCheck.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            start(SampleController.class, RecordsMissingEndpoint.class);
        } finally {
            logger.detachAppender(appender);
        }
        var warnings = appender.list.stream().filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList();
        System.out.println("startup warning: " + warnings);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains(RecordsMissingEndpoint.class.getName()), warnings.get(0));
        assertTrue(warnings.get(0).contains("「POST " + BASE + "/rest」"), warnings.get(0));
        assertTrue(warnings.get(0).contains("找不到"), warnings.get(0));
    }
}
