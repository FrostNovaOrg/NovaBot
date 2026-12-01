package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.ConfigurationGroup;
import org.frostnova.nova.core.plugin.console.ConfigurationGroupContributor;
import org.frostnova.nova.core.properties.NovaBotPrefixes;
import org.springframework.stereotype.Component;
import org.springframework.util.ClassUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.frostnova.nova.core.plugin.console.ConfigurationGroup.*;

/**
 * 设置页的分组
 * <p>
 * 此前设置页是按配置键的前缀自动分组的——{@code novabot.core.push} 一组、
 * {@code novabot.core.live} 一组，共二十余组。那是<b>照程序结构摆的</b>：
 * 使用者要办一件事（「让它别在半夜发消息」），得先猜这件事在代码里归哪个类管。
 * 这里改成按「要办的事」分组，常用七组在上，工程用的两组整组算高级。
 * 常用七组里各项另按 {@code @ConfigLevel} 分：标了高级的也收进高级，由界面组目录最底下的钮显示。
 *
 * <p>
 * 核心的九组在前，插件自带的组随后，按首次申报的顺序排列。
 * 每个 id 对应一份分组定义，一条前缀都匹配不上的配置项没有组。
 *
 * <h2>为什么是最长前缀</h2>
 *
 * 一个键只落一组，这一点由<b>结构</b>保证而不是由判据保证：前缀表是 {@code 前缀 → 组}
 * 的映射（不是 {@code 组 → 前缀清单}），同一条前缀写两次在构造时就会抛，
 * 而取最长的那一条匹配则让「整段归 A、其中某一项归 B」表达得出来——
 * 报告用的那两张标识图片就长在采集那一段的前缀底下。
 */
@Component
public final class ConfigurationGroups {

    /**
     * 九个组，顺序即界面顺序
     */
    private static final List<ConfigurationGroup> BUILT_INS =
            List.of(PUSH, ALERT, COMMAND, COLLECT, REPORT, AUTH, ASSISTANT, LOG_DEBUG, SERVICE);

    private static final Pattern GROUP_ID = Pattern.compile("[a-z][a-z0-9-]*");

    // 设置页的定位标识，依次对应界面组、高级区、成员组和未分组的设置项。
    private static final Set<String> SETTINGS_PAGE_IDS = Set.of("ui", "adv", "members", "ungrouped");

    /**
     * 核心自有前缀表。插件前缀由 {@link ConfigurationGroupContributor} 申报，不写在这里。
     */
    private static final ConfigurationGroups CORE = new ConfigurationGroups(List.of());

    /**
     * 配置键前缀 → 组
     * <p>
     * 取最长匹配。键 {@code k} 命中前缀 {@code p} 的条件是 {@code k} 等于 {@code p}，
     * 或以 {@code p.} 开头——不写后面这个点的话，{@code novabot.core.push} 会把
     * {@code novabot.core.pushover} 一并吃掉。
     */
    private final Map<String, ConfigurationGroup> prefixes;

    private final List<ConfigurationGroup> groups;

    private record Declaration(ConfigurationGroup group, String source) { }

    ConfigurationGroups(List<ConfigurationGroupContributor> contributors) {
        prefixes = corePrefixes();
        Map<String, Declaration> byId = new LinkedHashMap<>();
        for (ConfigurationGroup group : BUILT_INS) {
            byId.put(group.id(), new Declaration(group, "核心"));
        }
        for (ConfigurationGroupContributor contributor : contributors) {
            if (contributor == null) continue;
            var declared = contributor.prefixes();
            if (declared == null) continue;
            for (var entry : declared.entrySet()) {
                ConfigurationGroup group = entry.getValue();
                String prefix = entry.getKey();
                String source = ClassUtils.getUserClass(contributor).getName() + "（" + prefix + "）";
                var first = byId.putIfAbsent(group.id(), new Declaration(group, source));
                if (first == null) {
                    validatePluginGroupId(group.id(), source);
                } else if (!first.group().equals(group)) {
                    throw new IllegalStateException("配置分组 " + group.id() + " 的定义不一致："
                            + first.source() + " 与 " + source);
                }
                map(prefixes, prefix, group);
            }
        }
        groups = byId.values().stream().map(Declaration::group).toList();
    }

    private static void validatePluginGroupId(String id, String source) {
        if (id == null || !GROUP_ID.matcher(id).matches()) {
            throw new IllegalStateException("配置分组 id '" + id + "' 由 " + source
                    + " 申报，须以小写字母开头，且只能包含小写字母、数字和连字符");
        }
        // arrangeGroups 用 -advanced 定位从常用组拆出的高级设置项。
        if (SETTINGS_PAGE_IDS.contains(id) || id.endsWith("-advanced")) {
            throw new IllegalStateException("配置分组 id '" + id + "' 由 " + source
                    + " 申报，设置页已占用这个名字");
        }
    }

    /**
     * 只含核心自有前缀的分组表：{@code novabot.core.*}／{@code spring.*}。
     * @return 核心表
     */
    public static ConfigurationGroups core() {
        return CORE;
    }

    /**
     * 核心表与各贡献者申报的前缀合并。无贡献者时即核心表。
     * <p>
     * 跨方重复前缀抛 {@link IllegalStateException}，文案与核心自己的前缀表重复登记相同。
     * @param contributors 插件申报，顺序即合并顺序
     * @return 合并后的表
     */
    public static ConfigurationGroups of(Collection<ConfigurationGroupContributor> contributors) {
        if (contributors == null || contributors.isEmpty()) {
            return core();
        }

        return new ConfigurationGroups(new ArrayList<>(contributors));
    }

    private static Map<String, ConfigurationGroup> corePrefixes() {
        Map<String, ConfigurationGroup> map = new LinkedHashMap<>();
        // ---- 推送 ----
        map(map, NovaBotPrefixes.CORE + ".push", PUSH);
        map(map, NovaBotPrefixes.CORE + ".sender", PUSH);

        // ---- 告警 ----
        map(map, NovaBotPrefixes.CORE + ".alert", ALERT);
        map(map, NovaBotPrefixes.CORE + ".mail", ALERT);
        map(map, "spring.mail", ALERT);

        // ---- 命令与权限 ----
        map(map, NovaBotPrefixes.CORE + ".command", COMMAND);

        // ---- 采集 ----
        map(map, NovaBotPrefixes.CORE + ".live", COLLECT);

        // ---- 报告外观 ----
        map(map, NovaBotPrefixes.CORE + ".paint", REPORT);

        // ---- 登录与安全 ----
        map(map, NovaBotPrefixes.CORE + ".config-ui", AUTH);

        // ---- 智能助手 ----
        map(map, "novabot.assistant", ASSISTANT);

        // ---- 日志与调试 ----
        map(map, NovaBotPrefixes.CORE + ".log", LOG_DEBUG);
        map(map, NovaBotPrefixes.CORE + ".timeline", LOG_DEBUG);

        // ---- 服务 ----
        map(map, "server", SERVICE);
        map(map, NovaBotPrefixes.CORE + ".exec", SERVICE);
        map(map, NovaBotPrefixes.CORE + ".network", SERVICE);
        map(map, NovaBotPrefixes.CORE + ".network-thread", SERVICE);
        map(map, NovaBotPrefixes.CORE + ".datasource", SERVICE);
        return map;
    }

    private static void map(Map<String, ConfigurationGroup> prefixes, String prefix, ConfigurationGroup group) {
        ConfigurationGroup previous = prefixes.put(prefix, group);
        if (previous != null) {
            throw new IllegalStateException("配置分组前缀 " + prefix + " 被写了两次: "
                    + previous.id() + " 与 " + group.id());
        }
    }

    /**
     * 核心与插件申报的分组，按界面顺序
     * @return 组清单
     */
    public List<ConfigurationGroup> all() {
        return groups;
    }

    /**
     * 分组表里登记的全部前缀
     * <p>
     * 供构建期那道判据反查：<b>指不到任何现存配置键的前缀是死条目</b>，
     * 它多半是某个键改名或删掉之后留下的，而留着它只会让下一个人以为那一段已经归好了组。
     * @return 前缀，登记顺序
     */
    public List<String> prefixes() {
        return List.copyOf(prefixes.keySet());
    }

    /**
     * 这个配置键归哪一组
     * @param name 配置键完整路径
     * @return 组，一条前缀也匹配不上时为 {@code null}
     */
    public ConfigurationGroup groupOf(String name) {
        if (name == null) {
            return null;
        }

        ConfigurationGroup hit = null;
        int longest = -1;

        for (Map.Entry<String, ConfigurationGroup> entry : prefixes.entrySet()) {
            String prefix = entry.getKey();
            if (!name.equals(prefix) && !name.startsWith(prefix + ".")) {
                continue;
            }

            if (prefix.length() > longest) {
                longest = prefix.length();
                hit = entry.getValue();
            }
        }

        return hit;
    }

    /**
     * 组在界面上的序号，从 0 起
     * @param group 组
     * @return 序号，不是本表里的组时为 -1
     */
    public int orderOf(ConfigurationGroup group) {
        return groups.indexOf(group);
    }

    /**
     * 这个配置键按前缀排在第几档，从 0 起
     * <p>
     * 同一组里各项的先后先看这一档：它答的是「这一项属于哪一段」，
     * 命中的仍是 {@link #groupOf} 认的那条最长前缀，档号就是那条前缀在本表里的登记次序。
     * 核心前缀在前、插件申报的在后，于是「推送的开关」排在「内置推送平台」前面，
     * 而「内置推送平台」又排在插件申报的那一项前面——按配置键的字母序则相反。
     * @param name 配置键完整路径
     * @return 档号，一条前缀也匹配不上时为 {@link Integer#MAX_VALUE}
     */
    public int rankOf(String name) {
        if (name == null) {
            return Integer.MAX_VALUE;
        }

        String hit = null;
        int longest = -1;

        for (String prefix : prefixes.keySet()) {
            if (!name.equals(prefix) && !name.startsWith(prefix + ".")) {
                continue;
            }

            if (prefix.length() > longest) {
                longest = prefix.length();
                hit = prefix;
            }
        }

        if (hit == null) {
            return Integer.MAX_VALUE;
        }

        int rank = 0;
        for (String prefix : prefixes.keySet()) {
            if (prefix.equals(hit)) {
                return rank;
            }
            rank++;
        }
        return Integer.MAX_VALUE;
    }
}
