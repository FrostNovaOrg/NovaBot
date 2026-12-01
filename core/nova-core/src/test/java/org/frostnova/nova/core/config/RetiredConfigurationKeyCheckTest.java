package org.frostnova.nova.core.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.frostnova.nova.core.plugin.console.RetiredConfigurationKeyContributor;
import org.frostnova.nova.core.plugin.console.RetiredConfigurationKeyContributor.MovedSection;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.SimpleCommandLinePropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 已撤销配置项提醒测试
 * <p>
 * 这条提醒是撤项时唯一响的东西：老配置文件里那一行不报错、不生效，
 * 没有它，使用者会一直以为自己还配着。所以「在该响的时候响、不该响时不响」
 * 本身就得有人量——一条永远不响的告警与没写它没有区别。
 */
@DisplayName("已撤销配置项提醒")
class RetiredConfigurationKeyCheckTest {
    private static final String RETIRED_KEY = "starbot.core.command.prefix";

    private Logger logger;

    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        logger = (Logger) LoggerFactory.getLogger(RetiredConfigurationKeyCheck.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(RetiredConfigurationKeyCheck.class)
    static class StartupConfiguration {
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    @DisplayName("保留旧 Redis 设置时可正常启动，且没有 Redis 客户端或告警")
    void startsWithRetiredRedisSettings(@TempDir Path dir, CapturedOutput output) throws IOException {
        Path config = dir.resolve("application.yml");
        Files.writeString(config, """
                spring:
                  data:
                    redis:
                      host: 127.0.0.1
                      port: 6379
                      password: example-password
                      database: 2
                """);
        SpringApplication application = new SpringApplication(StartupConfiguration.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setRegisterShutdownHook(false);
        try (var context = application.run("--spring.config.location=" + config.toUri(),
                "--spring.main.banner-mode=off", "--spring.output.ansi.enabled=never")) {
            assertTrue(context.isActive());
            assertEquals("127.0.0.1", context.getEnvironment().getProperty("spring.data.redis.host"));
            assertFalse(context.containsBean("redisConnectionFactory"), "旧配置不应启用 Redis 连接工厂");
        }
        Pattern logEntryStart = Pattern.compile("(?m)(?=^\\S+ \\S+ +(?:TRACE|DEBUG|INFO|WARN|ERROR) .* --- \\[)");
        List<String> redisDiagnostics = logEntryStart.splitAsStream(output.getAll())
                .filter(entry -> entry.matches("(?s)\\S+ \\S+ +(?:WARN|ERROR) .*"))
                .filter(entry -> entry.contains("spring.data.redis"))
                .map(String::stripTrailing)
                .toList();
        assertEquals(List.of(), redisDiagnostics, "启动时旧 Redis 设置应被静默忽略");
    }

    @Test
    @DisplayName("配置文件里还留着撤销掉的键时，报一行并说清现在怎么办")
    void warnsOnceForRetiredKey() {
        new RetiredConfigurationKeyCheck(new MockEnvironment().withProperty(RETIRED_KEY, "/")).check();

        List<String> warnings = warnings();
        assertEquals(1, warnings.size(), "应当只报一行, 实际: " + warnings);
        assertTrue(warnings.get(0).contains(RETIRED_KEY), warnings.get(0));
        // 只说「已废弃」等于没说：看见的人还得去翻更新日志才知道下一步该做什么
        assertTrue(warnings.get(0).contains("@"), "得写清现在靠什么触发命令: " + warnings.get(0));
    }

    @Test
    @DisplayName("键留空（形如「prefix:」）时同样要报——空串也是「这一行还在」")
    void warnsWhenRetiredKeyIsBlank() {
        new RetiredConfigurationKeyCheck(new MockEnvironment().withProperty(RETIRED_KEY, "")).check();

        assertEquals(1, warnings().size());
    }

    @Test
    @DisplayName("配置文件里没有这些键时一个字都不说")
    void staysQuietWhenNothingRetiredIsConfigured() {
        new RetiredConfigurationKeyCheck(new MockEnvironment()).check();

        assertEquals(List.of(), warnings());
    }

    @Test
    @DisplayName("配置还写在 5.4 以前的旧根键 starbot: 下时报一行：说清新根键、整棵没被读、要手工改，不贴值")
    void warnsOnceForLegacyRootTree() {
        MockEnvironment environment = new MockEnvironment();
        environment.getPropertySources().addLast(new MapPropertySource("application.yml", Map.of(
                "starbot.adapter.onebot.senders[0].name", "legacy-sender-value",
                "starbot.core.push.quiet-start", "legacy-flag-value")));

        new RetiredConfigurationKeyCheck(environment).check();

        List<String> warnings = warnings();
        assertEquals(1, warnings.size(), "应当只报一行, 实际: " + warnings);
        String line = warnings.get(0);
        for (String part : List.of("2 项", "starbot:", "5.4", "novabot:", "没有被读取", "手工")) {
            assertTrue(line.contains(part), "缺「" + part + "」: " + line);
        }
        assertFalse(line.contains("legacy-sender-value") || line.contains("legacy-flag-value"), "不得贴出配置值: " + line);
        assertFalse(line.contains("口令"), "旧树里没有口令类设置时不提口令: " + line);
    }

    @Test
    @DisplayName("旧根键写在哪一层都认：命令行参数与排在后面的配置文件都算，两层同名只算一项")
    void countsLegacyRootAcrossEverySource() {
        MockEnvironment environment = new MockEnvironment().withProperty("novabot.core.push.quiet-start", "true");
        environment.getPropertySources().addFirst(
                new SimpleCommandLinePropertySource("--starbot.core.log.event-log=true"));
        environment.getPropertySources().addLast(new MapPropertySource("application.yml", Map.of(
                "starbot.core.log.event-log", "true",
                "starbot.bilibili.account.anonymous", "true")));

        new RetiredConfigurationKeyCheck(environment).check();

        List<String> warnings = warnings();
        assertEquals(1, warnings.size(), "应当只报一行, 实际: " + warnings);
        assertTrue(warnings.get(0).contains("2 项"), "应数到 2 项: " + warnings.get(0));
    }

    @Test
    @DisplayName("旧树里留着口令类设置时补一句改完请删掉，不贴值；只有开关时不提")
    void mentionsLeftoverSecretWithoutValue() {
        new RetiredConfigurationKeyCheck(new MockEnvironment()
                .withProperty("starbot.adapter.onebot.senders[0].token", "legacy-secret-value")).check();
        new RetiredConfigurationKeyCheck(new MockEnvironment()
                .withProperty("starbot.core.config-ui.auth.operator-token", "true")).check();

        List<String> warnings = warnings();
        assertEquals(2, warnings.size(), "两份配置应各报一行, 实际: " + warnings);
        assertTrue(warnings.get(0).contains("旧位置还留着口令类设置，改完请删掉"), warnings.get(0));
        assertFalse(warnings.get(0).contains("legacy-secret-value"), "不得贴出口令值: " + warnings.get(0));
        assertFalse(warnings.get(1).contains("口令"), "只有开关时不提口令: " + warnings.get(1));
    }

    @Test
    @DisplayName("口令键在前、开关键在后时仍补一句改完请删掉：后面的开关不能把前面认出的口令盖掉")
    void leftoverSecretSurvivesSwitchAfterIt() {
        // 两键须定序：MockEnvironment 底下是无序的 Properties，Map.of 的遍历序每次启动都可能不同，
        // 序一乱这一格就时红时绿。用 LinkedHashMap 钉成口令键在前、开关键在后
        Map<String, Object> ordered = new LinkedHashMap<>();
        ordered.put("starbot.adapter.onebot.senders[0].token", "legacy-secret-value");
        ordered.put("starbot.core.config-ui.auth.operator-token", "true");
        MockEnvironment environment = new MockEnvironment();
        environment.getPropertySources().addLast(new MapPropertySource("application.yml", ordered));

        new RetiredConfigurationKeyCheck(environment).check();

        List<String> warnings = warnings();
        assertEquals(1, warnings.size(), "应当只报一行, 实际: " + warnings);
        String line = warnings.get(0);
        assertTrue(line.contains("2 项"), "应数到 2 项: " + line);
        assertTrue(line.contains("旧位置还留着口令类设置，改完请删掉"),
                "口令键后面跟着开关键时漏了改完请删掉那一句, 前面认出的口令被后面的开关盖掉了: " + line);
        assertFalse(line.contains("legacy-secret-value"), "不得贴出口令值: " + line);
    }

    @Test
    @DisplayName("旧树里的值写成占位符（形如 ${…}）时照样数上：不抛异常，也不贴出占位符名")
    void placeholderValueNeitherThrowsNorLeaks() {
        // 值只用来认开关，读的该是配置里的原文；去解析占位符的话，没设过的占位符会让启动检查当场抛异常
        MockEnvironment environment = new MockEnvironment()
                .withProperty("starbot.adapter.onebot.senders[0].token", "${LEGACY_UNSET_PLACEHOLDER}");

        assertDoesNotThrow(() -> new RetiredConfigurationKeyCheck(environment).check(),
                "旧树里的值是没设过的占位符时不该抛异常: 认开关只看原文, 不该去解析占位符");

        List<String> warnings = warnings();
        assertEquals(1, warnings.size(), "应当只报一行, 实际: " + warnings);
        assertTrue(warnings.get(0).contains("1 项"), "写成占位符的那一项照样要数上: " + warnings.get(0));
        assertFalse(warnings.get(0).contains("LEGACY_UNSET_PLACEHOLDER"), "不得贴出占位符名: " + warnings.get(0));
    }

    @Test
    @DisplayName("阴性：只有新根键 novabot: 时一个字都不说")
    void staysQuietWithCurrentRootOnly() {
        new RetiredConfigurationKeyCheck(new MockEnvironment()
                .withProperty("novabot.adapter.onebot.senders[0].name", "bot-a")
                .withProperty("novabot.core.push.quiet-start", "true")).check();

        assertEquals(List.of(), warnings());
    }

    private record Declaration(Map<String, String> retiredKeys, List<String> retiredPrefixes,
                               List<MovedSection> movedSections) implements RetiredConfigurationKeyContributor {}

    static Stream<Arguments> duplicateDeclarations() {
        String key = "example.old";
        String prefix = "example.old.";
        return Stream.of(
                Arguments.of(key, "firstPlugin", new Declaration(Map.of(key, "停用"), List.of(), List.of())),
                Arguments.of(prefix, "firstPlugin", new Declaration(Map.of(), List.of(prefix), List.of())),
                Arguments.of(prefix, "firstPlugin", new Declaration(Map.of(), List.of(),
                        List.of(new MovedSection(prefix, "example.new.", "")))),
                Arguments.of("spring.data.redis.host", "核心", new Declaration(
                        Map.of("spring.data.redis.host", "停用"), List.of(), List.of())),
                Arguments.of("novabot.core.event-stream.", "核心", new Declaration(
                        Map.of(), List.of("novabot.core.event-stream."), List.of())));
    }

    @ParameterizedTest
    @MethodSource("duplicateDeclarations")
    void duplicateDeclarationFailsStartupAndNamesBothSources(String oldName, String firstSource,
                                                             Declaration declaration) {
        try (var context = new AnnotationConfigApplicationContext()) {
            if (!"核心".equals(firstSource)) {
                context.registerBean(firstSource, Declaration.class, () -> declaration);
            }
            context.registerBean("secondPlugin", Declaration.class, () -> declaration);
            context.register(RetiredConfigurationKeyCheck.class);

            var failure = assertThrows(BeanCreationException.class, context::refresh);
            var cause = assertInstanceOf(IllegalStateException.class, failure.getMostSpecificCause());
            for (String part : List.of(oldName, firstSource, "secondPlugin")) {
                assertTrue(cause.getMessage().contains(part), cause.getMessage());
            }
        }
    }

    @Test
    void warnsForCoreEventSettingsWithEmptyPluginDeclaration() {
        var environment = new MockEnvironment().withProperty("novabot.core.event-stream.enabled", "true");
        new RetiredConfigurationKeyCheck(environment,
                Map.of("emptyPlugin", new RetiredConfigurationKeyContributor() {})).check();

        assertEquals(List.of("配置项 novabot.core.event-stream.* 已撤销：这组设置已不再使用，可以删掉"), warnings());
    }

    @Test
    void staysQuietWithoutPluginDeclarations() {
        new RetiredConfigurationKeyCheck(new MockEnvironment()
                .withProperty("novabot.bilibili.ranking.top-n", "3")
                .withProperty("novabot.bilibili.event-stream.enabled", "true")
                .withProperty("novabot.core.alert.qq-platform", "old")
                .withProperty("novabot.core.config-ui.napcat.address", "old")).check();

        assertEquals(List.of(), warnings());
    }

    @Test
    @DisplayName("改名后残留的 novabot.core.command.prefix 同样报一行已撤销")
    void warnsForNovabotCommandPrefix() {
        new RetiredConfigurationKeyCheck(new MockEnvironment()
                .withProperty("novabot.core.command.prefix", "/")).check();

        List<String> warnings = warnings();
        assertEquals(1, warnings.size(), "应当只报一行, 实际: " + warnings);
        assertTrue(warnings.get(0).contains("novabot.core.command.prefix"), warnings.get(0));
        assertTrue(warnings.get(0).contains("已撤销"), warnings.get(0));
        assertTrue(warnings.get(0).contains("@"), "得写清现在靠什么触发命令: " + warnings.get(0));
    }

    @Test
    @DisplayName("阴性：键名带 starbot 但不以 starbot. 开头时不出声，环境变量形 STARBOT_ 也不认")
    void staysQuietWhenStarbotIsNotTheRoot() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("novabot.core.starbot.note", "x")
                .withProperty("starbot-legacy.core.push", "x")
                .withProperty("mystarbot.core.push", "x")
                .withProperty("starbot", "");
        environment.getPropertySources().addLast(new SystemEnvironmentPropertySource("systemEnvironment",
                Map.of("STARBOT_CORE_PUSH_QUIET_START", "true")));

        new RetiredConfigurationKeyCheck(environment).check();

        assertEquals(List.of(), warnings());
    }

    private List<String> warnings() {
        return appender.list.stream()
                .filter(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }
}
