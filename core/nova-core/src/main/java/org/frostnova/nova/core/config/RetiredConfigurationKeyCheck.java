package org.frostnova.nova.core.config;

import lombok.extern.slf4j.Slf4j;
import org.frostnova.nova.core.config.ui.SensitiveFields;
import org.frostnova.nova.core.plugin.console.RetiredConfigurationKeyContributor;
import org.frostnova.nova.core.plugin.console.RetiredConfigurationKeyContributor.MovedSection;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 登记已撤销的配置项，按需在启动时提醒。
 *
 * <h2>为什么要专门说一声</h2>
 * 撤掉一个配置项之后，老配置文件里的那一行不会报错：Spring 默认忽略绑不上的键，
 * 程序照常启动，界面上也看不出异常。<b>使用者会一直以为那一行还在起作用</b>——
 * 而它管的往往正是「机器人怎么才算被叫到」这类每天都在用的行为，
 * 等到发现时已经对着一个不生效的开关调了很久。
 * <p>
 * 核心在这里登记自己的撤项，插件通过 {@link RetiredConfigurationKeyContributor} 申报。<b>只是提醒，不改任何值</b>，
 * 也不替使用者去动他的配置文件。
 *
 * <h2>加一项要写什么</h2>
 * 需要提醒时写明替代方式。需要静默退役时将提示设为 null。
 */
@Slf4j
@Component
public class RetiredConfigurationKeyCheck {
    /**
     * 已撤销的配置项 → 启动提醒。值为 null 时静默忽略。
     */
    private static final Map<String, String> RETIRED = new LinkedHashMap<>();

    static {
        RETIRED.put("spring.data.redis.host", null);
        RETIRED.put("spring.data.redis.port", null);
        RETIRED.put("spring.data.redis.password", null);
        RETIRED.put("spring.data.redis.database", null);
        RETIRED.put("starbot.core.command.prefix",
                "命令不再靠前缀触发：群里 @ 机器人后接命令名，私聊直接发命令名。这一行已不起作用，可以删掉");
        RETIRED.put("novabot.core.command.prefix",
                "命令不再靠前缀触发：群里 @ 机器人后接命令名，私聊直接发命令名。这一行已不起作用，可以删掉");
        RETIRED.put("novabot.assistant.monthly-budget-yuan",
                "助手总额度按自然周计算，请用「每周金额上限」（novabot.assistant.weekly-budget-yuan）设置");
        RETIRED.put("novabot.assistant.daily-questions-per-account",
                "控制台提问按主播计费，请用「每位主播每日金额上限」和「每位主播每周金额上限」设置");
        RETIRED.put("novabot.assistant.daily-questions-per-qq-user",
                "聊天发问者共用所问主播的额度，请用「每位主播每日金额上限」和「每位主播每周金额上限」设置");
        RETIRED.put("novabot.assistant.daily-questions-per-qq-session",
                "每个聊天共用所问主播的额度，请用「每位主播每日金额上限」和「每位主播每周金额上限」设置");
    }

    private final Environment environment;
    private final Map<String, String> retiredKeys = new LinkedHashMap<>(RETIRED);
    private final List<String> retiredPrefixes = new ArrayList<>(List.of("novabot.core.event-stream."));
    private final List<MovedSection> movedSections = new ArrayList<>();

    public RetiredConfigurationKeyCheck(Environment environment) {
        this(environment, Map.of());
    }

    @Autowired
    public RetiredConfigurationKeyCheck(Environment environment,
                                        Map<String, RetiredConfigurationKeyContributor> contributors) {
        this.environment = environment;
        // 按 Bean 名记来源，即使两个插件用同一个申报类也能指出是哪两份。
        Map<String, String> owners = new HashMap<>();
        retiredKeys.keySet().forEach(key -> owners.put(key, "核心"));
        retiredPrefixes.forEach(prefix -> owners.put(prefix, "核心"));
        contributors.forEach((owner, contributor) -> {
            contributor.retiredKeys().forEach((key, hint) -> {
                claim(owners, key, owner);
                retiredKeys.put(key, hint);
            });
            for (String prefix : contributor.retiredPrefixes()) {
                claim(owners, prefix, owner);
                retiredPrefixes.add(prefix);
            }
            for (MovedSection section : contributor.movedSections()) {
                claim(owners, section.oldPrefix(), owner);
                movedSections.add(section);
            }
        });
    }

    private static void claim(Map<String, String> owners, String oldName, String owner) {
        String previous = owners.putIfAbsent(oldName, owner);
        if (previous != null) {
            throw new IllegalStateException("退役配置重复申报：" + oldName + "（" + previous + " 与 " + owner + "）");
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void check() {
        for (Map.Entry<String, String> entry : retiredKeys.entrySet()) {
            // 留空的写法（形如「prefix:」）绑出来是空串而不是 null，同样算「这一行还在」
            if (entry.getValue() != null && environment.getProperty(entry.getKey()) != null) {
                log.warn("配置项 {} 已撤销: {}", entry.getKey(), entry.getValue());
            }
        }
        legacyRootHint(environment).ifPresent(log::warn);
        warnMovedSections();
        warnRetiredPrefixes();
    }

    private void warnRetiredPrefixes() {
        if (!(environment instanceof ConfigurableEnvironment configurable)) {
            return;
        }
        for (String prefix : retiredPrefixes) {
            boolean present = configurable.getPropertySources().stream()
                    .filter(source -> source instanceof EnumerablePropertySource<?>)
                    .flatMap(source -> Arrays.stream(((EnumerablePropertySource<?>) source).getPropertyNames()))
                    .anyMatch(name -> name.startsWith(prefix));
            if (present) {
                log.warn("配置项 {}* 已撤销：这组设置已不再使用，可以删掉", prefix);
            }
        }
    }

    /**
     * 配置节还写在旧位置时，每节给使用者的迁移提醒
     * <p>
     * 扫法照 {@link #legacyRootHint}：遍历可枚举属性源、去重计数、只数不贴键与值；
     * 值只用来认出开关，开关不算口令。每节至多一行。
     */
    private void warnMovedSections() {
        if (!(environment instanceof ConfigurableEnvironment configurable)) {
            return;
        }
        for (MovedSection section : movedSections) {
            String oldPrefix = section.oldPrefix();
            String newPrefix = section.newPrefix();
            String renameNote = section.renameNote();
            Set<String> names = new HashSet<>();
            boolean secret = false;
            for (PropertySource<?> source : configurable.getPropertySources()) {
                if (!(source instanceof EnumerablePropertySource<?> enumerable)) {
                    continue;
                }
                for (String name : enumerable.getPropertyNames()) {
                    if (!name.startsWith(oldPrefix)) {
                        continue;
                    }
                    names.add(name);
                    String value = String.valueOf(source.getProperty(name));
                    boolean flag = "true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value);
                    secret |= SensitiveFields.isSensitive(name, flag ? "java.lang.Boolean" : null);
                }
            }
            if (names.isEmpty()) {
                continue;
            }
            log.warn("配置里有 {} 项写在 {} 下（旧位置）。这一节已经挪到 {}，"
                            + "写在旧位置的键没有被读取，里面的设置都没有生效。"
                            + "请手工挪到新位置{}，改完重启{}",
                    names.size(), oldPrefix, newPrefix,
                    renameNote.isEmpty() ? "" : "（" + renameNote + "）",
                    secret ? "；旧位置还留着口令类设置，改完请删掉" : "");
        }
    }

    /**
     * 配置里还有写在旧根键 {@code starbot.} 下的项时，给使用者的那一句话
     * <p>
     * 5.4 撤掉了旧根键的兼容读取：整棵旧树一项都不生效，启动却不报错——推送平台是零个、
     * 告警与口令锁跟着没了，首页只说「未配置任何机器人」。这里只提醒，不替使用者改配置文件。
     * <p>
     * 认的是点分键名：yml、properties、命令行 {@code --starbot.…} 与 {@code -Dstarbot.…} 进环境后都是这个形状。
     * 环境变量形（{@code STARBOT_…}）不认：文档和发行模板从没教过用环境变量写配置，
     * 使用者自己脚本里同名开头的变量却可能有，认了就是误报。
     * 撤项表里单独说过的键不重复算。只数键不贴值；值只用来认出开关，开关不算口令。
     *
     * @param environment 运行环境
     * @return 有旧根键时是那句话，没有时为空
     */
    public static Optional<String> legacyRootHint(Environment environment) {
        if (!(environment instanceof ConfigurableEnvironment configurable)) {
            return Optional.empty();
        }
        Set<String> names = new HashSet<>();
        boolean secret = false;
        for (PropertySource<?> source : configurable.getPropertySources()) {
            if (!(source instanceof EnumerablePropertySource<?> enumerable)) {
                continue;
            }
            for (String name : enumerable.getPropertyNames()) {
                if (!name.startsWith("starbot.") || RETIRED.containsKey(name)) {
                    continue;
                }
                names.add(name);
                String value = String.valueOf(source.getProperty(name));
                boolean flag = "true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value);
                secret |= SensitiveFields.isSensitive(name, flag ? "java.lang.Boolean" : null);
            }
        }
        if (names.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of("配置里有 " + names.size() + " 项写在 starbot: 下。starbot: 是 5.4 以前的旧根键，"
                + "5.4 起改名为 novabot:，这一整棵没有被读取，里面的设置都没有生效。"
                + "程序不会替你改配置文件，请手工把它们挪到新根键下（还没有新根键的，把 starbot: 改名即可），改完重启"
                + (secret ? "；旧位置还留着口令类设置，改完请删掉" : ""));
    }
}
