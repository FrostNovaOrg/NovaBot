package org.frostnova.nova.core.config.ui;

import ch.qos.logback.classic.Level;
import org.frostnova.nova.core.plugin.console.ConfigurationGroup;
import org.frostnova.nova.core.plugin.console.ConfigurationKeyAliasContributor;
import org.frostnova.nova.core.plugin.console.ConsolePaths;
import org.frostnova.nova.core.plugin.console.RuntimeConfigurationApplierContributor;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigLevel;
import org.frostnova.nova.core.plugin.config.ConfigFormat;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.config.ui.auth.oidc.OidcClient;
import org.frostnova.nova.core.config.ui.auth.oidc.OidcException;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.converter.LogLevelConverter;
import org.frostnova.nova.core.plugin.account.BotConnectionTester;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 配置界面接口
 * <p>
 * 界面所需的字段表来自编译期生成的配置元数据，当前值与保存动作直接作用于 application.yml，
 * 因此界面与配置文件始终一致：不存在界面上有而配置文件里没有的字段，也不存在改了界面而文件未变的情况。
 */
@Slf4j
@RestController
@RequestMapping(ConsolePaths.BASE_PATH)
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiController {
    /**
     * 从说明里抽出单位。单位不进名字，界面在输入框旁单独显示。
     */
    private static final Pattern UNIT_IN_DESCRIPTION = Pattern.compile("单位：([^；，。\\s）]+)");
    private static final Set<String> LOG_LEVEL_KEYS = Set.of("novabot.core.log.console", "novabot.core.log.file");
    private static final LogLevelConverter LOG_LEVEL_CONVERTER = new LogLevelConverter();

    private final ConfigurationMetadataService metadataService;

    private final ConfigurationFileService fileService;

    private final NovaCoreProperties properties;

    private final ConfigurationLevelResolver levelResolver;

    private final ConfigurationLabelResolver labelResolver;

    private final ConfigurationEffectResolver effectResolver;

    private final ConfigurationDangerResolver dangerResolver;

    /**
     * 保存之后把能即时生效的那几项落到运行中的程序上，并记着还欠一次重启的是哪些
     */
    private final RuntimeConfigurationApplier runtimeApplier;

    private final ObjectProvider<BotConnectionTester> connectionTesters;

    private final ConfigurationGroups groupTable;

    /**
     * 各插件申报的配置键改名别名
     * <p>
     * 与分组前缀同形，用 ObjectProvider 取：别名来自插件，而插件的 Bean 定义由
     * BeanDefinitionRegistryPostProcessor 注册，延迟解析才不受注册与注入的先后顺序影响。
     */
    private final ObjectProvider<ConfigurationKeyAliasContributor> aliasContributors;

    /**
     * 登录能力。首页待办要答「这台控制台上没上锁」
     */
    private final ConfigUiAuthService authService;

    @Autowired
    public ConfigUiController(ConfigurationMetadataService metadataService,
                              ConfigurationFileService fileService,
                              NovaCoreProperties properties,
                              ConfigurationLevelResolver levelResolver,
                              ConfigurationLabelResolver labelResolver,
                              ConfigurationEffectResolver effectResolver,
                              ConfigurationDangerResolver dangerResolver,
                              RuntimeConfigurationApplier runtimeApplier,
                              ObjectProvider<BotConnectionTester> connectionTesters,
                              ConfigUiAuthService authService,
                              ConfigurationGroups groupTable,
                              ObjectProvider<ConfigurationKeyAliasContributor> aliasContributors) {
        this.authService = authService;
        this.effectResolver = effectResolver;
        this.dangerResolver = dangerResolver;
        this.runtimeApplier = runtimeApplier;
        this.groupTable = groupTable;
        this.aliasContributors = aliasContributors;
        this.levelResolver = levelResolver;
        this.labelResolver = labelResolver;
        this.connectionTesters = connectionTesters;
        this.metadataService = metadataService;
        this.fileService = fileService;
        this.properties = properties;
    }

    /**
     * 配置项字段表
     * <p>
     * 字段来自各模块编译期生成的配置元数据，包含类型、默认值与取自 Javadoc 的中文说明。
     * <p>
     * 分组不再按配置键的前缀自动切（那样切出来的是<b>程序的结构</b>，二十余组，
     * 使用者要办一件事得先猜它归哪个类管），而是按 {@link ConfigurationGroups} 那张表
     * 落到「要办的事」上：常用七组在前，工程用的两组标了 {@code advanced}、整组算高级；
     * 其余组里每一项另带 {@code level}，界面据此把标了高级的项也收进高级。
     * 一条前缀也匹配不上的配置项<b>不会被塞进任何一组</b>——它的 {@code group} 为空，
     * 构建期那道判据会点名，而不是让它安静地待在一个「其他」里。
     * @return 按分组组织的字段表
     */
    @GetMapping("/api/schema")
    public JSONObject schema() {
        Map<String, ConfigLevel.Level> levels = levelResolver.getLevels();
        Map<String, String> labels = labelResolver.getLabels();
        Map<String, ConfigurationLabelResolver.Summary> summaries = labelResolver.getSummaries();
        Map<String, ConfigFormat.Format> formats = labelResolver.getFormats();
        Map<String, List<String>> choices = labelResolver.getChoices();
        Map<String, Map<String, String>> choiceLabels = labelResolver.getChoiceLabels();
        Map<String, ConfigEffect.Effect> effects = effectResolver.getEffects();
        Map<String, ConfigurationDangerResolver.Danger> dangers = dangerResolver.getDangers();

        Map<ConfigurationGroup, JSONArray> buckets = new LinkedHashMap<>();
        groupTable.all().forEach(group -> buckets.put(group, new JSONArray()));
        JSONArray orphans = new JSONArray();

        // 连接卡上的开关只在那里编辑，设置页不再生成第二个控件。
        String channelKey = botChannel().map(BotConnectionTester.ChannelSwitch::key).orElse("");
        Set<String> fileOnlyKeys = metadataService.getFileOnlyKeys();
        for (ConfigurationMetadataService.ConfigurationField field : metadataService.getFields()) {
            if (field.name().equals(channelKey) || fileOnlyKeys.contains(field.name())) continue;
            ConfigurationGroup group = groupTable.groupOf(field.name());

            JSONObject item = new JSONObject();
            item.put("name", field.name());
            item.put("label", labels.getOrDefault(field.name(),
                    field.name().substring(field.name().lastIndexOf('.') + 1)));
            item.put("widget", field.widget());
            boolean duration = DurationSetting.matchesType(field.type());
            String description = duration ? DurationSetting.withExample(field.description()) : field.description();
            item.put("description", description);
            // 标了短说明的项：行内只摆这一句，整段说明（details 为真时）进问号。
            // 没标的两栏都是 null，界面照旧在行内摆整段——插件不标也不少一个字
            ConfigurationLabelResolver.Summary summary = summaries.get(field.name());
            item.put("summary", summary == null ? null
                    : duration ? DurationSetting.withExample(summary.text()) : summary.text());
            item.put("help", summary == null || !summary.details() ? null : description);
            // 值的种类（一天里的时刻、文件位置）。界面据此换控件或换字体，不另记一张键名表
            ConfigFormat.Format format = formats.get(field.name());
            item.put("format", format == null ? null : format.name());
            // 只认几种写法的项：界面摆两项选择而不是自由文本框，存的仍是原来那几个字
            List<String> markedChoices = choices.get(field.name());
            item.put("choices", markedChoices == null ? null : new JSONArray(markedChoices));
            item.put("choiceLabels", choiceLabels.get(field.name()));
            item.put("unit", unitOf(field.description()));
            // 未配置日志级别时，下拉框沿用 logback.xml 的生效值。
            item.put("defaultValue", LOG_LEVEL_KEYS.contains(field.name()) ? Level.INFO.toString() : field.defaultValue());
            // 未标注的一律按高级处理：新增配置项默认收进高级区，避免常用区随时间不断膨胀
            item.put("level", levels.getOrDefault(field.name(), ConfigLevel.Level.ADVANCED).name());
            // 生效时机没有默认值可取。这里回 null 而不是补一个「重启生效」：
            // 补上之后这一格就再也不会是空的，「没人标过」这件事在接口上永远看不出来。
            // 界面拿到 null 时按需重启显示，那是显示上的兜底，不是把答案编出来
            ConfigEffect.Effect effect = effects.get(field.name());
            item.put("effect", effect == null ? null : effect.name());
            item.put("sensitive", SensitiveFields.isSensitive(field.name(), field.type()));
            // 归不了组的同样带这一栏，值为 null。省掉它的话，界面分不出「没归组」与「后端是旧版」
            item.put("group", group == null ? null : group.id());

            // 「改到这一档要先问一句」跟着配置项自己走，界面上没有一张写死的危险项清单：
            // 那张清单只能由核心来写，而其中有些项属于插件——核心不该认识它们
            ConfigurationDangerResolver.Danger danger = dangers.get(field.name());
            if (danger != null) {
                JSONObject warning = new JSONObject();
                warning.put("value", danger.value());
                warning.put("title", danger.title());
                warning.put("consequence", danger.consequence());
                item.put("danger", warning);
            }

            if (group == null) {
                orphans.add(item);
            } else {
                item.put("order", buckets.get(group).size());
                buckets.get(group).add(item);
            }
        }

        // 组内按「哪一段的 → 代码里怎么写的」排，不按配置键的字母序：
        // 字母序会把「静音时段 · 结束」排到「开始」前面，
        // 也会把推送组的开关挤到第四——人找一项看的是它管什么，不是键名怎么拼
        Map<String, Integer> orders = labelResolver.getOrders();
        Map<ConfigurationGroup, JSONArray> ordered = new LinkedHashMap<>();
        buckets.forEach((group, items) -> ordered.put(group, byMeaning(items, groupTable, orders)));
        JSONArray orderedOrphans = byMeaning(orphans, groupTable, orders);

        JSONArray groups = new JSONArray();
        ordered.forEach((group, items) -> {
            JSONObject node = new JSONObject();
            node.put("group", group.id());
            node.put("title", group.title());
            node.put("description", group.description());
            node.put("advanced", group.advanced());
            node.put("order", groupTable.orderOf(group));
            // 「这一组改了都要重启」是现算的，不是表上写死的一格：某一项改成即时生效之后，
            // 组标题上那枚牌子会自己消失，而写死的那一格只会继续说着改之前的事
            node.put("allRestart", !items.isEmpty() && items.stream()
                    .noneMatch(item -> ConfigEffect.Effect.IMMEDIATE.name()
                            .equals(((JSONObject) item).getString("effect"))));
            node.put("fields", items);
            groups.add(node);
        });

        JSONObject result = new JSONObject();
        result.put("success", true);
        result.put("groups", groups);
        // 归不了组的单列一栏而不是并进某一组：并进去之后界面照样显示，
        // 于是「这一项还没人给它安排位置」这件事在跑起来的程序上再也看不见
        result.put("ungrouped", orderedOrphans);
        return result;
    }

    /**
     * 组内的先后：先看这项属于哪一段（前缀在分组表里的登记次序），再看代码里怎么写的（声明次序），
     * 同一处声明的按配置键兜底
     * @param items 这一组的项
     * @param groupTable 分组表，取前缀档号
     * @param orders 声明次序
     * @return 排好序的项，{@code order} 一栏按排好的先后重写
     */
    private static JSONArray byMeaning(JSONArray items, ConfigurationGroups groupTable,
            Map<String, Integer> orders) {
        List<JSONObject> sorted = new ArrayList<>();
        for (Object item : items) {
            sorted.add((JSONObject) item);
        }
        sorted.sort(Comparator
                .comparingInt((JSONObject item) -> groupTable.rankOf(item.getString("name")))
                .thenComparingInt(item -> orders.getOrDefault(item.getString("name"), Integer.MAX_VALUE))
                .thenComparing(item -> item.getString("name")));
        JSONArray result = new JSONArray();
        for (int i = 0; i < sorted.size(); i++) {
            JSONObject item = sorted.get(i);
            item.put("order", i);
            result.add(item);
        }
        return result;
    }

    /**
     * 从说明原文抽出单位。抽不到则没有单位，不改说明本身。
     * @param description 配置项说明
     * @return 单位，没有则为 null
     */
    static String unitOf(String description) {
        if (description == null) {
            return null;
        }
        Matcher matcher = UNIT_IN_DESCRIPTION.matcher(description);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * 当前配置值，取自 application.yml
     * <p>
     * 改过名的配置键要按<b>程序实际生效的那个值</b>回给界面，而不是按现行键在文件里查得到什么：
     * 只写旧位置的既有部署，现行键一个也查不到，界面就会显示默认值，而程序正按旧位置的值在跑
     * （见 {@link ConfigurationKeyAliases}）。落回旧位置的项另附一张来源表，界面据此标出来。
     * @return 键值映射，附落回旧位置的项及其来源
     */
    @GetMapping("/api/values")
    public JSONObject values() {
        JSONObject result = new JSONObject();

        try {
            result.put("success", true);
            Map<String, String> values = fileService.read();
            LOG_LEVEL_KEYS.forEach(key -> values.computeIfPresent(key, (ignored, value) -> logLevelText(value)));
            ConfigUiAgreement.hideStaleActor(values);
            String backupKeepKey = "novabot.core.config-ui.backup-keep";
            if (values.containsKey(backupKeepKey)) {
                // 文件里可能写着越界值，程序按 1–100 生效。界面要显示生效值，
                // 不然看起来能留 500 份，实际只留 100。
                values.put(backupKeepKey, Integer.toString(properties.getConfigUi().getBackupKeep()));
            }
            // 先补旧位置再遮机密：补进来的项同样可能是机密，顺序反了就会漏出去
            result.put("legacy", aliases().resolve(values));
            result.put("fontTables", fontTables(values.get(PAINT_FONTS), System.getProperty("os.name")));
            // 手写成界面改不了的项（带换行的块标量、引到名单的别名……）：值照给，另附为什么不能改，
            // 设置页据此只读显示，不摆一个一改一存就把那种写法压扁的框
            result.put("locked", fileService.uiLocked());
            // 口令、令牌与密钥不出这道门：面板可能在直播画面里被打开。
            // 带上类型表，开关才不会因为名字里有 token 被遮成占位值——遮了它界面上就恒显「已关闭」
            Map<String, String> types = metadataService.getKnownTypes();
            result.put("values", SensitiveFields.mask(values, name -> typeOf(types, name)));
        } catch (IOException e) {
            log.error("读取配置文件失败", e);
            result.put("success", false);
            result.put("message", "读取配置文件失败: " + e.getMessage());
        }

        return result;
    }

    private static String logLevelText(String value) {
        try {
            Level level = LOG_LEVEL_CONVERTER.convert(value);
            return level == null ? value : level.toString();
        } catch (IllegalArgumentException invalid) {
            return value;
        }
    }

    /** 成图字体表的配置键 */
    private static final String PAINT_FONTS = "novabot.core.paint.fonts";

    /**
     * 成图字体表那一项的附注：存的是不是旧默认表，本系统默认表是哪张
     * <p>
     * 老实例的配置文件里存着旧版自动写进去的默认表，启动时已按未设处理，
     * 设置页却原样显示它。不说一声的话，使用者改一项再存，它就成了使用者自己的表，
     * 表情空白又回来了。按文件里的值判，与框里显示的是同一份；默认表取表为空时启动接上的那张。
     * @param stored 文件里的值，按行拼好的；没写这一项为 null
     * @param osName 操作系统名，取自 {@code os.name}
     * @return 键 → {pastDefault, defaults}
     */
    static JSONObject fontTables(String stored, String osName) {
        List<String> configured = stored == null || stored.isEmpty() ? List.of() : List.of(stored.split("\n"));
        JSONObject table = new JSONObject();
        table.put("pastDefault", NovaCoreProperties.isPastDefaultFonts(configured, osName));
        table.put("defaults", NovaCoreProperties.fontChain(List.of(), osName));
        JSONObject tables = new JSONObject();
        tables.put(PAINT_FONTS, table);
        return tables;
    }

    /**
     * 查一个配置项的 Java 类型
     * <p>
     * 写在旧位置的那一行按它对应的现行键去查：元数据里只有现行键，而两者是同一项配置
     * （见 {@link ConfigurationKeyAliases}）。查不到就返回 {@code null}，由调用方自己决定怎么办——
     * 机密遮蔽在类型未知时按名字判，也就是照旧遮住，往安全的方向失败。
     * @param types 元数据里的类型表
     * @param name 配置项完整路径
     * @return 类型全限定名，未知时为 {@code null}
     */
    private String typeOf(Map<String, String> types, String name) {
        if (types == null) {
            return null;
        }

        String type = types.get(name);
        return type != null ? type : types.get(aliases().currentName(name));
    }

    /**
     * 核心表与插件申报合并后的改名表。无插件时即核心表。
     * @return 合并后的别名表
     */
    private ConfigurationKeyAliases aliases() {
        return ConfigurationKeyAliases.of(aliasContributors.orderedStream().toList());
    }

    /**
     * 保存配置值到 application.yml
     * <p>
     * 界面上的字段名取自元数据，元数据里只有现行键，因此<b>写侧只会写现行键</b>：
     * 一个原本写在旧位置的配置项，被保存一次就等于迁到了新位置。
     * <b>旧位置那几行不删也不改</b>——删是替使用者改他自己的配置文件，理由见
     * {@link ConfigurationKeyAliases}。未在改名表里申报的旧位置不会被读取，多留几行也不会悄悄生效。
     * <p>
     * 写完之后还要多做一件事：把能即时生效的那几项落到运行中的程序上
     * （见 {@link RuntimeConfigurationApplier}），并如实告诉界面剩下哪几项还欠一次重启。
     * <b>此前这里一律回「重启后生效」</b>，于是「暂停推送」这种当场就管用的项也被说成要重启，
     * 有人为此重启了整个程序——而重启会把正在采集的场次打断。
     * <p>
     * <b>只收设置页认得的键。</b>元数据里没登记过的名字整批拒绝（400，回包写明是哪个键）——
     * 放过去就会在配置文件里凭空多一项，键名里再夹点结构字符还能改写文件本身。
     * 认证四项另有一道规范名拦截：宽松写法、大小写、别名一律认出来，不许从这里改口令或开启动令牌通道。
     * @param body 待保存的键值
     * @return 保存结果，含改动项数、其中需重启的项数与它们的键名；键名不认得时回 400
     */
    public ResponseEntity<JSONObject> save(Map<String, String> body) {
        return save(body, false);
    }

    /**
     * 保存配置值到 application.yml，见 {@link #save(Map)}
     * <p>
     * 有的取值能收，但存下去的后果使用者多半没想到（新的推送来源名单把本机挡在外面），
     * 插件为它申报了「存之前先问一句」（{@link RuntimeConfigurationApplierContributor#saveConfirmations()}）。
     * 没带 {@code confirmed=true} 时这一批一项都不写，回包里 {@code confirm} 一栏列出要问的话；
     * 界面问过、使用者点了确定，再带着它原样送一次。
     * @param body 待保存的键值
     * @param confirmed 使用者已经答应了那几句问话
     * @return 保存结果；要先问时 success 为 false、带 {@code confirm}，配置文件不动
     */
    @PostMapping("/api/values")
    public synchronized ResponseEntity<JSONObject> save(@RequestBody Map<String, String> body,
            @RequestParam(name = "confirmed", defaultValue = "false") boolean confirmed) {
        JSONObject result = new JSONObject();

        // 界面拿到的机密项是占位值，原样送回来的就是没改过的。不剔除的话，
        // 改了别的字段一起保存就会把占位值写进配置，口令、令牌与密钥当场全部失效。
        // 留空同样剔除：界面拿不到真值，框里不是遮点就是空，而空的含义是「这一项没动」——
        // 照提示留空保存反倒把已存的授权码删掉，正是本处要治的病
        Map<String, String> changes = new LinkedHashMap<>(body);
        Map<String, String> types = metadataService.getKnownTypes();
        // 显式清除先挑出来再剔「没动」：清除标记不是值，两样得分开，后挑会把它当没动剔掉
        Set<String> cleared = SensitiveFields.takeClears(changes, name -> typeOf(types, name));
        // 清除标记只认机密项：非机密项送上来这一串多半是手工构造的请求，整批拒绝并点名——
        // 放过去这一串（头尾还带着 NUL）就会当普通取值原样写进配置
        Set<String> misplaced = SensitiveFields.misplacedClears(changes, name -> typeOf(types, name));
        if (!misplaced.isEmpty()) {
            result.put("success", false);
            result.put("message", "清除标记仅适用于机密项：" + misplaced.iterator().next() + " 不是机密项，本批未保存");
            return ResponseEntity.badRequest().body(result);
        }
        SensitiveFields.dropUnchanged(changes, name -> typeOf(types, name));

        // 认证项这一道要看见送上来原样：先改写成登记名再比，宽松写法就当场变回精确名，
        // 「按规范名拦」和「精确比较」会分不出来。删一个口令同样是换门，清除名单一起过闸
        Set<String> asked = new LinkedHashSet<>(changes.keySet());
        asked.addAll(cleared);
        if (ConfigUiAuthService.containsDedicatedAuthKey(asked, aliases())) {
            result.put("success", false);
            result.put("message", "登录密码与二次验证请在「登录与安全」中修改；「忘记密码」的启动令牌登录通道也无法在此修改：控制台只能关闭它、不能开启，如需开启，请修改配置文件后重启");
            return ResponseEntity.ok(result);
        }

        boolean oidcChange = asked.stream().anyMatch(key ->
                ConfigUiAuthService.canonicalName(key).startsWith("novabot.core.configui.oidc.")
                || ConfigUiAuthService.canonicalName(aliases().currentName(key)).startsWith("novabot.core.configui.oidc."));
        if (oidcChange) {
            HttpServletRequest request = ConfigUiAccess.request();
            if (request == null || !Boolean.TRUE.equals(request.getAttribute(ConfigUiAccess.FRESH_LOCAL))) {
                result.put("success", false);
                result.put("message", authService.isEnabled() ? ConfigUiAccess.LOCAL_REQUIRED
                        : "统一登录要先设登录口令才能用：请先设口令，用口令登录后再改这几项");
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(result);
            }
        }

        // 清除的键以 null 进写口：null 表示删键，与空串（写空值）不是一回事
        Map<String, String> changesToWrite = new LinkedHashMap<>(changes);
        cleared.forEach(key -> changesToWrite.put(key, null));
        Map<String, String> normalized = normalizeToRegisteredKeys(changesToWrite, types);
        if (normalized == null) {
            String unknown = findUnknownKey(changesToWrite.keySet(), types);
            result.put("success", false);
            result.put("message", "设置页中不存在此项：" + unknown + "，本批未保存");
            return ResponseEntity.badRequest().body(result);
        }

        // 取值范围在写之前问插件：出界的值写进配置文件就等于门已经开了，
        // 再由出图那侧兜底，翻配置的人看不见这里出过界。删除不问取值范围——没有新值要验
        Map<String, String> toValidate = new LinkedHashMap<>(normalized);
        toValidate.values().removeIf(Objects::isNull);
        // 时长在文件写口确认有改动之后再校验，原样提交的旧值可以继续使用。
        Map<String, String> otherValues = new LinkedHashMap<>(toValidate);
        otherValues.keySet().removeAll(metadataService.durationSettingNames());
        List<String> outOfRange = new ArrayList<>(runtimeApplier.validateValues(otherValues));
        try {
            OidcClient.parseManagementUri(toValidate.get("novabot.core.config-ui.oidc.management-uri"));
        } catch (OidcException error) {
            outOfRange.add("novabot.core.config-ui.oidc.management-uri（统一登录 · 账户管理页）：" + error.getMessage());
        }
        if (!outOfRange.isEmpty()) {
            return invalidValues(outOfRange);
        }

        // 改动需要确认时先询问，确认后才会进入写口。
        Map<String, String> questions = confirmed ? Map.of() : runtimeApplier.confirmationsFor(toValidate);
        if (!questions.isEmpty()) {
            Map<String, String> labels = labelResolver.getLabels();
            JSONArray confirm = new JSONArray();
            questions.forEach((key, question) -> {
                JSONObject item = new JSONObject();
                item.put("name", key);
                item.put("title", labels.getOrDefault(key, key));
                item.put("body", question);
                confirm.add(item);
            });
            result.put("success", false);
            result.put("confirm", confirm);
            result.put("message", "未保存：有改动需要先确认");
            return ResponseEntity.ok(result);
        }

        // 文件里写的与写回内存的是同一个值：内存里去掉了首尾空白、文件里却留着的话，
        // 重启后按文件读到的就不是保存时生效的那个
        Map<String, String> toWrite = RuntimeConfigurationApplier.forFile(normalized);
        try {
            List<String> changedKeys = otherValues.size() == toValidate.size() ? fileService.write(toWrite)
                    : fileService.write(toWrite, runtimeApplier::validateValues);
            ConfigUiOperationAdvice.changedKeys(changedKeys);
            if (!changedKeys.isEmpty() && ConfigUiAccess.request() != null) {
                botChannel().filter(channel -> changedKeys.contains(channel.key())).ifPresent(channel -> {
                    String value = toWrite.get(channel.key());
                    String action = value == null || Boolean.parseBoolean(value) ? "启用" : "停用";
                    ConfigUiAccess.request().setAttribute(ConfigUiOperationFilter.ACTION,
                            new ConfigUiOperationCatalog.Action("BOT_CHANNEL_TOGGLE", action + " " + channel.name(), Map.of()));
                });
            }

            // 只对真正落盘的那几个键动运行中的配置：送上来但值没变的项不该触发任何副作用。
            Map<String, String> applied = new LinkedHashMap<>();
            changedKeys.forEach(key -> applied.put(key, toWrite.get(key)));
            List<String> restartRequired = runtimeApplier.applyAndTrack(applied);

            log.info("{} 存了控制台设置，改动项 {}", ConfigUiAccess.actor(), changedKeys);
            int changed = changedKeys.size();
            int restart = restartRequired.size();

            result.put("success", true);
            result.put("changed", changed);
            result.put("restartRequired", restartRequired);
            result.put("restartPending", runtimeApplier.getPendingRestart());
            String message = saveMessage(changed, restart);
            if (changedKeys.contains("novabot.assistant.model")
                    && !changedKeys.contains("novabot.assistant.price-input-yuan-per-million")
                    && !changedKeys.contains("novabot.assistant.price-cached-input-yuan-per-million")
                    && !changedKeys.contains("novabot.assistant.price-output-yuan-per-million")) {
                message += "。换了模型，请核对下面三项单价是否还对。";
            }
            result.put("message", message);
        } catch (DurationSetting.InvalidValue invalid) {
            return invalidValues(invalid.issues());
        } catch (IOException e) {
            log.error("保存配置文件失败", e);
            result.put("success", false);
            result.put("message", "保存失败: " + fileService.describeSaveFailure(e));
        }

        return ResponseEntity.ok(result);
    }

    private static ResponseEntity<JSONObject> invalidValues(List<String> issues) {
        return ResponseEntity.badRequest().body(JSONObject.of("success", false, "issues", issues,
                "message", String.join("；", issues) + "；本批未保存"));
    }

    /**
     * 把送上来的名字换成元数据里登记的那一个
     * <p>
     * 比较按 Spring 规范名（同段内忽略大小写与 {@code -}、{@code _}），所以界面或脚本写成
     * {@code configUI} 也能对上 {@code config-ui}；落盘一律用登记名，与「写侧只会写现行键」同一条。
     * @param changes 送上来原样
     * @param types 元数据里的登记名到类型
     * @return 登记名到取值；有一个不认得时为 {@code null}
     */
    private static Map<String, String> normalizeToRegisteredKeys(Map<String, String> changes, Map<String, String> types) {
        Map<String, String> byCanonical = new LinkedHashMap<>();
        for (String known : types.keySet()) {
            byCanonical.putIfAbsent(ConfigUiAuthService.canonicalName(known), known);
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : changes.entrySet()) {
            String registered = byCanonical.get(ConfigUiAuthService.canonicalName(entry.getKey()));
            if (registered == null) {
                return null;
            }
            normalized.put(registered, entry.getValue());
        }
        return normalized;
    }

    /**
     * 找出元数据里没登记过的那个键
     * @param keys 送上来原样
     * @param types 元数据里的登记名到类型
     * @return 头一个不认得的键名；全认得时为 {@code null}
     */
    private static String findUnknownKey(Iterable<String> keys, Map<String, String> types) {
        Map<String, String> byCanonical = new LinkedHashMap<>();
        for (String known : types.keySet()) {
            byCanonical.putIfAbsent(ConfigUiAuthService.canonicalName(known), known);
        }
        for (String key : keys) {
            if (!byCanonical.containsKey(ConfigUiAuthService.canonicalName(key))) {
                return key;
            }
        }
        return null;
    }

    /**
     * 保存之后那句话
     * <p>
     * 一项都不用重启时写「已生效」而不是「其中 0 项需重启」：后者要人先读懂句式再算一遍才知道
     * 「不用管」，而这是最常见的那种情形。
     * @param changed 实际保存的项数
     * @param restart 其中需要重启才生效的项数
     * @return 提示文案
     */
    private static String saveMessage(int changed, int restart) {
        if (changed == 0) {
            return "没有需要保存的修改";
        }
        if (restart == 0) {
            return "已保存 " + changed + " 项，已生效";
        }
        return "已保存 " + changed + " 项，其中 " + restart + " 项需重启生效";
    }

    /*
     * 读写配置文件原文的那一对端点曾经在这里，5.1 撤掉了（确切路径见 CHANGELOG 与仓库历史）。
     *
     * 撤掉的理由是它的失败方向：控制台上直接改整份 application.yml，改坏了程序下次起不来，
     * 而配置界面随之一同挂掉——远程部署时等于把自己锁在门外。表单逐项改与安全模式两条路
     * 都不会走到这一步：前者只动被改的那几行，后者在程序起不来时才接管端口。
     *
     * 现在控制台只在设置页底部显示配置文件的路径，要直接改文件请到服务器上改。
     * 写坏之后的正门是 SafeModeServer，别在这里重新开一个。
     */

    /**
     * 会话检查返回空响应，并沿用过滤器的会话活跃时间刷新。
     * session-check 接受所有有效角色；admin-session-check 按管理员规则检查。
     * 代理服务的对外路径应位于 /config 下，以便浏览器携带会话 Cookie。
     * @return 204，无响应体
     */
    @GetMapping({"/api/session-check", "/api/admin-session-check"})
    public ResponseEntity<Void> sessionCheck() {
        return ResponseEntity.noContent().build();
    }

    private Optional<BotConnectionTester.ChannelSwitch> botChannel() {
        return connectionTesters.orderedStream().findFirst().flatMap(BotConnectionTester::channelSwitch);
    }

    /*
     * 列出历史备份与回滚到某一份的那两个端点曾经在这里，5.1 随编辑器一并撤掉。
     *
     * 它们是配置文件编辑器的配套：编辑器撤了，「改坏了滚回去」这件事也就没有了界面入口。
     * 备份本身照旧生成——每次保存前 ConfigurationFileService 都留一份带时间戳的 .bak，
     * 那是文件系统上的东西，运维在服务器上直接改回来即可。
     */
}
