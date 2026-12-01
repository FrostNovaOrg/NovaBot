package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.plugin.console.ConfigurationGroup;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.support.StaticApplicationContext;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 设置页实际下发的说明里，不许再出现类名、注解名、花括号写法和包名。
 * <p>
 * 说明先走 {@link ConfigurationMetadataService#cleanDescription(String)}，扫的是使用者看见的那一串，
 * 不是源码里的注释原文。产品名单独放行，理由写在 {@link #ALLOWED} 里。
 */
@DisplayName("设置项说明")
class SettingDescriptionPlainTest {
    /**
     * 这些名字中间有大写，扫描会把它们看成驼峰，但它们是产品名或使用者会碰到的叫法，说明里照留。
     * <p>
     * OneBot：推送协议的名字，设置项用它称呼这一路连接。
     * NapCat：使用者安装的 QQ 机器人程序。
     * WebUI：NapCat 自带的网页管理界面，地址和令牌是填给它的。
     * NovaBot：本程序的产品名。
     * DeepSeek：智能助手的模型服务产品名，设置页、手册和配置者说明沿用这个名字。
     * WebSocket：连接方式，配机器人连接和心跳时会碰到。
     */
    private static final Map<String, String> ALLOWED = Map.of(
            "DeepSeek", "智能助手的模型服务产品名，设置页、手册和配置者说明沿用这个名字",
            "WebSocket", "连接方式，配机器人连接和心跳时会碰到",
            "NovaBot", "本程序的产品名",
            "WebUI", "NapCat 自带的网页管理界面，地址和令牌是填给它的",
            "NapCat", "使用者安装的 QQ 机器人程序",
            "OneBot", "推送协议的名字，设置项用它称呼这一路连接");

    private static final Pattern CAMEL = Pattern.compile(
            "\\b(?:[A-Z][a-z0-9]+(?:[A-Z][a-z0-9]*)+|[a-z][a-z0-9]*(?:[A-Z][a-z0-9]*)+)\\b");

    private static final Pattern ANNOTATION = Pattern.compile("@[A-Z][A-Za-z0-9]+");

    private static final Pattern BRACE = Pattern.compile(
            "\\{@(?:code|link|linkplain|literal|value)\\b[^}]*}");

    private static final Pattern PACKAGE = Pattern.compile(
            "\\b(?:org|com|net|java|javax)\\.(?:[a-zA-Z_]\\w*\\.)+[A-Za-z_]\\w*");

    private static final Pattern HTML_TAG = Pattern.compile("<[a-zA-Z/][^>]*>");

    private static final Pattern PAIRED_ASTERISKS = Pattern.compile("\\*\\*[^*]+\\*\\*");

    @Test
    @DisplayName("下发的说明里没有类名、注解名、花括号写法和包名")
    void deliveredDescriptionsStayPlain() throws IOException {
        for (Map.Entry<String, String> allowed : ALLOWED.entrySet()) {
            assertFalse(allowed.getValue().isBlank(), allowed.getKey() + " 放行了却没写为什么");
        }
        assertTrue(jargon("用 DeepSeek 回答，用 OneBot 连 NapCat 的 WebUI，走 WebSocket").isEmpty(),
                "产品名不该被当成开发术语");
        assertFalse(jargon("见 BackupAtAllAspect").isEmpty(), "类名应当被抓住");
        assertFalse(jargon("见 @ConditionalOnProperty").isEmpty(), "注解应当被抓住");
        assertFalse(jargon("见 {@code BackupAtAllAspect}").isEmpty(), "花括号写法应当被抓住");
        assertFalse(jargon("见 org.frostnova.nova.core.FooBar").isEmpty(), "包名应当被抓住");

        ConfigurationMetadataService service = new ConfigurationMetadataService();
        List<String> hits = new ArrayList<>();
        int scanned = 0;
        for (Map.Entry<String, String> entry : delivered(service).entrySet()) {
            String text = entry.getValue();
            if (text == null || text.isBlank()) {
                continue;
            }
            scanned++;
            List<String> found = jargon(text);
            if (!found.isEmpty()) {
                hits.add(entry.getKey() + " " + String.join(" ", found));
            }
        }
        System.out.println("设置项说明扫了 " + scanned + " 条，命中 " + hits.size() + " 条");
        assertTrue(scanned >= 100, "扫到的说明太少，这一格没盖住设置页：" + scanned);
        assertTrue(hits.isEmpty(), "设置项说明里还有开发术语:\n" + String.join("\n", hits));
    }

    @Test
    @DisplayName("说明源文是纯文本：没有标签、花括号写法、反引号和成对星号")
    void rawDescriptionsCarryNoMarkup() throws IOException {
        ConfigurationMetadataService service = new ConfigurationMetadataService();
        List<String> hits = new ArrayList<>();
        for (Map.Entry<String, String> entry : raw(service).entrySet()) {
            String text = entry.getValue();
            if (text == null || text.isBlank()) {
                continue;
            }
            List<String> found = markup(text);
            if (!found.isEmpty()) {
                hits.add(entry.getKey() + " " + String.join(" ", found));
            }
        }
        assertTrue(hits.isEmpty(), "说明里还有格式记号（设置页按纯文本显示，记号会原样露出来）:\n"
                + String.join("\n", hits));
    }

    @Test
    @DisplayName("说明显示出来以句号结尾")
    void rawDescriptionsEndWithFullStop() throws IOException {
        ConfigurationMetadataService service = new ConfigurationMetadataService();
        List<String> hits = new ArrayList<>();
        for (Map.Entry<String, String> entry : raw(service).entrySet()) {
            String text = entry.getValue();
            if (text == null || text.isBlank()) {
                continue;
            }
            if (!text.endsWith("。")) {
                hits.add(entry.getKey());
            }
        }
        assertTrue(hits.isEmpty(), "这些说明不以句号结尾，接后文会粘成一句:\n" + String.join("\n", hits));
    }

    @Test
    @DisplayName("行内说明不超过 90 字，仅在问号浮层里的整段说明不超过 300 字")
    void rawDescriptionsStayShort() throws ReflectiveOperationException, IOException {
        // 防止行内一句说明占满半屏；可滚动的问号浮层允许较长的原理与例子。
        ConfigurationMetadataService service = new ConfigurationMetadataService();
        Map<String, ConfigurationLabelResolver.Summary> summaries = summaries();
        List<String> hits = new ArrayList<>();
        for (Map.Entry<String, String> entry : raw(service).entrySet()) {
            ConfigurationLabelResolver.Summary summary = summaries.get(entry.getKey());
            String inline = summary == null ? entry.getValue() : summary.text();
            checkLength(hits, entry.getKey(), "行内说明", inline, 90);
            if (summary != null) {
                // 不带问号的源文仍守原来的 90 字限制。
                checkLength(hits, entry.getKey(), summary.details() ? "问号浮层说明" : "不带问号的整段说明",
                        entry.getValue(), summary.details() ? 300 : 90);
            }
        }
        assertTrue(hits.isEmpty(), "说明过长（行内最多 90 字，问号浮层最多 300 字，不带问号的整段最多 90 字）:\n"
                + String.join("\n", hits));
    }

    private static void checkLength(List<String> hits, String name, String location, String text, int limit) {
        if (text != null && text.length() > limit) {
            hits.add(name + " " + location + " " + text.length() + " 字（上限 " + limit + " 字）");
        }
    }

    /** 从各模块元数据发现配置类，让短说明与设置页使用同一个注解解析器。 */
    private static Map<String, ConfigurationLabelResolver.Summary> summaries()
            throws IOException, ReflectiveOperationException {
        Path root = repoRoot();
        try (StaticApplicationContext context = new StaticApplicationContext()) {
            for (String module : modulesFromPom(root)) {
                Path metadata = root.resolve(module).resolve("target/classes/META-INF/spring-configuration-metadata.json");
                if (!Files.exists(metadata)) {
                    continue;
                }
                JSONArray groups = JSON.parseObject(Files.readString(metadata, StandardCharsets.UTF_8))
                        .getJSONArray("groups");
                if (groups == null) {
                    continue;
                }
                for (int i = 0; i < groups.size(); i++) {
                    String sourceType = groups.getJSONObject(i).getString("sourceType");
                    if (sourceType == null || context.containsBean(sourceType)) {
                        continue;
                    }
                    Class<?> type = Class.forName(sourceType);
                    if (type.isAnnotationPresent(ConfigurationProperties.class)) {
                        var constructor = type.getDeclaredConstructor();
                        constructor.setAccessible(true);
                        context.getBeanFactory().registerSingleton(sourceType, constructor.newInstance());
                    }
                }
            }
            Map<String, ConfigurationLabelResolver.Summary> result = new ConfigurationLabelResolver(context).getSummaries();
            assertTrue(result.size() >= 100, "读到的短说明太少，未覆盖设置页：" + result.size());
            return result;
        }
    }

    /**
     * 一条源文说明里的格式记号。设置页把说明按纯文本摆，这些记号会原样露在使用者眼前；
     * 列表项粘成一串也是这一格要抓的：源里没有标签，就没有「删掉标签后首尾相连」这回事。
     */
    private static List<String> markup(String text) {
        List<String> found = new ArrayList<>();
        collect(found, "标签", HTML_TAG, text);
        if (text.contains("{@")) {
            found.add("花括号");
        }
        if (text.contains("`")) {
            found.add("反引号");
        }
        collect(found, "成对星号", PAIRED_ASTERISKS, text);
        return found;
    }

    /**
     * 源文说明：A 类取元数据里清理前的原文，B、C 取源里的字面量
     * <p>
     * 扫原文而不是清理后的文本：清理会把标签删掉、把 {@code @code} 展开，
     * 扫清理后的读数说明不了源文怎么写的——钉的是「本仓自己的说明不再用到清理」这件事。
     */
    private static Map<String, String> raw(ConfigurationMetadataService service) throws IOException {
        Path root = repoRoot();
        List<String> modules = modulesFromPom(root);
        assertFalse(modules.isEmpty(), "聚合构建没有列出模块，说明没扫到");
        Map<String, String> descriptions = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        int files = 0;
        for (String module : modules) {
            Path file = root.resolve(module).resolve("target/classes/META-INF/spring-configuration-metadata.json");
            if (!Files.exists(file)) {
                if (declaresConfiguration(root.resolve(module))) {
                    missing.add(module);
                }
                continue;
            }
            files++;
            JSONObject document = JSON.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            JSONArray properties = document.getJSONArray("properties");
            if (properties == null) {
                continue;
            }
            for (int i = 0; i < properties.size(); i++) {
                JSONObject property = properties.getJSONObject(i);
                String name = property.getString("name");
                if (name == null || !name.startsWith("novabot.")) {
                    continue;
                }
                if (property.containsKey("deprecated") || property.containsKey("deprecation")) {
                    continue;
                }
                descriptions.put(name, property.getString("description"));
            }
        }
        assertTrue(missing.isEmpty(), "这些模块的说明没读到:\n" + String.join("\n", missing));
        assertTrue(files >= 3, "读到的配置元数据太少，说明没扫到：" + files);
        assertTrue(descriptions.containsKey("novabot.core.config-ui.enabled"), "核心说明没扫到");
        assertTrue(descriptions.containsKey("novabot.adapter.onebot.senders"), "推送平台说明没扫到");
        assertTrue(descriptions.containsKey("novabot.adapter.onebot.extension.napcat.enable-backup-at-all"),
                "扩展说明没扫到");
        assertTrue(descriptions.keySet().stream().anyMatch(name -> name.startsWith("novabot.bilibili.")),
                "直播平台说明没扫到");

        for (ConfigurationMetadataService.ConfigurationField field : ExternalConfigurationFields.fields()) {
            descriptions.put(field.name(), field.description());
        }
        for (ConfigurationGroup group : ConfigurationGroups.core().all()) {
            descriptions.put("组 " + group.id(), group.description());
        }
        return descriptions;
    }

    /**
     * 按设置页下发前的同一套清理，收集字段说明和组说明
     * <p>
     * A 类（novabot. 前缀）走 {@link ConfigurationMetadataService#cleanDescription(String)}，
     * B、C 是源里的字面量，下发路径本来就不清理。
     */
    private static Map<String, String> delivered(ConfigurationMetadataService service) throws IOException {
        Map<String, String> cleaned = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : raw(service).entrySet()) {
            cleaned.put(entry.getKey(), entry.getKey().startsWith("novabot.")
                    ? service.cleanDescription(entry.getValue()) : entry.getValue());
        }
        return cleaned;
    }

    /**
     * 源码里声明了配置类的模块才该有说明。没有配置类的模块不产说明，不算缺。
     */
    private static boolean declaresConfiguration(Path moduleDir) throws IOException {
        Path main = moduleDir.resolve("src/main/java");
        if (!Files.isDirectory(main)) {
            return false;
        }
        try (Stream<Path> files = Files.walk(main)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".java"))
                    .anyMatch(SettingDescriptionPlainTest::mentionsConfiguration);
        }
    }

    private static boolean mentionsConfiguration(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8).contains("@ConfigurationProperties(");
        } catch (IOException e) {
            throw new IllegalStateException("读取 " + path + " 失败", e);
        }
    }

    /**
     * 一条说明里的开发术语。产品名先遮掉，免得它们被数成类名。
     */
    private static List<String> jargon(String text) {
        String masked = text == null ? "" : text;
        List<String> names = new ArrayList<>(ALLOWED.keySet());
        names.sort(Comparator.comparingInt(String::length).reversed());
        for (String name : names) {
            masked = masked.replaceAll("\\b" + Pattern.quote(name) + "\\b", " ");
        }
        List<String> found = new ArrayList<>();
        collect(found, "驼峰", CAMEL, masked);
        collect(found, "注解", ANNOTATION, masked);
        collect(found, "花括号", BRACE, masked);
        collect(found, "包名", PACKAGE, masked);
        return found;
    }

    private static void collect(List<String> found, String kind, Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            found.add(kind + ":" + matcher.group());
        }
    }

    /**
     * 模块目录从聚合构建的清单现读，不在这里写死路径。
     */
    private static List<String> modulesFromPom(Path root) throws IOException {
        String pom = Files.readString(root.resolve("pom.xml"), StandardCharsets.UTF_8);
        Matcher matcher = Pattern.compile("<module>([^<]+)</module>").matcher(pom);
        List<String> modules = new ArrayList<>();
        while (matcher.find()) {
            modules.add(matcher.group(1).trim());
        }
        return modules;
    }

    private static Path repoRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null) {
            if (Files.exists(current.resolve("build.sh")) && Files.exists(current.resolve("pom.xml"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("未能定位仓库根目录");
    }
}
