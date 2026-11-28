package org.frostnova.nova.core.plugin;

import org.frostnova.nova.core.config.ui.ConfigurationMetadataService;
import org.frostnova.nova.core.config.ui.ConsoleCredentialLogFilter;
import org.frostnova.nova.core.plugin.health.HealthProbe;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.springframework.beans.factory.BeanDefinitionStoreException;
import org.springframework.beans.factory.UnsatisfiedDependencyException;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.util.ReflectionUtils;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(OutputCaptureExtension.class)
class PluginCompatibilityStartupTest {
    private static final String IMPORTS =
            "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports";
    private static final String MISSING_TYPE = "org.frostnova.nova.core.retired.OldPluginApi";

    @TempDir
    Path dir;

    @TestConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    static class StartupConfiguration {
    }

    @TestConfiguration(proxyBeanMethods = false)
    @Import(ConsoleCredentialLogFilter.class)
    static class ConsoleConfiguration {
        @Bean
        ConfigurationMetadataService metadata(ConfigurableApplicationContext context) throws ReflectiveOperationException {
            return ReflectionUtils.accessibleConstructor(ConfigurationMetadataService.class, ClassLoader.class)
                    .newInstance(context.getClassLoader());
        }
    }

    @Test
    @DisplayName("旧插件缺了核心类型也能启动，其余插件生效，日志和首页探针点名旧插件")
    void missingCoreTypeDoesNotStopStartupOrOtherPlugins(CapturedOutput output) throws IOException {
        Path old = obsoletePlugin("obsolete-plugin.jar", "fixture.ObsoleteConfiguration # 首个配置\n"
                + "fixture.OtherObsoleteConfiguration\n");
        Path compatible = compatiblePlugin();

        try (var loader = pluginLoader(old, compatible); var context = start(loader)) {
            assertTrue(context.isActive());
            assertFalse(context.containsBean("obsoletePluginBean"));
            assertFalse(context.containsBean("otherObsoletePluginBean"));
            assertEquals("working", context.getBean("workingPluginBean"));
            var probes = context.getBeansOfType(HealthProbe.class).values();
            assertEquals(1, probes.size());
            var probe = probes.iterator().next();
            assertEquals(HealthProbe.Scope.SYSTEM, probe.scope());
            assertTrue(probe.name().contains("obsolete-plugin.jar"));
            var diagnostic = probe.checkForConsole();
            assertTrue(diagnostic.summary().contains(MISSING_TYPE));
            assertTrue(diagnostic.advice().contains("插件作者"));
            assertTrue(diagnostic.advice().contains("移走"));
        }
        var warnings = output.getAll().lines().filter(line -> line.contains("已跳过")).toList();
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("obsolete-plugin.jar"));
        assertTrue(warnings.get(0).contains(MISSING_TYPE));

        Files.delete(old);
        try (var loader = pluginLoader(compatible); var context = start(loader)) {
            assertTrue(context.getBeansOfType(HealthProbe.class).isEmpty());
            assertEquals("working", context.getBean("workingPluginBean"));
        }
    }

    @Test
    @DisplayName("兼容插件能加载，写在字符串里的旧类型和纯依赖库都不触发提示")
    void compatiblePluginAndPlainLibraryDoNotTriggerWarnings(CapturedOutput output) throws IOException {
        Path library = obsoletePlugin("plain-library.jar", null);
        try (var loader = pluginLoader(compatiblePlugin(), library); var context = start(loader)) {
            assertEquals("working", context.getBean("workingPluginBean"));
            assertTrue(context.getBeansOfType(HealthProbe.class).isEmpty());
        }
        assertFalse(output.getAll().contains("已跳过"));
        assertFalse(output.getAll().contains("无法检查插件"));
    }

    @Test
    @DisplayName("jar 无法打开或类文件无法读取时启动不被检查拦住，原有插件配置照常加载")
    void unreadableJarsWarnAndKeepOriginalStartupBehavior(CapturedOutput output) throws IOException {
        Path broken = Files.writeString(dir.resolve("broken-archive.jar"), "incomplete archive");
        Path compatible = compatiblePlugin();
        try (var zip = FileSystems.newFileSystem(compatible)) {
            Files.write(zip.getPath("/fixture/Broken.class"), new byte[]{0, 1, 2});
        }
        try (var loader = pluginLoader(broken, compatible); var context = start(loader)) {
            assertTrue(context.isActive());
            assertEquals("working", context.getBean("workingPluginBean"));
            assertTrue(context.getBeansOfType(HealthProbe.class).isEmpty());
        }
        var warnings = output.getAll().lines().filter(line -> line.contains("按原样加载")).toList();
        assertEquals(2, warnings.size());
        assertTrue(warnings.stream().anyMatch(line -> line.contains("broken-archive.jar")));
        assertTrue(warnings.stream().anyMatch(line -> line.contains("working-plugin.jar")));
        assertFalse(output.getAll().contains("已跳过"));
    }

    @Test
    @DisplayName("未使用的插件类含极深泛型签名时，检查不会拦住启动，原插件照常加载并提示")
    void deeplyNestedPluginSignatureDoesNotStopStartupOrCheckingOtherPlugins(CapturedOutput output) throws IOException {
        Path plugin = compatiblePlugin();
        // 短类型名让签名能在类文件的 UTF-8 长度上限内达到足够深的嵌套。
        var genericClass = new ClassWriter(0);
        genericClass.visit(Opcodes.V17, Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER, "G", "<T:Ljava/lang/Object;>Ljava/lang/Object;",
                "java/lang/Object", null);
        genericClass.visitEnd();
        var dormantClass = new ClassWriter(0);
        dormantClass.visit(Opcodes.V17, Opcodes.ACC_SUPER, "fixture/DormantSignature", null, "java/lang/Object", null);
        int depth = 13000;
        String signature = "LG<".repeat(depth) + "Ljava/lang/String;" + ">;".repeat(depth);
        dormantClass.visitField(0, "nested", "LG;", signature, null).visitEnd();
        dormantClass.visitEnd();
        try (var zip = FileSystems.newFileSystem(plugin)) {
            Files.write(zip.getPath("/G.class"), genericClass.toByteArray());
            Files.write(zip.getPath("/fixture/DormantSignature.class"), dormantClass.toByteArray());
        }
        Path old = obsoletePlugin("obsolete-plugin.jar", "fixture.ObsoleteConfiguration");
        try (var loader = pluginLoader(plugin, old); var context = start(loader)) {
            assertTrue(context.isActive());
            assertEquals("working", context.getBean("workingPluginBean"));
            assertFalse(context.containsBean("obsoletePluginBean"));
        }
        var warnings = output.getAll().lines().filter(line -> line.contains("无法检查插件")).toList();
        assertEquals(1, warnings.size());
        assertTrue(warnings.get(0).contains("working-plugin.jar"));
        assertTrue(warnings.get(0).contains("按原样加载"));
    }

    @Test
    @DisplayName("用户在配置文件排除的自动配置和不兼容的插件都不加载")
    void userExclusionsStillApplyWhenAnOldPluginIsSkipped() throws IOException {
        Files.writeString(dir.resolve("application.yml"), """
                spring:
                  autoconfigure:
                    exclude:
                      - fixture.WorkingConfiguration
                """);
        Path old = obsoletePlugin("obsolete-plugin.jar", "fixture.ObsoleteConfiguration");
        try (var loader = pluginLoader(old, compatiblePlugin()); var context = start(loader)) {
            assertTrue(context.isActive());
            assertFalse(context.containsBean("obsoletePluginBean"));
            assertFalse(context.containsBean("workingPluginBean"));
            assertEquals(1, context.getBeansOfType(HealthProbe.class).size());
        }
    }

    @Test
    @DisplayName("未调用的类仍算类型引用，注解、方法体、数组和泛型缺四种类型时缩略显示")
    void unusedClassesStillCountReferencesInBytecodeAndMetadata(CapturedOutput output) throws IOException {
        var missing = List.of("AnnotationApi", "BytecodeApi", "DescriptorApi", "GenericApi");
        Map<String, String> sources = new HashMap<>();
        for (String type : missing) {
            sources.put("org.frostnova.nova.core.retired." + type,
                    "package org.frostnova.nova.core.retired; public class " + type + " {}");
        }
        sources.put("fixture.Dormant", """
                package fixture;
                import org.frostnova.nova.core.retired.*;
                @interface Marker { Class<?> value(); }
                @Marker(AnnotationApi.class)
                class Dormant {
                    DescriptorApi[] array;
                    java.util.List<GenericApi> types;
                    Class<?> unusedMethod() { return BytecodeApi.class; }
                }
                """);
        sources.put("fixture.DormantConfiguration", """
                package fixture;
                import org.springframework.boot.autoconfigure.AutoConfiguration;
                import org.springframework.context.annotation.Bean;
                @AutoConfiguration
                public class DormantConfiguration {
                    @Bean String dormantPluginBean() { return "dormant"; }
                }
                """);
        Path old = pluginJar("dormant-plugin.jar", "fixture.DormantConfiguration", sources);
        try (var loader = pluginLoader(old); var context = start(loader)) {
            assertTrue(context.isActive());
            assertFalse(context.containsBean("dormantPluginBean"));
        }
        String warning = output.getAll().lines().filter(line -> line.contains("已跳过")).findFirst().orElseThrow();
        assertTrue(warning.contains("dormant-plugin.jar"));
        for (String type : missing.subList(0, 3)) {
            assertTrue(warning.contains("org.frostnova.nova.core.retired." + type), warning);
        }
        assertTrue(warning.contains("等 4 种"), warning);
        assertFalse(warning.contains("GenericApi"), warning);
    }

    @Test
    @DisplayName("控制台启动时不会通过被跳过插件的配置元数据重新加载旧类型")
    void skippedPluginMetadataCannotBreakConsoleStartup() throws IOException {
        Path old = pluginJar("old-settings-plugin.jar", "fixture.OldSettingsConfiguration", Map.of(
                MISSING_TYPE, "package org.frostnova.nova.core.retired; public class OldPluginApi {}",
                "fixture.OldSettingsConfiguration", """
                        package fixture;
                        import org.springframework.boot.autoconfigure.AutoConfiguration;
                        @AutoConfiguration
                        public class OldSettingsConfiguration {}
                        """,
                "fixture.OldSettings", """
                        package fixture;
                        public class OldSettings {
                            org.frostnova.nova.core.retired.OldPluginApi adapter;
                            java.util.List<String> values = java.util.List.of("fixture");
                        }
                        """));
        try (var zip = FileSystems.newFileSystem(old)) {
            Files.writeString(zip.getPath("/META-INF/spring-configuration-metadata.json"), """
                    {"properties": [{"name": "novabot.fixture.values", "sourceType": "fixture.OldSettings",
                    "type": "java.util.List<java.lang.String>"}]}
                    """);
        }
        try (var loader = pluginLoader(old); var context = start(loader, StartupConfiguration.class, ConsoleConfiguration.class)) {
            var types = context.getBean(ConfigurationMetadataService.class).getKnownTypes();
            assertTrue(types.containsKey("novabot.core.config-ui.enabled"));
            assertFalse(types.containsKey("novabot.fixture.values"));
        }
    }

    @Test
    @DisplayName("插件缺第三方库时保留原来的启动失败，也不误报核心接口不兼容")
    void missingThirdPartyLibraryKeepsTheOriginalFailure(CapturedOutput output) throws IOException {
        Path plugin = pluginJar("missing-dependency-plugin.jar", "fixture.DependencyConfiguration", Map.of(
                "external.MissingDependency", "package external; public class MissingDependency {}",
                "fixture.DependencyConfiguration", """
                        package fixture;
                        import org.springframework.boot.autoconfigure.AutoConfiguration;
                        @AutoConfiguration
                        public class DependencyConfiguration extends external.MissingDependency {}
                        """));
        try (var loader = pluginLoader(plugin)) {
            var failure = assertThrows(BeanDefinitionStoreException.class, () -> start(loader).close());
            assertTrue(failure.getMostSpecificCause().getMessage().contains("external/MissingDependency.class"));
        }
        assertFalse(output.getAll().contains("已跳过"));
    }

    @Test
    @DisplayName("其他插件因依赖被跳过的插件而启动失败前，日志已经点名旧插件")
    void oldPluginWarningPrecedesDependentPluginFailure(CapturedOutput output) throws IOException {
        Path old = obsoletePlugin("obsolete-plugin.jar", "fixture.ObsoleteConfiguration");
        Path dependent = pluginJar("dependent-plugin.jar", "fixture.DependentConfiguration", Map.of(
                "fixture.DependentConfiguration", """
                        package fixture;
                        import org.springframework.boot.autoconfigure.AutoConfiguration;
                        import org.springframework.context.annotation.Bean;
                        import org.springframework.beans.factory.annotation.Qualifier;
                        @AutoConfiguration
                        public class DependentConfiguration {
                            @Bean String dependentBean(@Qualifier("obsoletePluginBean") String value) { return value; }
                        }
                        """));
        try (var loader = pluginLoader(old, dependent)) {
            var failure = assertThrows(UnsatisfiedDependencyException.class, () -> start(loader).close());
            assertTrue(failure.getMostSpecificCause().getMessage().contains("obsoletePluginBean"));
        }
        int warning = output.getAll().indexOf("插件「obsolete-plugin.jar」不兼容，已跳过");
        int failure = output.getAll().indexOf("UnsatisfiedDependencyException");
        assertTrue(warning >= 0 && failure > warning);
    }

    private Path obsoletePlugin(String filename, String imports) throws IOException {
        return pluginJar(filename, imports, Map.of(
                MISSING_TYPE, "package org.frostnova.nova.core.retired; public class OldPluginApi {}",
                "fixture.ObsoleteConfiguration", """
                        package fixture;
                        import org.springframework.boot.autoconfigure.AutoConfiguration;
                        import org.springframework.context.annotation.Bean;
                        @AutoConfiguration
                        public class ObsoleteConfiguration extends org.frostnova.nova.core.retired.OldPluginApi {
                            @Bean String obsoletePluginBean() { return "obsolete"; }
                        }
                        """,
                "fixture.OtherObsoleteConfiguration", """
                        package fixture;
                        import org.springframework.boot.autoconfigure.AutoConfiguration;
                        import org.springframework.context.annotation.Bean;
                        @AutoConfiguration
                        public class OtherObsoleteConfiguration {
                            @Bean String otherObsoletePluginBean() { return "also obsolete"; }
                        }
                        """));
    }

    private Path compatiblePlugin() throws IOException {
        return pluginJar("working-plugin.jar", "fixture.WorkingConfiguration", Map.of(
                "fixture.WorkingConfiguration", """
                        package fixture;
                        import org.frostnova.nova.core.plugin.health.HealthStatus;
                        import org.springframework.boot.autoconfigure.AutoConfiguration;
                        import org.springframework.context.annotation.Bean;
                        @AutoConfiguration
                        public class WorkingConfiguration {
                            static final String TYPE_LABEL = "Lorg/frostnova/nova/core/retired/JustATextLabel;";
                            @Bean String workingPluginBean() { return HealthStatus.ok("working").summary(); }
                        }
                        """));
    }

    private Path pluginJar(String filename, String imports, Map<String, String> sources) throws IOException {
        Path work = Files.createTempDirectory(dir, "fixture-");
        Path classes = Files.createDirectory(work.resolve("classes"));
        List<String> arguments = new ArrayList<>(List.of("-proc:none", "-classpath",
                System.getProperty("java.class.path"), "-d", classes.toString()));
        for (var source : sources.entrySet()) {
            Path file = work.resolve(source.getKey().replace('.', '/') + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
            arguments.add(file.toString());
        }
        var errors = new ByteArrayOutputStream();
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, errors, arguments.toArray(String[]::new)),
                errors.toString(StandardCharsets.UTF_8));

        Path jar = dir.resolve(filename);
        try (var out = new JarOutputStream(Files.newOutputStream(jar));
             Stream<Path> files = Files.walk(classes.resolve("fixture"))) {
            if (imports != null) {
                writeEntry(out, IMPORTS, imports.getBytes(StandardCharsets.UTF_8));
            }
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                String entry = classes.relativize(file).toString().replace(java.io.File.separatorChar, '/');
                writeEntry(out, entry, Files.readAllBytes(file));
            }
        }
        return jar;
    }

    private static void writeEntry(JarOutputStream out, String name, byte[] bytes) throws IOException {
        out.putNextEntry(new JarEntry(name));
        out.write(bytes);
        out.closeEntry();
    }

    private URLClassLoader pluginLoader(Path... jars) throws IOException {
        URL[] urls = new URL[jars.length];
        for (int i = 0; i < jars.length; i++) {
            urls[i] = jars[i].toUri().toURL();
        }
        return new URLClassLoader(urls, getClass().getClassLoader());
    }

    private ConfigurableApplicationContext start(ClassLoader loader, Class<?>... sources) {
        Thread thread = Thread.currentThread();
        ClassLoader original = thread.getContextClassLoader();
        thread.setContextClassLoader(loader);
        try {
            Class<?>[] configurations = sources.length == 0 ? new Class<?>[]{StartupConfiguration.class} : sources;
            var application = new SpringApplication(new DefaultResourceLoader(loader), configurations);
            application.setWebApplicationType(WebApplicationType.NONE);
            application.setRegisterShutdownHook(false);
            return application.run(
                    "--spring.config.location=optional:" + dir.resolve("application.yml").toUri(),
                    "--spring.main.banner-mode=off", "--spring.output.ansi.enabled=never",
                    "--novabot.core.live.live-data-path=" + dir.resolve("data.json"));
        } finally {
            thread.setContextClassLoader(original);
        }
    }
}
