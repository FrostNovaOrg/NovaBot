package org.frostnova.nova.console;

import org.frostnova.nova.core.config.ui.ConfigUiOperationCheck;
import org.frostnova.nova.core.config.ui.ConfigUiPermissionCheck;
import org.frostnova.nova.core.config.ui.ConfigUiPermissions;
import org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider;
import org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.ConfigurationClassPostProcessor;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.util.ClassUtils;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.core.type.filter.AssignableTypeFilter;
import org.springframework.core.type.filter.TypeFilter;
import org.springframework.stereotype.Controller;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** 本插件的控制台接口由本插件自己申报：申报类真的装进了运行环境，官方各插件的申报都只管自己的接口 */
class ConsolePluginPermissionsTest {
    // 插件装上了，它的申报类却没被装进运行环境：成员的主播页、推送记录、周报与直播报告全成了只给管理员
    @Test void permissionsClassLeftOutOfTheRunningApplication() throws Exception {
        assertTrue(installedProviders(ConsolePluginPermissions.class).contains(ConsolePluginPermissions.class));
    }

    // 官方插件申报自己的接口与操作，却被启动核对误判成申报了别人的：整个程序起不来。拿掉其中任意一个插件也一样不许误判。
    // 本模块的测试类路径上有核心与全部官方插件；在打包之前跑是各模块的类目录，在打包之后跑是各模块打好的 jar
    @Test void officialPluginDeclarationsMisjudgedAsAnotherPluginsEndpoints() throws Exception {
        String testClasses = location(ConsolePluginPermissionsTest.class);
        String core = location(ConfigUiPermissions.class);
        var permissionProviders = new ArrayList<ConfigUiPermissionProvider>();
        var permissionOrigins = new TreeSet<String>();
        for (Class<?> type : scan(new AssignableTypeFilter(ConfigUiPermissionProvider.class), testClasses)) {
            permissionProviders.add((ConfigUiPermissionProvider) type.getDeclaredConstructor().newInstance());
            permissionOrigins.add(location(type));
        }
        assertTrue(permissionProviders.size() >= 7 && permissionOrigins.size() == permissionProviders.size(),
                "每个官方插件一个申报类：" + permissionProviders);
        // 操作申报有的就是控制器本身，不建出它的依赖：只调它的 operations()
        var operationProviders = new ArrayList<ConfigUiOperationProvider>();
        for (Class<?> type : scan(new AssignableTypeFilter(ConfigUiOperationProvider.class), testClasses))
            operationProviders.add((ConfigUiOperationProvider) mock(type, Answers.CALLS_REAL_METHODS));
        assertTrue(operationProviders.size() >= 7, "官方插件的操作申报类：" + operationProviders);
        var controllers = new ArrayList<Object>();
        for (Class<?> type : scan(new AnnotationTypeFilter(Controller.class), testClasses)) controllers.add(mock(type));
        var plugins = new TreeSet<String>();
        for (Object bean : controllers) plugins.add(location(bean.getClass()));
        plugins.addAll(permissionOrigins);
        plugins.remove(core);
        assertTrue(plugins.size() >= 7, "官方插件：" + plugins);

        var all = checks(controllers, permissionProviders, operationProviders);
        assertEquals(List.of(), all.failures());
        assertEquals(List.of(), all.warnings());
        int operations = operationProviders.stream().mapToInt(provider -> provider.operations().size()).sum();
        System.out.println("official plugins: " + plugins.size() + "; permission declarations: "
                + ConfigUiPermissions.merge(permissionProviders).declarations().size() + " (core " + ConfigUiPermissions.coreEntries().size()
                + "); operation declarations: " + operations + " from " + operationProviders.size() + " providers; failures "
                + all.failures().size() + ", warnings " + all.warnings().size() + "; plugins at " + plugins);

        for (String removed : plugins) {
            var without = checks(controllers.stream().filter(bean -> !location(bean.getClass()).equals(removed)).toList(),
                    permissionProviders.stream().filter(provider -> !location(provider.getClass()).equals(removed)).toList(),
                    operationProviders.stream().filter(provider -> !location(provider.getClass()).equals(removed)).toList());
            assertEquals(List.of(), without.failures(), "拿掉 " + removed);
            assertEquals(List.of(), without.warnings(), "拿掉 " + removed);
        }
    }

    /** 两道启动核对的结果合在一起：权限的在前，操作记录的在后 */
    private static ConfigUiPermissionCheck.Findings checks(List<Object> controllers, List<ConfigUiPermissionProvider> permissions,
                                                          List<ConfigUiOperationProvider> operations) {
        var mapping = MockMvcBuilders.standaloneSetup(controllers.toArray()).build().getDispatcherServlet()
                .getWebApplicationContext().getBean(RequestMappingHandlerMapping.class);
        var permission = ConfigUiPermissionCheck.check(ConfigUiPermissions.merge(permissions), mapping.getHandlerMethods());
        var operation = ConfigUiOperationCheck.check(operations, mapping.getHandlerMethods());
        var warnings = new ArrayList<>(permission.warnings());
        warnings.addAll(operation.warnings());
        var failures = new ArrayList<>(permission.failures());
        failures.addAll(operation.failures());
        return new ConfigUiPermissionCheck.Findings(warnings, failures);
    }

    /** 类路径上 org.frostnova.nova 之下合条件的类，本模块测试类目录里的除外 */
    private static List<Class<?>> scan(TypeFilter filter, String testClasses) throws ClassNotFoundException {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(filter);
        var result = new ArrayList<Class<?>>();
        for (var bean : scanner.findCandidateComponents("org.frostnova.nova")) {
            Class<?> type = Class.forName(bean.getBeanClassName());
            if (!location(type).equals(testClasses)) result.add(type);
        }
        return result;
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

    private static String location(Class<?> type) {
        return type.getProtectionDomain().getCodeSource().getLocation().toString();
    }
}
