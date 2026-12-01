package org.frostnova.nova.console;

import org.frostnova.nova.core.config.ui.ConfigUiPermissionCheck;
import org.frostnova.nova.core.config.ui.ConfigUiPermissions;
import org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider;
import org.junit.jupiter.api.Test;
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

    // 官方插件申报自己的接口，却被启动核对误判成申报了别人的：整个程序起不来。
    // 本模块的测试类路径上有全部官方插件；在打包之前跑是各模块的类目录，单跑本模块时是各插件装好的 jar
    @Test void officialPluginDeclarationsMisjudgedAsAnotherPluginsEndpoints() throws Exception {
        String testClasses = location(ConsolePluginPermissionsTest.class);
        var declared = new ClassPathScanningCandidateComponentProvider(false);
        declared.addIncludeFilter(new AssignableTypeFilter(ConfigUiPermissionProvider.class));
        var providers = new ArrayList<ConfigUiPermissionProvider>();
        var origins = new TreeSet<String>();
        for (var bean : declared.findCandidateComponents("org.frostnova.nova")) {
            Class<?> type = Class.forName(bean.getBeanClassName());
            if (location(type).equals(testClasses)) continue;
            providers.add((ConfigUiPermissionProvider) type.getDeclaredConstructor().newInstance());
            origins.add(location(type));
        }
        assertTrue(providers.size() >= 7 && origins.size() == providers.size(), "每个官方插件一个申报类：" + providers);
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(Controller.class));
        var controllers = new ArrayList<Object>();
        for (var bean : scanner.findCandidateComponents("org.frostnova.nova")) {
            Class<?> type = Class.forName(bean.getBeanClassName());
            if (!location(type).equals(testClasses)) controllers.add(mock(type));
        }
        var mapping = MockMvcBuilders.standaloneSetup(controllers.toArray()).build().getDispatcherServlet()
                .getWebApplicationContext().getBean(RequestMappingHandlerMapping.class);
        var permissions = ConfigUiPermissions.merge(providers);
        var findings = ConfigUiPermissionCheck.check(permissions, mapping.getHandlerMethods());
        assertEquals(List.of(), findings.failures());
        assertEquals(List.of(), findings.warnings());
        System.out.println("plugin declarations: " + permissions.declarations().size() + " from " + origins);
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
