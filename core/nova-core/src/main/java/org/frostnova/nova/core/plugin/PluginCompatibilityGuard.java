package org.frostnova.nova.core.plugin;

import org.frostnova.nova.core.plugin.health.HealthProbe;
import org.frostnova.nova.core.plugin.health.HealthStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.boot.autoconfigure.AutoConfigurationImportFilter;
import org.springframework.boot.autoconfigure.AutoConfigurationMetadata;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.core.io.Resource;

import java.io.IOException;
import java.net.JarURLConnection;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 在解析自动配置之前检查插件，并将本次启动的结果交给自动配置过滤器与首页健康自检。 */
public class PluginCompatibilityGuard implements ApplicationContextInitializer<ConfigurableApplicationContext>, Ordered {
    private static final Logger log = LoggerFactory.getLogger(PluginCompatibilityGuard.class);
    private static final String SKIPPED_PLUGINS_BEAN = "novabotIncompatiblePlugins";
    private static final int DISPLAYED_TYPES = 3;
    private static final String ADVICE = "请向插件作者索取适配本版本的新版，或把这个文件从插件目录移走。";

    @Override
    public void initialize(ConfigurableApplicationContext context) {
        // 扫描完成后再发布排除项和首页提示，整体失败时不采用部分结果。
        List<PluginJarScanner.IncompatiblePlugin> plugins;
        try {
            plugins = new PluginJarScanner(context.getClassLoader()).scan();
        } catch (Throwable e) {
            rethrowIfFatal(e);
            log.warn("插件兼容性检查未完成，所有插件将按原样加载（{}）", e.getClass().getSimpleName());
            return;
        }
        if (plugins.isEmpty()) {
            return;
        }
        var beanFactory = context.getBeanFactory();
        Set<String> exclusions = new HashSet<>();
        Set<URI> archives = new HashSet<>();
        int probeIndex = 0;
        for (var plugin : plugins) {
            exclusions.addAll(plugin.configurations());
            archives.add(plugin.location());
            var types = plugin.missingTypes();
            String preview = String.join("、", types.subList(0, Math.min(DISPLAYED_TYPES, types.size())));
            if (types.size() > DISPLAYED_TYPES) {
                preview += " 等 " + types.size() + " 种类型";
            }
            String name = "插件「" + plugin.jarName() + "」不兼容，已跳过";
            String summary = "该插件按旧版接口编译，本版本无法加载，其余功能照常启动。"
                    + "它引用的 " + preview + " 在本版本中已不存在。";
            log.warn("{}。{}{}", name, summary, ADVICE);
            beanFactory.registerSingleton("novabotIncompatiblePluginProbe#" + probeIndex++,
                    new CompatibilityProbe(name, HealthStatus.degraded(summary, ADVICE)));
        }
        beanFactory.registerSingleton(SKIPPED_PLUGINS_BEAN, new SkippedPlugins(Set.copyOf(exclusions), Set.copyOf(archives)));
    }

    static void rethrowIfFatal(Throwable failure) {
        if (failure instanceof VirtualMachineError error && !(error instanceof StackOverflowError)) {
            throw error;
        }
        if (failure instanceof ThreadDeath death) {
            throw death;
        }
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    /** 配置元数据会反射读取配置类的默认值，因此也要略过这些 jar。 */
    public static boolean skipsResource(BeanFactory beanFactory, Resource resource) throws IOException {
        SkippedPlugins skipped = skippedPlugins(beanFactory);
        return skipped != null && resource.getURL().openConnection() instanceof JarURLConnection connection
                && skipped.archives().contains(PluginJarScanner.archiveLocation(connection.getJarFileURL()));
    }

    private static SkippedPlugins skippedPlugins(BeanFactory beanFactory) {
        return beanFactory != null && beanFactory.containsBean(SKIPPED_PLUGINS_BEAN)
                ? beanFactory.getBean(SKIPPED_PLUGINS_BEAN, SkippedPlugins.class) : null;
    }

    private record SkippedPlugins(Set<String> configurations, Set<URI> archives) {
    }

    private record CompatibilityProbe(String name, HealthStatus status) implements HealthProbe {
        @Override
        public HealthStatus check() {
            return status;
        }

        @Override
        public HealthStatus checkForAlert() {
            return HealthStatus.ok("插件兼容性提示已记录在启动日志和首页");
        }
    }

    public static class ImportFilter implements AutoConfigurationImportFilter, BeanFactoryAware, Ordered {
        private Set<String> exclusions = Set.of();

        @Override
        public void setBeanFactory(BeanFactory beanFactory) {
            SkippedPlugins skipped = skippedPlugins(beanFactory);
            if (skipped != null) {
                exclusions = skipped.configurations();
            }
        }

        @Override
        public boolean[] match(String[] autoConfigurationClasses, AutoConfigurationMetadata metadata) {
            boolean[] matches = new boolean[autoConfigurationClasses.length];
            for (int i = 0; i < autoConfigurationClasses.length; i++) {
                String candidate = autoConfigurationClasses[i];
                matches[i] = candidate == null || !exclusions.contains(candidate);
            }
            return matches;
        }

        @Override
        public int getOrder() {
            return Ordered.HIGHEST_PRECEDENCE;
        }
    }
}
