package org.frostnova.nova.adapter.onebot.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.frostnova.nova.core.config.RetiredConfigurationKeyCheck;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OneBotRetiredSettingsTest {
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

    @Test
    @DisplayName("两节写在 5.3 挪位前的旧位置时各报一行，说清这一节没被读、该挪到哪，不贴值")
    void warnsOnceForEachMovedSection() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("novabot.core.alert.qq-platform", "moved-alert-value")
                .withProperty("novabot.core.config-ui.napcat.address", "moved-napcat-value");

        check(environment);

        List<String> warnings = warnings();
        assertEquals(2, warnings.size(), "两节应各报一行, 实际: " + warnings);
        assertTrue(warnings.stream().anyMatch(line -> line.contains("novabot.adapter.onebot.alert")),
                "告警那行要写清挪到 novabot.adapter.onebot.alert: " + warnings);
        assertTrue(warnings.stream().anyMatch(line -> line.contains("novabot.adapter.onebot.napcat")),
                "NapCat 那行要写清挪到 novabot.adapter.onebot.napcat: " + warnings);
        for (String line : warnings) {
            assertTrue(line.contains("没有被读取"), "要说清这一节没被读取: " + line);
            assertFalse(line.contains("moved-alert-value") || line.contains("moved-napcat-value"),
                    "不得贴出配置值: " + line);
        }
    }

    @Test
    @DisplayName("挪位节里留着口令类设置时补一句改完请删掉，不贴值")
    void movedSectionWithSecretMentionsLeftoverSecret() {
        check(new MockEnvironment()
                .withProperty("novabot.core.config-ui.napcat.token", "moved-secret-value"));

        List<String> warnings = warnings();
        assertEquals(1, warnings.size(), "应当只报一行, 实际: " + warnings);
        assertTrue(warnings.get(0).contains("novabot.adapter.onebot.napcat"), warnings.get(0));
        assertTrue(warnings.get(0).contains("旧位置还留着口令类设置，改完请删掉"), warnings.get(0));
        assertFalse(warnings.get(0).contains("moved-secret-value"), "不得贴出口令值: " + warnings.get(0));
    }

    @Test
    @DisplayName("阴性：同样两节的键写在挪位后的新位置时不出声")
    void staysQuietWhenMovedSectionsAreAtNewPosition() {
        check(new MockEnvironment()
                .withProperty("novabot.adapter.onebot.alert.platform", "new-alert-value")
                .withProperty("novabot.adapter.onebot.napcat.address", "new-napcat-value"));

        assertEquals(List.of(), warnings());
    }

    private void check(MockEnvironment environment) {
        new RetiredConfigurationKeyCheck(environment,
                Map.of("oneBotRetiredConfigurationKeys", new OneBotRetiredConfigurationKeys())).check();
    }

    private List<String> warnings() {
        return appender.list.stream()
                .filter(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }
}
