package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.frostnova.nova.core.plugin.PluginCompatibilityGuard;
import org.frostnova.nova.core.plugin.config.ConfigFileOnly;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 配置项元数据服务
 * <p>
 * 配置界面的字段表并非手工维护，而是读取 Spring Boot 配置处理器在编译期生成的
 * {@code META-INF/spring-configuration-metadata.json}。该文件由各模块的
 * {@code @ConfigurationProperties} 类及其 Javadoc 自动生成，因此界面上的字段
 * 随代码中的配置项增减。标有 {@link ConfigFileOnly} 的项仅在设置页组装字段时略过，
 * 生成配置文件仍使用完整的字段表。
 * <p>
 * 核心与插件的元数据都来自同一条应用类路径，插件由启动参数 loader.path 放上来，
 * 没有单独的类加载器。这些 jar 就位之后元数据才齐，因此第一次用到时才读。
 */
@Slf4j
@Service
public class ConfigurationMetadataService implements BeanFactoryAware {
    /**
     * 元数据文件在类路径中的位置
     */
    private static final String METADATA_LOCATION = "classpath*:META-INF/spring-configuration-metadata.json";

    /**
     * 界面中展示的配置项前缀，其余框架自身的配置不予展示
     */
    private static final List<String> VISIBLE_PREFIXES = List.of("novabot.");

    /**
     * 已合并的配置项，按配置项名排序
     */
    private volatile List<ConfigurationField> fields;

    /**
     * 全部配置项的名称与类型，<b>不受展示前缀限制</b>，含 Spring 等框架自身的配置项
     * <p>
     * 供保存前的类型校验使用：界面只展示 novabot 的配置项，但使用者在「配置文件」页签里能改到
     * server.port 之类的框架配置，这些同样写错就起不来，因此校验不能只覆盖 novabot 前缀。
     * 此处只保留名称与类型，不保留说明与默认值——框架的配置项数以千计，全量驻留并不划算。
     */
    private volatile Map<String, String> knownTypes;

    private Set<String> fileOnlyKeys;

    /**
     * 读元数据用的类加载器。核心与插件都从它的类路径来。
     */
    private final ClassLoader metadataClassLoader;
    private BeanFactory beanFactory;

    /**
     * 用本类自己的类加载器读元数据。
     */
    public ConfigurationMetadataService() {
        this(ConfigurationMetadataService.class.getClassLoader());
    }

    /**
     * @param metadataClassLoader 要读元数据的类加载器
     */
    ConfigurationMetadataService(ClassLoader metadataClassLoader) {
        this.metadataClassLoader = metadataClassLoader;
    }

    @Override
    public void setBeanFactory(BeanFactory beanFactory) {
        this.beanFactory = beanFactory;
    }

    /**
     * 获取配置文件模板和设置页共用的字段表，含配置文件专用的项
     * @return 配置项列表
     */
    public List<ConfigurationField> getFields() {
        if (fields == null) {
            synchronized (this) {
                if (fields == null) {
                    fields = load();
                }
            }
        }

        return fields;
    }

    /**
     * 获取全部配置项的名称与类型，含框架自身的配置项
     * @return 配置项名到类型的映射
     */
    public Map<String, String> getKnownTypes() {
        // 类型表与字段表在同一次加载中产出
        getFields();
        return knownTypes;
    }

    /**
     * 获取仅在配置文件中编辑的配置键
     * @return 设置页略过的配置键
     */
    public Set<String> getFileOnlyKeys() {
        getFields();
        return fileOnlyKeys;
    }

    /** 设置页中以时长编辑的字段，包含插件提供的字段。 */
    Set<String> durationSettingNames() {
        Set<String> fileOnly = getFileOnlyKeys();
        return getFields().stream()
                .filter(field -> DurationSetting.matchesType(field.type()) && !fileOnly.contains(field.name()))
                .map(ConfigurationField::name)
                .collect(Collectors.toUnmodifiableSet());
    }

    /**
     * 按配置项分组，分组键为去掉最后一段后的前缀
     * @return 分组后的配置项
     */
    public Map<String, List<ConfigurationField>> getGroupedFields() {
        Map<String, List<ConfigurationField>> grouped = new LinkedHashMap<>();

        for (ConfigurationField field : getFields()) {
            String name = field.name();
            int lastDot = name.lastIndexOf('.');
            String group = lastDot < 0 ? name : name.substring(0, lastDot);

            grouped.computeIfAbsent(group, key -> new ArrayList<>()).add(field);
        }

        return grouped;
    }

    /**
     * 从类路径加载并合并全部模块的配置元数据
     * @return 配置项列表
     */
    private List<ConfigurationField> load() {
        Map<String, ConfigurationField> merged = new LinkedHashMap<>();
        Map<String, String> types = new HashMap<>();
        Map<String, Object> instances = new HashMap<>();
        Set<String> fileOnly = new HashSet<>();

        // 核心与插件的元数据都来自这一条类路径
        try {
            Resource[] resources = new PathMatchingResourcePatternResolver(metadataClassLoader)
                    .getResources(METADATA_LOCATION);

            for (Resource resource : resources) {
                try {
                    if (PluginCompatibilityGuard.skipsResource(beanFactory, resource)) {
                        continue;
                    }
                    try (InputStream stream = resource.getInputStream()) {
                        parse(new String(stream.readAllBytes(), StandardCharsets.UTF_8), merged, types, instances, fileOnly);
                    }
                } catch (Exception e) {
                    log.debug("解析配置元数据 {} 失败: {}", resource, e.getMessage());
                }
            }
        } catch (Exception e) {
            log.error("加载核心配置元数据失败", e);
        }

        mergeExternalFields(merged);

        // 字段表本身按名字排序，这是它的规范顺序（找一项、比两份表都按这个来）。
        // 界面上的先后不在这里定：设置页按「哪一段的 → 代码里怎么写的」排，
        // 见 ConfigUiController#schema 与 ConfigurationLabelResolver#getOrders
        List<ConfigurationField> result = new ArrayList<>(merged.values());
        result.sort(Comparator.comparing(ConfigurationField::name));

        this.knownTypes = Map.copyOf(types);
        this.fileOnlyKeys = Set.copyOf(fileOnly);

        log.info("配置界面已加载 {} 个可配置项, 另有 {} 个配置项可参与保存前校验", result.size(), types.size());

        return result;
    }

    /**
     * 解析单个元数据文件
     * @param content 文件内容
     * @param merged 合并结果
     */
    private void parse(String content, Map<String, ConfigurationField> merged, Map<String, String> types,
                       Map<String, Object> instances, Set<String> fileOnly) {
        JSONArray properties = JSON.parseObject(content).getJSONArray("properties");
        if (properties == null) {
            return;
        }

        for (int i = 0; i < properties.size(); i++) {
            JSONObject property = properties.getJSONObject(i);

            String name = property.getString("name");
            if (name == null) {
                continue;
            }

            String type = property.getString("type");

            // 类型表不做前缀过滤：使用者能在「配置文件」页签改到框架自身的配置项，
            // 那些同样写错就起不来，校验必须覆盖
            if (type != null) {
                types.putIfAbsent(name, type);
            }

            if (VISIBLE_PREFIXES.stream().noneMatch(name::startsWith)) {
                continue;
            }

            // 已废弃的配置项不在界面中展示，避免误导使用者
            if (property.containsKey("deprecated") || property.containsKey("deprecation")) {
                continue;
            }

            String sourceType = property.getString("sourceType");
            if (isFileOnly(sourceType, name)) {
                fileOnly.add(name);
            }

            Object defaultValue = property.get("defaultValue");
            if (defaultValue == null && isPlainList(type)) {
                defaultValue = listDefault(sourceType, name, instances);
            }

            merged.put(name, new ConfigurationField(name, type,
                    cleanDescription(property.getString("description")), defaultValue));
        }
    }

    private boolean isFileOnly(String sourceType, String name) {
        if (sourceType == null) {
            return false;
        }
        try {
            Class<?> type = Class.forName(sourceType, false, metadataClassLoader);
            Field field = configurationField(type, name);
            return field != null && field.isAnnotationPresent(ConfigFileOnly.class);
        } catch (ClassNotFoundException | RuntimeException | LinkageError e) {
            log.debug("读取配置项 {} 的文件专用标注失败: {}", name, e.toString());
            return false;
        }
    }

    /**
     * 是不是设置页上每行一项的那种列表（元素为文字、数字这类简单值）
     */
    private static boolean isPlainList(String type) {
        return "list".equals(new ConfigurationField("", type, null, null).widget());
    }

    /**
     * 读不到默认值时记下的占位，免得同一个类每一项都重试一遍
     */
    private static final Object UNREADABLE = new Object();

    /**
     * 列表项的默认值：照配置类里那个字段的初值取
     * <p>
     * 编译期元数据只认写成字面量的默认值。列表一律写成 {@code new ArrayList<>(List.of(...))}
     * 这类调用，元数据里那一栏就是空的，设置页于是把「默认只放行本机」画成一个空框，
     * 「恢复默认」还会把框清空。这里新建一份配置对象，读那个字段此刻装着的值，
     * 与程序没写这一项时真用的是同一份。读不到（没有无参构造、找不到字段、元素不是简单值）
     * 就照旧不给，不编一个出来。
     * @param sourceType 元数据里这一项所在的类
     * @param name 配置项名，取最后一段对字段名
     * @param instances 本次加载里已建过的配置对象，按类名
     * @return 各元素的文字，读不到为 null
     */
    private Object listDefault(String sourceType, String name, Map<String, Object> instances) {
        if (sourceType == null) {
            return null;
        }
        Object instance = instances.computeIfAbsent(sourceType, this::instantiate);
        if (instance == UNREADABLE) {
            return null;
        }
        Field field = configurationField(instance.getClass(), name);
        if (field == null) {
            return null;
        }
        try {
            field.setAccessible(true);
            return plainItems(field.get(instance));
        } catch (RuntimeException | ReflectiveOperationException e) {
            log.debug("读取配置项 {} 的默认值失败: {}", name, e.getMessage());
            return null;
        }
    }

    private static Field configurationField(Class<?> sourceType, String name) {
        String segment = name.substring(name.lastIndexOf('.') + 1);
        for (Class<?> type = sourceType; type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())
                        && ConfigurationPropertyFields.toKebab(field.getName()).equals(segment)) {
                    return field;
                }
            }
        }
        return null;
    }

    private Object instantiate(String sourceType) {
        try {
            Constructor<?> constructor = Class.forName(sourceType, true, metadataClassLoader).getDeclaredConstructor();
            constructor.setAccessible(true);
            return constructor.newInstance();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            log.debug("新建配置类 {} 以读取默认值失败: {}", sourceType, e.toString());
            return UNREADABLE;
        }
    }

    /**
     * 列表、集合或数组里的简单值逐个转成文字；有一个不是简单值就不给
     */
    private static List<String> plainItems(Object value) {
        if (value == null) {
            return null;
        }
        Collection<?> items;
        if (value instanceof Collection<?> collection) {
            items = collection;
        } else if (value.getClass().isArray()) {
            List<Object> elements = new ArrayList<>();
            for (int i = 0; i < Array.getLength(value); i++) {
                elements.add(Array.get(value, i));
            }
            items = elements;
        } else {
            return null;
        }
        List<String> result = new ArrayList<>();
        for (Object item : items) {
            if (!(item instanceof CharSequence || item instanceof Number || item instanceof Boolean
                    || item instanceof Character || item instanceof Enum<?>)) {
                return null;
            }
            result.add(item instanceof Enum<?> constant ? constant.name() : item.toString());
        }
        return List.copyOf(result);
    }

    /**
     * 把界面额外展示的框架配置项并入
     * <p>
     * 放在最后覆盖式写入：这几项的说明是自己写的中文，讲的是「配了它 NovaBot 会多出什么」，
     * 比框架自带的英文说明更有用，因此即使框架元数据里也有同名项，也以此处为准。
     */
    private void mergeExternalFields(Map<String, ConfigurationField> merged) {
        for (ConfigurationField field : ExternalConfigurationFields.fields()) {
            merged.put(field.name(), field);
        }
    }

    /**
     * 段界。Javadoc 的第一句常常不带句号，后面用这个标签另起一段；
     * 标签若直接删掉，两段就只剩一个空格，读起来像一句。
     */
    private static final Pattern FIRST_PARAGRAPH = Pattern.compile("<p\\b[^>]*>", Pattern.CASE_INSENSITIVE);

    /**
     * 清理配置项说明
     * <p>
     * 元数据中的说明直接取自 Javadoc，含有 &lt;p&gt; 等 HTML 标签与 {@code @link}、
     * {@code @code} 等内联标记，直接展示在界面上会出现标签文本与全限定类名。
     * 第一段末尾没有句号时先补上，再接后文，读出来是两句。
     * 本仓自己的说明写成纯文本，不依赖这里的清理；这段转换留着给外部插件的说明兜底。
     * 星号和反引号照原样保留——界面按纯文本显示，写说明的人写什么，使用者看到的就是什么。
     * @param description 原始说明
     * @return 清理后的说明
     */
    // 包级可见而非私有：说明文字的清理规则直接决定界面观感，值得单独覆盖，
    // 而走公开入口需要构造完整的元数据文件，代价与收益不成比例
    String cleanDescription(String description) {
        if (description == null) {
            return null;
        }
        Matcher paragraph = FIRST_PARAGRAPH.matcher(description);
        if (!paragraph.find()) {
            return plain(description);
        }
        String head = plain(description.substring(0, paragraph.start()));
        String body = plain(description.substring(paragraph.end()));
        if (head.isEmpty()) {
            return body;
        }
        if (body.isEmpty()) {
            return head;
        }
        if (!endsWithSentencePunctuation(head)) {
            head = head + "。";
        }
        return head + body;
    }

    /**
     * 去掉标签与内联标记，收成一行可读的纯文本
     * <p>
     * 星号与反引号不做处理：界面按纯文本显示，说明里写了它们，使用者就该看到它们。
     */
    private static String plain(String description) {
        return description
                .replaceAll("<[^>]+>", "")
                // {@code X} / {@literal X} 取其内容
                .replaceAll("\\{@(?:code|literal)\\s+([^}]*)}", "$1")
                // {@link 目标 说明文字} 取说明文字，必须先于下一条，否则会被当成无说明的形式处理
                .replaceAll("\\{@(?:link|linkplain)\\s+[^}\\s]+\\s+([^}]*)}", "$1")
                // {@link 目标} 取目标本身
                .replaceAll("\\{@(?:link|linkplain|value)\\s+([^}]*)}", "$1")
                // 全限定类名只保留简单名：使用者不关心包路径
                .replaceAll("(?<![\\w.])(?:[a-z][\\w]*\\.)+([A-Z][\\w]*)", "$1")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
                .replaceAll("[ \\t]+", " ")
                .strip();
    }

    private static boolean endsWithSentencePunctuation(String text) {
        char last = text.charAt(text.length() - 1);
        // 冒号分号也算段界：以它们结尾的首段接后文本来就读得通，补「。」会读成「：。」
        return "。！？.!?…：；:;".indexOf(last) >= 0;
    }

    /**
     * 一个可配置项
     *
     * @param name 配置项名，例如 novabot.bilibili.dynamic.draw-logo
     * @param type 配置项的 Java 类型全限定名
     * @param description 配置项说明，取自 Javadoc
     * @param defaultValue 默认值
     */
    public record ConfigurationField(String name, String type, String description, Object defaultValue) {
        /**
         * 类型是不是布尔
         * <p>
         * 单拎出来是为了让「什么算布尔」<b>只有一份定义</b>：界面按它把字段渲染成开关，
         * {@link SensitiveFields} 按它决定这一项不必遮。两处各写各的一旦分家，
         * 就会重演「控件是开关、值却被遮成占位值，于是开关恒显已关闭」那种病。
         * @param type 配置项的 Java 类型全限定名，可为 null
         * @return 是否为布尔类型
         */
        public static boolean isBoolean(String type) {
            return "java.lang.Boolean".equals(type) || "boolean".equals(type);
        }

        /**
         * 推断供界面使用的控件类型
         * @return 控件类型：boolean、integer、number、list、complex、string
         */
        public String widget() {
            if (type == null) {
                return "string";
            }

            if (isBoolean(type)) {
                return "boolean";
            }
            if (type.equals("java.lang.Integer") || type.equals("int")
                    || type.equals("java.lang.Long") || type.equals("long")) {
                return "integer";
            }
            if (type.equals("java.lang.Double") || type.equals("double")
                    || type.equals("java.lang.Float") || type.equals("float")) {
                return "number";
            }
            if (type.startsWith("java.util.List") || type.startsWith("java.util.Set") || type.endsWith("[]")) {
                // 元素为自定义类型的列表结构复杂，界面无法用简单控件表达，
                // 标记为只读并引导使用者到配置文件页签编辑，避免出现「改了界面却不生效」的假象
                return type.contains("org.frostnova.nova.") ? "complex" : "list";
            }
            // 映射类型同样无法用单行输入表达。此前落进了下面的 string 分支，界面会给出一个
            // 普通文本框，填进去的内容既不会生效也不会报错——这正是上面要避免的那种假象
            if (type.startsWith("java.util.Map")) {
                return "complex";
            }

            return "string";
        }
    }
}
