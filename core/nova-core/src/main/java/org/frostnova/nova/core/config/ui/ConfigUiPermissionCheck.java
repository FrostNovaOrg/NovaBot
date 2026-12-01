package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.ConsolePaths;
import org.frostnova.nova.core.plugin.console.Access;
import org.frostnova.nova.core.plugin.console.Subject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.util.ClassUtils;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 启动时把合成后的权限表与实际装上的接口对一遍
 * <p>
 * 在全部单例建好之后、对外服务之前跑。接口按「方法 + 路径模式」字面归（{@link #handlers}），
 * {@code params}、{@code headers} 这类附加条件不看，带了附加条件的处理方法照样归进同一条：
 * <ul>
 *   <li>核心的表里登记的接口由核心以外的代码处理：启动失败。核心的表只管核心自己的接口，
 *       插件的控制器映射到核心已登记的路径上，就沿用了核心那一条的权限档位。</li>
 *   <li>插件申报的接口在运行中找不到：告警写明申报类与那一条，不拦启动。</li>
 *   <li>插件申报的接口由别处的控制器处理：启动失败。插件只能申报自己的接口，
 *       处理这条路径的控制器与申报类必须出自同一处代码来源，判法见 {@link #origin}。
 *       申报类自己也处理这条时，报错指向占了这条路径的那个处理类。</li>
 *   <li>登记为「主播在请求体里」（LOOKUP／SUBSCRIPTION／PREVIEW）的接口，请求体却不是
 *       {@link ConfigUiMemberBodyAdvice} 核得了的那种：启动失败。核心的登记与插件的申报一样查。</li>
 * </ul>
 */
public final class ConfigUiPermissionCheck implements SmartInitializingSingleton {
    private static final Logger log = LoggerFactory.getLogger(ConfigUiPermissionCheck.class);
    private static final Set<Subject> BODY_SUBJECTS = EnumSet.of(Subject.LOOKUP, Subject.SUBSCRIPTION, Subject.PREVIEW);
    private static final List<String> DECLARABLE_METHODS = List.of("GET", "POST", "PUT", "PATCH", "DELETE");

    private final ConfigUiPermissions permissions;
    private final ObjectProvider<RequestMappingHandlerMapping> mappings;

    public ConfigUiPermissionCheck(ConfigUiPermissions permissions, ObjectProvider<RequestMappingHandlerMapping> mappings) {
        this.permissions = permissions;
        this.mappings = mappings;
    }

    @Override
    public void afterSingletonsInstantiated() {
        var handlerMethods = new LinkedHashMap<RequestMappingInfo, HandlerMethod>();
        mappings.orderedStream().forEach(mapping -> handlerMethods.putAll(mapping.getHandlerMethods()));
        Findings findings = check(permissions, handlerMethods);
        findings.warnings().forEach(log::warn);
        if (!findings.failures().isEmpty()) throw new IllegalStateException(String.join("\n", findings.failures()));
        log.info("控制台接口权限：核心登记 {} 条，插件申报 {} 条", ConfigUiPermissions.coreEntries().size(),
                permissions.declarations().size());
    }

    /**
     * 核对的结果
     * @param warnings 该告警的，不拦启动
     * @param failures 该让启动失败的
     */
    public record Findings(List<String> warnings, List<String> failures) { }

    /**
     * 照实际装上的接口核对一张权限表
     * @param permissions    合成后的表
     * @param handlerMethods 各处理器映射登记的接口
     * @return 核对结果
     */
    public static Findings check(ConfigUiPermissions permissions, Map<RequestMappingInfo, HandlerMethod> handlerMethods) {
        Map<String, List<HandlerMethod>> handlers = handlers(handlerMethods);
        var warnings = new ArrayList<String>();
        var failures = new ArrayList<String>();
        String core = coreOrigin();
        for (String key : ConfigUiPermissions.coreEntries().keySet()) {
            for (HandlerMethod handler : handlers.getOrDefault(key, List.of())) {
                String actual = origin(handler.getBeanType());
                if (core != null && core.equals(actual)) continue;
                failures.add("控制台接口权限越界：核心的权限表登记了「" + key + "」，实际处理它的有 " + describe(handler)
                        + "，不是核心的代码（处理类来自 " + actual + "，核心来自 " + core
                        + "）。这个处理方法落在核心已登记的路径上，沿用了核心那一条的权限档位；"
                        + "插件的接口换一条自己的路径，由插件自己申报");
            }
        }
        permissions.declarations().forEach((key, source) -> {
            if (!handlers.containsKey(key)) {
                warnings.add("控制台接口权限申报找不到对应的接口：" + source + " 申报的「" + key
                        + "」在运行中没有这个接口（路径写错或接口已删除），这条申报不起作用");
                return;
            }
            Class<?> declaring = permissions.declaringType(key);
            failures.addAll(ownership("控制台接口权限", key, source, declaring == null ? null : origin(declaring),
                    handlers.get(key)));
        });
        permissions.entries().forEach((key, rule) -> {
            if (rule.access() != Access.STREAMER || !BODY_SUBJECTS.contains(rule.subject())) return;
            for (HandlerMethod handler : handlers.getOrDefault(key, List.of())) {
                if (ConfigUiMemberBodyAdvice.checks(handler, rule.subject())) continue;
                failures.add("控制台接口权限申报有误：" + permissions.declarations().getOrDefault(key, "核心的权限表")
                        + " 把「" + key + "」登记为按请求体里的主播限制成员（" + rule.subject() + "），但处理它的 "
                        + handler.getBeanType().getName() + "#" + handler.getMethod().getName()
                        + " 没有请求体核查认得的参数：要一个类型恰为 JSONObject 的 @RequestBody 参数"
                        + (rule.subject() == Subject.PREVIEW ? "" : "，且必填")
                        + "。照现在这样，成员的请求没人核主播；改参数类型，或换一种主播取法");
            }
        });
        return new Findings(List.copyOf(warnings), List.copyOf(failures));
    }

    /**
     * 插件的一条申报核归属：处理这条「方法 + 路径模式」的方法，都得与申报类出自同一处代码
     * <p>
     * 处理它的方法里有申报类那一处的：别处的那几个是占了申报方路径的，报错指向占路径的处理类。
     * 一个也没有：申报的是别人的接口，报错指向申报类。
     * @param kind     哪一种申报，写在报错开头，例如「控制台接口权限」
     * @param key      方法 + 空格 + 路径模式
     * @param source   申报类的类名
     * @param own      申报类的位置（{@link #origin}）
     * @param handlers 实际处理这条的方法
     * @return 该让启动失败的，没有时为空
     */
    static List<String> ownership(String kind, String key, String source, String own, List<HandlerMethod> handlers) {
        boolean handledByOwn = own != null && handlers.stream().anyMatch(handler -> own.equals(origin(handler.getBeanType())));
        var failures = new ArrayList<String>();
        for (HandlerMethod handler : handlers) {
            String actual = origin(handler.getBeanType());
            if (own != null && own.equals(actual)) continue;
            if (handledByOwn) {
                failures.add(kind + "路径被占：" + describe(handler) + "（来自 " + actual + "）也处理「" + key
                        + "」，这条路径是 " + source + " 申报的（申报类来自 " + own
                        + "）。占了别人已申报的路径，就沿用了别人的那条申报；改这个处理类的映射，换一条自己的路径");
            } else {
                failures.add(kind + "申报越界：" + source + " 申报了「" + key + "」，实际处理它的是 " + describe(handler)
                        + "，与申报类不在同一个程序包里（申报类来自 " + own + "，处理类来自 " + actual
                        + "）。插件只能申报自己的接口，别人的接口由别人申报");
            }
        }
        return failures;
    }

    /** 报错里写的处理方法：类名 + # + 方法名 */
    static String describe(HandlerMethod handler) {
        return handler.getBeanType().getName() + "#" + handler.getMethod().getName();
    }

    /** 核心自己的代码在哪：取核心一个类的位置（{@link #origin}），核心的控制器都与它同处 */
    static String coreOrigin() {
        return origin(ConfigUiPermissionCheck.class);
    }

    /**
     * 一个类出自哪一处代码：它的 {@code CodeSource} 位置
     * <p>
     * 从打好的包运行时，各插件各是一个 jar（发行包里是 {@code plugins/} 下的文件，装在 {@code BOOT-INF/lib/} 里的也各算一个），
     * 位置就是那个 jar；从目录运行时（开发时直接跑、Maven 在打包之前跑测试），位置是那个模块的类目录。
     * 两种情况下，同一个插件的类位置相同，不同插件的类位置不同。CGLIB 代理按被代理的原类算。
     * @param type 类
     * @return 位置的文字形式；取不到时为 {@code null}，与任何位置都不算同一处
     */
    static String origin(Class<?> type) {
        var domain = ClassUtils.getUserClass(type).getProtectionDomain();
        var source = domain == null ? null : domain.getCodeSource();
        var location = source == null ? null : source.getLocation();
        return location == null ? null : location.toExternalForm();
    }

    /**
     * 实际装上的 {@code /config} 接口，按权限表的键（方法 + 空格 + 路径模式）归
     * <p>
     * 不限方法的映射按可申报的五种方法各算一个键。
     * @param handlerMethods 处理器映射登记的接口
     * @return 键 → 处理器，按键排序
     */
    public static Map<String, List<HandlerMethod>> handlers(Map<RequestMappingInfo, HandlerMethod> handlerMethods) {
        var result = new TreeMap<String, List<HandlerMethod>>();
        handlerMethods.forEach((info, handler) -> {
            Set<RequestMethod> declared = info.getMethodsCondition().getMethods();
            Collection<String> methods = declared.isEmpty() ? DECLARABLE_METHODS
                    : declared.stream().map(RequestMethod::name).filter(DECLARABLE_METHODS::contains).toList();
            for (String path : info.getPatternValues()) {
                if (!path.equals(ConsolePaths.BASE_PATH) && !path.startsWith(ConsolePaths.BASE_PATH + "/")) continue;
                for (String method : methods) result.computeIfAbsent(method + " " + path, key -> new ArrayList<>()).add(handler);
            }
        });
        return result;
    }
}
