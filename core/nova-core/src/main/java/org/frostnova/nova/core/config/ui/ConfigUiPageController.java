package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.page.ConsolePages;
import org.frostnova.nova.core.config.ui.vocab.ConsoleVocabularies;
import org.frostnova.nova.core.plugin.console.ConsolePageProvider;
import org.frostnova.nova.core.plugin.console.ConsolePageSlot;
import org.frostnova.nova.core.plugin.console.ConsolePaths;
import org.frostnova.nova.core.plugin.console.ConsoleVocabulary;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.info.BuildProperties;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 控制台页面、静态资源，以及插件申报的页面清单与人话词
 * <p>
 * 页面里写出的资源地址与带版本的资源核对版本用的是同一个值（{@link #assetVersion()}），
 * 因此页面与资源的处理方法放在同一个类里。
 */
@Slf4j
@RestController
@RequestMapping(ConsolePaths.BASE_PATH)
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiPageController {
    /**
     * 允许的静态资源文件名
     * <p>
     * 只接受字母数字、下划线、连字符与一个扩展名。**不含点号序列**，
     * 因此 {@code ../} 这类路径穿越根本匹配不上——把请求路径映射到类路径资源时，
     * 校验必须写成白名单，写成黑名单迟早会漏。
     */
    private static final Pattern ASSET_NAME = Pattern.compile("[A-Za-z0-9_-]+\\.[A-Za-z0-9]+");

    /**
     * 静态资源的扩展名到内容类型的映射，未列出的扩展名一律不提供
     */
    private static final Map<String, MediaType> ASSET_TYPES = Map.of(
            "css", MediaType.valueOf("text/css;charset=UTF-8"),
            "js", MediaType.valueOf("text/javascript;charset=UTF-8"),
            "svg", MediaType.valueOf("image/svg+xml;charset=UTF-8"));

    /**
     * 各插件注册的控制台页面
     * <p>
     * 与登录能力同形，用 ObjectProvider 取：页面来自插件，而插件的 Bean 定义由
     * BeanDefinitionRegistryPostProcessor 注册，延迟解析才不受注册与注入的先后顺序影响。
     */
    private final ObjectProvider<ConsolePageProvider> pageProviders;

    /**
     * 各插件申报的控制台人话词
     * <p>
     * 与页面同形，用 ObjectProvider 取：词来自插件，而插件的 Bean 定义由
     * BeanDefinitionRegistryPostProcessor 注册，延迟解析才不受注册与注入的先后顺序影响。
     * 核心自身零实现，没有插件时得到空表。
     */
    private final ObjectProvider<ConsoleVocabulary> vocabProviders;

    /**
     * 构建信息，版本号从这里来
     * <p>
     * 用 ObjectProvider 取：这个 Bean 由 build-info 生成的属性文件撑着，
     * 从源码直接跑时它不存在。直接注入的话，控制台会在「没打过包」的环境里整个起不来——
     * 而那正是开发时最常见的跑法。
     */
    private final ObjectProvider<BuildProperties> buildProperties;

    private final NovaCoreProperties properties;

    /** 未经打包直接运行时，每次启动使用独立的资源地址。 */
    private final String developmentAssetVersion = UUID.randomUUID().toString();

    private String assetVersion() {
        BuildProperties build = buildProperties.getIfAvailable();
        return build != null && build.getTime() != null
                ? Long.toString(build.getTime().toEpochMilli()) : developmentAssetVersion;
    }

    public ConfigUiPageController(ObjectProvider<ConsolePageProvider> pageProviders,
                                  ObjectProvider<ConsoleVocabulary> vocabProviders,
                                  ObjectProvider<BuildProperties> buildProperties,
                                  NovaCoreProperties properties) {
        this.pageProviders = pageProviders;
        this.vocabProviders = vocabProviders;
        this.buildProperties = buildProperties;
        this.properties = properties;
    }

    /**
     * 配置界面页面
     * <p>
     * 页面里的地址按部署前缀写好再吐，前缀只取本程序的配置，见 {@link ConfigUiPrefix}
     * @param request 请求，只用来取 servlet 上下文
     * @return 页面内容
     * @throws IOException 读取页面资源失败时抛出
     */
    @GetMapping(produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> page(HttpServletRequest request) throws IOException {
        try (var stream = new ClassPathResource("config-ui/index.html").getInputStream()) {
            return ResponseEntity.ok()
                    .contentType(MediaType.valueOf("text/html;charset=UTF-8"))
                    .cacheControl(CacheControl.noStore())
                    .body(ConfigUiPrefix.render(ConfigUiLoadingPage.withPalette(
                                    new String(stream.readAllBytes(), StandardCharsets.UTF_8)),
                            ConfigUiPrefix.of(request)).replace("{{nova-asset-version}}",
                            ConfigUiPrefix.attribute(assetVersion())));
        }
    }

    /** 控制台地址末尾带斜杠时转到首页，不指定片段以保留浏览器中的页面位置。 */
    @GetMapping("/")
    public ResponseEntity<Void> redirectPage(HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, ConfigUiPrefix.consolePath(request))
                .build();
    }

    /**
     * 配置界面的静态资源
     * <p>
     * 界面拆成多个文件之后需要这个出口。它与页面走同一个安全过滤器：
     * 地址栏里带过一次令牌后过滤器会写下 Cookie，浏览器取这些子资源时自动携带，
     * 因此不需要在每个资源地址上再挂令牌。
     * <p>
     * <b>文件名必须严格校验。</b>这个方法把请求路径直接映射到类路径资源，
     * 放任 {@code ../} 进来等于把整个 jar 的内容开放出去。此处只接受
     * 「字母数字、下划线、连字符 + 已知扩展名」，不做任何路径拼接以外的解释。
     * @param name 资源文件名
     * @return 资源内容，不存在或文件名非法时返回 404
     */
    @GetMapping("/assets/{name}")
    public ResponseEntity<byte[]> asset(@PathVariable String name) {
        return asset(name, CacheControl.noCache());
    }

    /** 旧页面请求的版本也端出当前内容，但只给匹配当前构建的地址长期私有缓存。 */
    @GetMapping("/assets/{version}/{name}")
    public ResponseEntity<byte[]> versionedAsset(@PathVariable String version, @PathVariable String name) {
        return asset(name, version.equals(assetVersion())
                ? CacheControl.maxAge(Duration.ofDays(365)).cachePrivate().immutable() : CacheControl.noCache());
    }

    private ResponseEntity<byte[]> asset(String name, CacheControl cacheControl) {
        if (!ASSET_NAME.matcher(name).matches()) {
            log.warn("配置界面拒绝了非法的静态资源名: {}", name);
            return ResponseEntity.notFound().build();
        }

        MediaType type = ASSET_TYPES.get(name.substring(name.lastIndexOf('.') + 1));
        if (type == null) {
            return ResponseEntity.notFound().build();
        }

        ClassPathResource resource = new ClassPathResource("config-ui/" + name);
        if (!resource.exists()) {
            return pageScript(name, type, cacheControl);
        }

        try (var stream = resource.getInputStream()) {
            return ResponseEntity.ok()
                    .contentType(type)
                    .cacheControl(cacheControl)
                    .body(stream.readAllBytes());
        } catch (IOException e) {
            log.error("读取配置界面静态资源 {} 失败", name, e);
            return ResponseEntity.notFound().build();
        }
    }

    /**
     * 插件带来的页面脚本
     * <p>
     * 与核心自己的静态资源走同一个地址前缀，因此插件页里的 {@code import './core.js'}
     * 解析出来仍是核心那一份——<b>换个前缀就得让每个插件去拼绝对路径</b>，
     * 而那种路径一旦写错，表现是页面某一块静默地不出现。
     * <p>
     * 只按<b>已登记的主脚本与附属脚本</b>精确匹配（{@code script ∪ assets}），
     * 取资源用的是该插件自己的类加载器：插件在独立的类加载器里，核心这一侧看不见它 jar
     * 里的东西。名字不匹配就是 404，因此这条路只开放插件自报的那几个文件，
     * jar 里的其余内容一概取不到。
     * @param name 脚本文件名
     * @param type 内容类型
     * @param cacheControl 由请求地址的版本决定的缓存策略
     * @return 脚本内容，未登记或读取失败时返回 404
     */
    private ResponseEntity<byte[]> pageScript(String name, MediaType type, CacheControl cacheControl) {
        Optional<ConsolePageProvider> page = ConsolePages.byScript(pageProviders.orderedStream().toList(), name);
        if (page.isEmpty()) {
            return ResponseEntity.notFound().build();
        }

        try (InputStream stream = page.get().getClass().getClassLoader()
                .getResourceAsStream(ConsolePages.SCRIPT_ROOT + name)) {
            if (stream == null) {
                log.error("控制台页面 {} 登记的脚本 {} 不在插件资源里", page.get().id(), name);
                return ResponseEntity.notFound().build();
            }

            return ResponseEntity.ok()
                    .contentType(type)
                    .cacheControl(cacheControl)
                    .body(stream.readAllBytes());
        } catch (IOException e) {
            log.error("读取控制台页面脚本 {} 失败", name, e);
            return ResponseEntity.notFound().build();
        }
    }

    /**
     * 插件注册的控制台页面
     * <p>
     * 界面据此长出页签与页面容器，再按 script 去取各自的脚本。核心的界面文件里因此
     * 一个平台的名字也没有：装了哪些平台，是运行时才知道的事。
     * <p>
     * {@code slot} 是这一页挂在哪儿：连接页上的一张卡、设置页「高级」下的一张子页、
     * 与内置页并列的一整页、首页一张卡，或向导步骤。由插件自己申报——核心不认识任何一个具体平台，
     * 也就无从判断某一页该摆在哪一处。
     * @return 页面清单
     */
    @GetMapping("/api/pages")
    public JSONObject pages() {
        JSONObject result = new JSONObject();
        result.put("success", true);

        JSONArray pages = new JSONArray();
        for (ConsolePages.RegisteredPage entry : ConsolePages.registered(pageProviders.orderedStream().toList())) {
            ConsolePageProvider page = entry.provider();
            if (ConfigUiAccess.memberAccount() != null && (!page.memberAccessible()
                    || entry.slot() == ConsolePageSlot.LINKS || entry.slot() == ConsolePageSlot.SETTINGS)) continue;
            JSONObject item = new JSONObject();
            item.put("id", entry.id());
            item.put("displayName", page.displayName());
            item.put("script", page.script());
            item.put("order", entry.order());
            // 导航入口上那个图标，只有壳里面的形状：外壳由界面统一套，插件改不动笔画。
            // 过关口的是这一串本身，不合规的在这里就退成空串（界面照空串画中性缺省图标），
            // 而这一页照常在清单里——「图标写坏了所以整页从导航上消失」比没有图标更坏
            item.put("icon", ConsolePages.icon(page));
            // 枚举名一律小写，与界面上各落点一一对应；直接吐枚举名会把 Java 的书写习惯
            // 泄进接口，换个实现语言就得跟着改
            item.put("slot", entry.slot().name().toLowerCase(Locale.ROOT));
            if (!entry.parent().isEmpty()) item.put("parent", entry.parent());
            if (page.botLink()) item.put("botLink", true);
            pages.add(item);
        }

        result.put("pages", pages);
        JSONArray navLinks = new JSONArray();
        for (var link : properties.getConfigUi().navigationLinks()) {
            navLinks.add(JSONObject.of("name", link.name(), "url", link.url()));
        }
        result.put("navLinks", navLinks);
        if (ConfigUiAccess.memberAccount() != null) {
            List<String> accessible = new ArrayList<>(List.of("home"));
            for (Object value : pages) {
                JSONObject page = (JSONObject) value;
                if ("top".equals(page.getString("slot"))) accessible.add(page.getString("id"));
            }
            result.put("accessiblePages", accessible);
        }
        return result;
    }

    /**
     * 插件申报的控制台人话词
     * <p>
     * 界面据此把中性兜底换成带平台名的那一版。核心自身零实现，没有插件时
     * {@code terms} 是空表，前端继续用中性词，不报错。
     * @return 词表
     */
    @GetMapping("/api/vocab")
    public JSONObject vocab() {
        JSONObject result = new JSONObject();
        JSONObject terms = new JSONObject();
        terms.putAll(ConsoleVocabularies.merge(vocabProviders.orderedStream().toList()));
        result.put("terms", terms);
        return result;
    }
}
