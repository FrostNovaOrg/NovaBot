package org.frostnova.nova.core.plugin;

import org.frostnova.nova.core.NovaCoreApplication;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.commons.SignatureRemapper;
import org.objectweb.asm.signature.SignatureVisitor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.JarURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

final class PluginJarScanner {
    private static final Logger log = LoggerFactory.getLogger(PluginJarScanner.class);
    private static final String IMPORTS = "META-INF/spring/" + AutoConfiguration.class.getName() + ".imports";
    private static final String CORE_PREFIX = "org/frostnova/nova/core/";
    private static final int MAX_SIGNATURE_DEPTH = 256;

    private final ClassLoader classLoader;
    private final Map<String, Boolean> availableTypes = new HashMap<>();
    private final Set<URI> inspected = new HashSet<>();
    private final List<IncompatiblePlugin> incompatible = new ArrayList<>();

    PluginJarScanner(ClassLoader classLoader) {
        this.classLoader = classLoader;
    }

    List<IncompatiblePlugin> scan() throws IOException {
        var core = NovaCoreApplication.class.getProtectionDomain().getCodeSource();
        if (core != null) {
            inspected.add(archiveLocation(core.getLocation()));
        }
        var resources = classLoader.getResources(IMPORTS);
        while (resources.hasMoreElements()) {
            inspectResource(resources.nextElement());
        }
        inspectClasspath();
        return List.copyOf(incompatible);
    }

    // 损坏的 jar 可能连自报文件都无法列出。发行版的外置 jar 都在应用加载器的 URL 里。
    private void inspectClasspath() {
        for (ClassLoader loader = classLoader; loader != null; loader = loader.getParent()) {
            if (loader instanceof URLClassLoader urls) {
                for (URL url : urls.getURLs()) {
                    if ("file".equals(url.getProtocol())) {
                        try {
                            inspectClasspathFile(Path.of(archiveLocation(url)));
                        } catch (Throwable e) {
                            warnUnreadable(url.getPath(), e);
                        }
                    }
                }
            } else if (loader == ClassLoader.getSystemClassLoader()) {
                for (String entry : System.getProperty("java.class.path", "").split(Pattern.quote(File.pathSeparator))) {
                    try {
                        inspectClasspathFile(Path.of(entry));
                    } catch (Throwable e) {
                        warnUnreadable(entry, e);
                    }
                }
            }
        }
    }

    static URI archiveLocation(URL url) {
        String location = url.toExternalForm();
        // Spring Boot 的内嵌 jar 位置可能带尾斜杠。
        if ("nested".equals(url.getProtocol()) && location.endsWith("/")) {
            location = location.substring(0, location.length() - 1);
        }
        URI uri = URI.create(location).normalize();
        return "file".equals(url.getProtocol()) ? Path.of(uri).toAbsolutePath().normalize().toUri() : uri;
    }

    private void inspectResource(URL resource) {
        String name = resource.getPath();
        try {
            if (!(resource.openConnection() instanceof JarURLConnection connection)) {
                return;
            }
            URI location = archiveLocation(connection.getJarFileURL());
            if ("file".equals(location.getScheme())) {
                inspectFile(Path.of(location));
            } else if (inspected.add(location)) {
                name = location.getPath() == null ? connection.getJarFileURL().getPath() : location.getPath();
                name = name.substring(name.lastIndexOf('/') + 1);
                connection.setUseCaches(false);
                inspectJar(connection.getJarFile(), name, location);
            }
        } catch (Throwable e) {
            warnUnreadable(name, e);
        }
    }

    private void inspectClasspathFile(Path path) {
        if (path.getFileName() != null && path.getFileName().toString().endsWith(".jar") && !Files.isDirectory(path)) {
            inspectFile(path);
        }
    }

    private void inspectFile(Path path) {
        URI location = path.toAbsolutePath().normalize().toUri();
        if (!inspected.add(location)) {
            return;
        }
        String name = path.getFileName().toString();
        try {
            inspectJar(new JarFile(path.toFile(), true, JarFile.OPEN_READ, JarFile.runtimeVersion()), name, location);
        } catch (Throwable e) {
            warnUnreadable(name, e);
        }
    }

    private void inspectJar(JarFile jar, String name, URI location) throws IOException {
        Optional<IncompatiblePlugin> result;
        try (jar) {
            result = checkJar(jar, name, location);
        }
        result.ifPresent(incompatible::add);
    }

    private Optional<IncompatiblePlugin> checkJar(JarFile jar, String name, URI location) throws IOException {
        JarEntry imports = jar.getJarEntry(IMPORTS);
        if (imports == null) {
            return Optional.empty();
        }
        List<String> configurations = new ArrayList<>();
        try (var reader = new BufferedReader(new InputStreamReader(jar.getInputStream(imports), StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null; ) {
                int comment = line.indexOf('#');
                String configuration = (comment < 0 ? line : line.substring(0, comment)).trim();
                if (!configuration.isEmpty()) {
                    configurations.add(configuration);
                }
            }
        }

        Set<String> missing = new TreeSet<>();
        // 通过 ASM 的类型重映射入口收集引用，普通字符串常量不会进入 map。
        var collector = new Remapper() {
            @Override
            protected SignatureVisitor createSignatureRemapper(SignatureVisitor visitor) {
                return new BoundedSignatureRemapper(visitor, this, 0);
            }

            @Override
            public String map(String internalName) {
                if (internalName.startsWith(CORE_PREFIX) && !availableTypes.computeIfAbsent(internalName,
                        type -> classLoader.getResource(type + ".class") != null)) {
                    missing.add(internalName.replace('/', '.'));
                }
                return internalName;
            }
        };
        try (var entries = jar.versionedStream()) {
            for (var iterator = entries.iterator(); iterator.hasNext(); ) {
                JarEntry entry = iterator.next();
                if (!entry.getName().endsWith(".class") || entry.getName().startsWith("META-INF/versions/")) {
                    continue;
                }
                try (var input = jar.getInputStream(entry)) {
                    byte[] bytes = input.readAllBytes();
                    if (bytes.length < 10 || ByteBuffer.wrap(bytes).getInt() != 0xCAFEBABE) {
                        throw new IOException("无法读取类文件 " + entry.getName());
                    }
                    new ClassReader(bytes).accept(new ClassRemapper(new ClassWriter(0), collector), 0);
                }
            }
        }
        if (missing.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new IncompatiblePlugin(location, name, List.copyOf(configurations), List.copyOf(missing)));
    }

    private static void warnUnreadable(String name, Throwable e) {
        PluginCompatibilityGuard.rethrowIfFatal(e);
        log.warn("无法检查插件 jar「{}」与本版本的兼容性，将按原样加载（{}）", name, e.getClass().getSimpleName());
    }

    private static final class BoundedSignatureRemapper extends SignatureRemapper {
        private final SignatureVisitor visitor;
        private final Remapper remapper;
        private final int depth;
        private BoundedSignatureRemapper nested;

        BoundedSignatureRemapper(SignatureVisitor visitor, Remapper remapper, int depth) {
            super(visitor, remapper);
            this.visitor = visitor;
            this.remapper = remapper;
            this.depth = depth;
        }

        @Override
        public SignatureVisitor visitArrayType() {
            super.visitArrayType();
            return nestedVisitor();
        }

        @Override
        public SignatureVisitor visitTypeArgument(char wildcard) {
            super.visitTypeArgument(wildcard);
            return nestedVisitor();
        }

        // ASM 在这两个回调返回后递归，子访问器可供同一层的多个类型复用。
        private SignatureVisitor nestedVisitor() {
            if (depth >= MAX_SIGNATURE_DEPTH) {
                throw new SignatureDepthLimitException();
            }
            if (nested == null) {
                nested = new BoundedSignatureRemapper(visitor, remapper, depth + 1);
            }
            return nested;
        }
    }

    private static final class SignatureDepthLimitException extends RuntimeException {
    }

    record IncompatiblePlugin(URI location, String jarName, List<String> configurations, List<String> missingTypes) {
    }
}
