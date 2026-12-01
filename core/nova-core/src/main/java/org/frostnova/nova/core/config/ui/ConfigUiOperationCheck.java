package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.config.ui.ConfigUiPermissionCheck.Findings;
import org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.util.ClassUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 启动时把操作记录的条目与实际装上的接口对一遍
 * <p>
 * 与 {@link ConfigUiPermissionCheck} 同一时机跑（全部单例建好之后、对外服务之前），条目按「方法 + 路由」
 * 与权限表同样的键（{@link ConfigUiPermissionCheck#handlers}）字面归到处理方法上，归属的判法也相同（按类的代码来源位置）：
 * <ul>
 *   <li>核心操作目录里的条目由核心以外的代码处理：启动失败。核心的目录只登记核心自己的接口，不替插件写条目。</li>
 *   <li>插件申报的条目与核心目录里的「方法 + 路由」相同：启动失败，插件不能改核心接口的记录方式。</li>
 *   <li>两处插件、或同一个申报类里两条，「方法 + 路由」相同：启动失败，否则记成哪一条全看装配顺序。</li>
 *   <li>插件申报的条目由别处的控制器处理：启动失败。插件只能申报自己的接口。</li>
 *   <li>插件申报的条目在运行中找不到字面相同的接口：告警写明申报类与那一条，不拦启动。</li>
 * </ul>
 * 用通配、正则写出的、与别人的路径重叠而字面不同的路由，不在核对之内。
 */
public final class ConfigUiOperationCheck implements SmartInitializingSingleton {
    private static final Logger log = LoggerFactory.getLogger(ConfigUiOperationCheck.class);

    private final ObjectProvider<ConfigUiOperationProvider> providers;
    private final ObjectProvider<RequestMappingHandlerMapping> mappings;

    public ConfigUiOperationCheck(ObjectProvider<ConfigUiOperationProvider> providers,
                                  ObjectProvider<RequestMappingHandlerMapping> mappings) {
        this.providers = providers;
        this.mappings = mappings;
    }

    @Override
    public void afterSingletonsInstantiated() {
        var handlerMethods = new LinkedHashMap<RequestMappingInfo, HandlerMethod>();
        mappings.orderedStream().forEach(mapping -> handlerMethods.putAll(mapping.getHandlerMethods()));
        List<ConfigUiOperationProvider> declared = providers.orderedStream().toList();
        Findings findings = check(declared, handlerMethods);
        findings.warnings().forEach(log::warn);
        if (!findings.failures().isEmpty()) throw new IllegalStateException(String.join("\n", findings.failures()));
        log.info("控制台操作记录：核心目录 {} 条，插件申报 {} 条", ConfigUiOperationCatalog.coreEntries().size(),
                declared.stream().mapToInt(provider -> provider.operations().size()).sum());
    }

    /**
     * 照实际装上的接口核对核心的操作目录与各插件的申报
     * @param providers      各插件的申报，按装配顺序
     * @param handlerMethods 各处理器映射登记的接口
     * @return 核对结果
     */
    public static Findings check(List<? extends ConfigUiOperationProvider> providers,
                                 Map<RequestMappingInfo, HandlerMethod> handlerMethods) {
        return check(ConfigUiOperationCatalog.coreEntries(), providers, handlerMethods);
    }

    /**
     * 同上，核心的目录由调用方给
     * @param core           核心的操作目录
     * @param providers      各插件的申报，按装配顺序
     * @param handlerMethods 各处理器映射登记的接口
     * @return 核对结果
     */
    static Findings check(List<ConfigUiOperationCatalog.Entry> core, List<? extends ConfigUiOperationProvider> providers,
                          Map<RequestMappingInfo, HandlerMethod> handlerMethods) {
        Map<String, List<HandlerMethod>> handlers = ConfigUiPermissionCheck.handlers(handlerMethods);
        var warnings = new ArrayList<String>();
        var failures = new ArrayList<String>();
        String coreOrigin = ConfigUiPermissionCheck.coreOrigin();
        var coreKeys = new HashSet<String>();
        for (var entry : core) {
            String key = entry.key();
            coreKeys.add(key);
            for (HandlerMethod handler : handlers.getOrDefault(key, List.of())) {
                String actual = ConfigUiPermissionCheck.origin(handler.getBeanType());
                if (coreOrigin != null && coreOrigin.equals(actual)) continue;
                failures.add("控制台操作记录越界：核心的操作目录登记了「" + key + "」（" + entry.name() + "），实际处理它的是 "
                        + ConfigUiPermissionCheck.describe(handler) + "，不是核心的代码（处理类来自 " + actual
                        + "，核心来自 " + coreOrigin + "）。核心的目录只登记核心自己的接口，"
                        + "插件接口的操作由插件经 ConfigUiOperationProvider 自己申报");
            }
        }
        var declaredBy = new HashMap<String, String>();
        for (var provider : providers) {
            Class<?> type = ClassUtils.getUserClass(provider);
            String source = type.getName();
            String own = ConfigUiPermissionCheck.origin(type);
            for (var operation : provider.operations()) {
                var entry = ConfigUiOperationCatalog.entry(operation);
                String key = entry.key();
                if (coreKeys.contains(key)) {
                    failures.add("控制台操作申报冲突：" + source + " 申报了「" + key + "」（" + entry.name()
                            + "），这一条已在核心的操作目录里，插件不能改核心接口的记录方式");
                    continue;
                }
                String earlier = declaredBy.putIfAbsent(key, source);
                if (earlier != null) {
                    failures.add("控制台操作申报冲突：「" + key + "」"
                            + (earlier.equals(source) ? "在 " + source + " 里申报了两次" : "被 " + earlier + " 与 " + source + " 重复申报")
                            + "，记成哪一条全看装配顺序");
                    continue;
                }
                if (!handlers.containsKey(key)) {
                    warnings.add("控制台操作申报找不到对应的接口：" + source + " 申报的「" + key
                            + "」在运行中没有方法与路径模式字面相同的接口（路由写错、接口已删除，或路径变量名与控制器的映射不一样），"
                            + "核不了它是不是申报者自己的接口");
                    continue;
                }
                failures.addAll(ConfigUiPermissionCheck.ownership("控制台操作", key, source, own, handlers.get(key)));
            }
        }
        return new Findings(List.copyOf(warnings), List.copyOf(failures));
    }
}
