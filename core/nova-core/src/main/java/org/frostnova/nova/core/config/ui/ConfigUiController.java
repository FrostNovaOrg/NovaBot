package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.properties.ConfigEffect;
import org.frostnova.nova.core.properties.ConfigLevel;
import org.frostnova.nova.core.properties.ConfigFormat;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.config.ui.auth.oidc.OidcClient;
import org.frostnova.nova.core.config.ui.auth.oidc.OidcException;
import org.frostnova.nova.core.util.DurableFiles;
import org.frostnova.nova.core.config.ui.page.ConsolePageProvider;
import org.frostnova.nova.core.config.ui.page.ConsolePageSlot;
import org.frostnova.nova.core.config.ui.page.ConsolePages;
import org.frostnova.nova.core.config.ui.vocab.ConsoleVocabularies;
import org.frostnova.nova.core.config.ui.vocab.ConsoleVocabulary;
import org.frostnova.nova.core.alert.AlertChannel;
import org.frostnova.nova.core.alert.AlertService;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.model.EventStreamToken;
import org.frostnova.nova.core.protocol.EventStreamStatus;
import org.frostnova.nova.core.protocol.EventStreamTokenService;
import org.frostnova.nova.core.properties.EventStreamProperties;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.frostnova.nova.core.datasource.MonitorLimit;
import org.frostnova.nova.core.account.AccountLoginProvider;
import org.frostnova.nova.core.account.BotConnectionTester;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.health.HealthProbe;
import org.frostnova.nova.core.health.HealthStatus;
import org.frostnova.nova.core.health.PushActivityRecorder;
import org.frostnova.nova.core.model.Message;
import org.frostnova.nova.core.sender.PushGate;
import org.frostnova.nova.core.sender.AtMode;
import org.frostnova.nova.core.sender.NovaMessageSender;
import org.frostnova.nova.core.sender.PlatformDeliveryGate;
import org.frostnova.nova.core.service.LiveDataService;
import org.frostnova.nova.core.service.LiveSessionArchive;
import org.frostnova.nova.core.service.PushTemplateDefaults;
import org.frostnova.nova.core.service.NovaEventHandlerService;
import org.frostnova.nova.core.service.NovaSenderService;
import org.frostnova.nova.core.service.StreamerNames;
import org.frostnova.nova.core.timeline.TimelineEvent;
import org.frostnova.nova.core.timeline.TimelineEventType;
import org.frostnova.nova.core.timeline.TimelineStore;
import org.frostnova.nova.core.timeline.TimelineWriter;
import org.frostnova.nova.core.util.QrCodeUtil;
import org.frostnova.nova.core.lang.StringUtil;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.UUID;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 配置界面接口
 * <p>
 * 界面所需的字段表来自编译期生成的配置元数据，当前值与保存动作直接作用于 application.yml，
 * 因此界面与配置文件始终一致：不存在界面上有而配置文件里没有的字段，也不存在改了界面而文件未变的情况。
 */
@Slf4j
@RestController
@RequestMapping(ConfigUiController.BASE_PATH)
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiController {
    /**
     * 配置界面根路径
     */
    public static final String BASE_PATH = "/config";

    /**
     * 机器人连接信息在配置文件里所处的列表，由适配器申报。
     * <p>
     * 元素内部有哪几个键不写在这里——那由适配器答（见 {@link BotConnectionTester.Applied}）。
     * 没有适配器申报时为空，保存连接那一步按「无连接列表」走。
     */
    private final ObjectProvider<BotConnectionContributor> botConnections;

    /**
     * 允许的静态资源文件名
     * <p>
     * 只接受字母数字、下划线、连字符与一个扩展名。**不含点号序列**，
     * 因此 {@code ../} 这类路径穿越根本匹配不上——把请求路径映射到类路径资源时，
     * 校验必须写成白名单，写成黑名单迟早会漏。
     */
    private static final Pattern ASSET_NAME = Pattern.compile("[A-Za-z0-9_-]+\\.[A-Za-z0-9]+");

    /**
     * 从说明里抽出单位。单位不进名字，界面在输入框旁单独显示。
     */
    private static final Pattern UNIT_IN_DESCRIPTION = Pattern.compile("单位：([^；，。\\s）]+)");

    /**
     * 静态资源的扩展名到内容类型的映射，未列出的扩展名一律不提供
     */
    private static final Map<String, MediaType> ASSET_TYPES = Map.of(
            "css", MediaType.valueOf("text/css;charset=UTF-8"),
            "js", MediaType.valueOf("text/javascript;charset=UTF-8"),
            "svg", MediaType.valueOf("image/svg+xml;charset=UTF-8"));

    /**
     * 界面上展示的二维码边长，单位：像素
     * <p>
     * 终端里打印时用的是 62，那是为了让每个码元恰好占一个字符位；网页上若沿用该值，
     * 每个码元只有一个像素，放大后模糊到扫不出来。此处按实际显示尺寸取值。
     */
    private static final int QR_CODE_IMAGE_SIZE = 320;

    private final ConfigurationMetadataService metadataService;

    private final ConfigurationFileService fileService;

    private final NovaCoreProperties properties;

    private final AbstractDataSource dataSource;

    /**
     * 各模块注册的健康探针
     * <p>
     * 以 ObjectProvider 而非直接注入 List 获取：探针可能来自插件，而插件的 Bean 定义由
     * BeanDefinitionRegistryPostProcessor 注册，用延迟解析可避免依赖注册与注入的先后顺序。
     */
    private final ObjectProvider<HealthProbe> healthProbes;

    private final ConfigurationValidator validator;

    private final NovaSenderService senderService;

    private final NovaMessageSender messageSender;

    private final ObjectProvider<AccountLoginProvider> loginProviders;

    private final PushActivityRecorder activityRecorder;

    private final NovaEventHandlerService handlerService;

    private final DataSourceServiceRegistry dataSourceServiceRegistry;

    private final ConfigurationLevelResolver levelResolver;

    private final ConfigurationLabelResolver labelResolver;

    private final ConfigurationEffectResolver effectResolver;

    private final ConfigurationDangerResolver dangerResolver;

    /**
     * 保存之后把能即时生效的那几项落到运行中的程序上，并记着还欠一次重启的是哪些
     */
    private final RuntimeConfigurationApplier runtimeApplier;

    /**
     * 事件流只读口令的签发与吊销
     */
    private final EventStreamTokenService eventStreamTokens;

    private final ObjectProvider<BotConnectionTester> connectionTesters;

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
     * 各插件申报的设置页分组前缀
     * <p>
     * 与页面同形，用 ObjectProvider 取：前缀来自插件，而插件的 Bean 定义由
     * BeanDefinitionRegistryPostProcessor 注册，延迟解析才不受注册与注入的先后顺序影响。
     */
    private final ObjectProvider<ConfigurationGroupContributor> groupContributors;

    /**
     * 各插件申报的配置键改名别名
     * <p>
     * 与分组前缀同形，用 ObjectProvider 取：别名来自插件，而插件的 Bean 定义由
     * BeanDefinitionRegistryPostProcessor 注册，延迟解析才不受注册与注入的先后顺序影响。
     */
    private final ObjectProvider<ConfigurationKeyAliasContributor> aliasContributors;

    /**
     * 告警通道。首页药丸遍历已登记的通道，没有登记的键不会出现。
     */
    private final AlertService alertService;

    /**
     * 构建信息，版本号从这里来
     * <p>
     * 用 ObjectProvider 取：这个 Bean 由 build-info 生成的属性文件撑着，
     * 从源码直接跑时它不存在。直接注入的话，控制台会在「没打过包」的环境里整个起不来——
     * 而那正是开发时最常见的跑法。
     */
    private final ObjectProvider<BuildProperties> buildProperties;

    /** 未经打包直接运行时，每次启动使用独立的资源地址。 */
    private final String developmentAssetVersion = UUID.randomUUID().toString();

    private String assetVersion() {
        BuildProperties build = buildProperties.getIfAvailable();
        return build != null && build.getTime() != null
                ? Long.toString(build.getTime().toEpochMilli()) : developmentAssetVersion;
    }

    /**
     * 推送闸门。首页要显示「此刻在不在静音时段」，判据只有它那一份
     */
    private final PushGate pushGate;

    /**
     * 首页读取正在直播的主播及开播时间。
     */
    private final LiveDataService liveDataService;

    /**
     * 事件时间线。首页「今日推送 N 条、失败 M 条」按日历上的今天数，从这里来
     */
    private final TimelineStore timeline;

    /**
     * 登录能力。首页待办要答「这台控制台上没上锁」
     */
    private final ConfigUiAuthService authService;

    /**
     * 新版检查。侧栏药丸与首页软待办读同一份结果，「这版先不提醒」也由它记账
     */
    private final UpdateCheckService updateCheck;

    /**
     * 这台机器改过的默认模板。模板编辑器的「默认模板」那一页读写的就是它
     */
    private final PushTemplateDefaults templateDefaults;

    /**
     * 首页与状态接口上的主播名。补全没查到昵称时退回最近一场的，与主播页一致
     */
    private final StreamerNames streamerNames;

    /**
     * 推送配置备份用的钟。测试换成固定钟，免得同一秒内连存两份撞名覆盖。
     */
    private final Clock backupClock;

    @Autowired(required = false)
    private ObjectProvider<PushTargetLookup> targetLookups = emptyProvider(PushTargetLookup.class);

    /**
     * 事件输出的运行情况。没装配事件输出的场合（多数测试）为 {@code null}，按「没开」显示
     */
    private EventStreamStatus eventStreamStatus;

    @Autowired(required = false)
    void setEventStreamStatus(EventStreamStatus eventStreamStatus) {
        this.eventStreamStatus = eventStreamStatus;
    }

    public ConfigUiController(ConfigurationMetadataService metadataService,
                              ConfigurationFileService fileService,
                              NovaCoreProperties properties,
                              AbstractDataSource dataSource,
                              ObjectProvider<HealthProbe> healthProbes,
                              ConfigurationValidator validator,
                              NovaSenderService senderService,
                              NovaMessageSender messageSender,
                              ObjectProvider<AccountLoginProvider> loginProviders,
                              PushActivityRecorder activityRecorder,
                              NovaEventHandlerService handlerService,
                              DataSourceServiceRegistry dataSourceServiceRegistry,
                              ConfigurationLevelResolver levelResolver,
                              ConfigurationLabelResolver labelResolver,
                              ConfigurationEffectResolver effectResolver,
                              ConfigurationDangerResolver dangerResolver,
                              RuntimeConfigurationApplier runtimeApplier,
                              ObjectProvider<BotConnectionTester> connectionTesters,
                              ObjectProvider<ConsolePageProvider> pageProviders,
                              EventStreamTokenService eventStreamTokens,
                              ObjectProvider<BuildProperties> buildProperties,
                              PushGate pushGate,
                              LiveDataService liveDataService,
                              TimelineStore timeline,
                              ConfigUiAuthService authService,
                              PushTemplateDefaults templateDefaults,
                              UpdateCheckService updateCheck) {
        this(metadataService, fileService, properties, dataSource, healthProbes, validator,
                senderService, messageSender, loginProviders, activityRecorder, handlerService,
                dataSourceServiceRegistry, levelResolver, labelResolver, effectResolver, dangerResolver, runtimeApplier,
                connectionTesters, pageProviders, eventStreamTokens, buildProperties, pushGate,
                liveDataService, timeline, authService, templateDefaults, updateCheck,
                defaultAlertService(properties), Clock.systemDefaultZone());
    }

    ConfigUiController(ConfigurationMetadataService metadataService,
                       ConfigurationFileService fileService,
                       NovaCoreProperties properties,
                       AbstractDataSource dataSource,
                       ObjectProvider<HealthProbe> healthProbes,
                       ConfigurationValidator validator,
                       NovaSenderService senderService,
                       NovaMessageSender messageSender,
                       ObjectProvider<AccountLoginProvider> loginProviders,
                       PushActivityRecorder activityRecorder,
                       NovaEventHandlerService handlerService,
                       DataSourceServiceRegistry dataSourceServiceRegistry,
                       ConfigurationLevelResolver levelResolver,
                       ConfigurationLabelResolver labelResolver,
                       ConfigurationEffectResolver effectResolver,
                       ConfigurationDangerResolver dangerResolver,
                       RuntimeConfigurationApplier runtimeApplier,
                       ObjectProvider<BotConnectionTester> connectionTesters,
                       ObjectProvider<ConsolePageProvider> pageProviders,
                       EventStreamTokenService eventStreamTokens,
                       ObjectProvider<BuildProperties> buildProperties,
                       PushGate pushGate,
                       LiveDataService liveDataService,
                       TimelineStore timeline,
                       ConfigUiAuthService authService,
                       PushTemplateDefaults templateDefaults,
                       UpdateCheckService updateCheck,
                       ObjectProvider<BotConnectionContributor> botConnections) {
        this(metadataService, fileService, properties, dataSource, healthProbes, validator,
                senderService, messageSender, loginProviders, activityRecorder, handlerService,
                dataSourceServiceRegistry, levelResolver, labelResolver, effectResolver, dangerResolver, runtimeApplier,
                connectionTesters, pageProviders, eventStreamTokens, buildProperties, pushGate,
                liveDataService, timeline, authService, templateDefaults, updateCheck,
                noGroupContributors(), noVocabularies(), noAliasContributors(),
                defaultAlertService(properties), botConnections, Clock.systemDefaultZone());
    }

    ConfigUiController(ConfigurationMetadataService metadataService,
                       ConfigurationFileService fileService,
                       NovaCoreProperties properties,
                       AbstractDataSource dataSource,
                       ObjectProvider<HealthProbe> healthProbes,
                       ConfigurationValidator validator,
                       NovaSenderService senderService,
                       NovaMessageSender messageSender,
                       ObjectProvider<AccountLoginProvider> loginProviders,
                       PushActivityRecorder activityRecorder,
                       NovaEventHandlerService handlerService,
                       DataSourceServiceRegistry dataSourceServiceRegistry,
                       ConfigurationLevelResolver levelResolver,
                       ConfigurationLabelResolver labelResolver,
                       ConfigurationEffectResolver effectResolver,
                       ConfigurationDangerResolver dangerResolver,
                       RuntimeConfigurationApplier runtimeApplier,
                       ObjectProvider<BotConnectionTester> connectionTesters,
                       ObjectProvider<ConsolePageProvider> pageProviders,
                       EventStreamTokenService eventStreamTokens,
                       ObjectProvider<BuildProperties> buildProperties,
                       PushGate pushGate,
                       LiveDataService liveDataService,
                       TimelineStore timeline,
                       ConfigUiAuthService authService,
                       PushTemplateDefaults templateDefaults,
                       UpdateCheckService updateCheck,
                       AlertService alertService) {
        this(metadataService, fileService, properties, dataSource, healthProbes, validator,
                senderService, messageSender, loginProviders, activityRecorder, handlerService,
                dataSourceServiceRegistry, levelResolver, labelResolver, effectResolver, dangerResolver, runtimeApplier,
                connectionTesters, pageProviders, eventStreamTokens, buildProperties, pushGate,
                liveDataService, timeline, authService, templateDefaults, updateCheck,
                alertService, Clock.systemDefaultZone());
    }

    ConfigUiController(ConfigurationMetadataService metadataService,
                       ConfigurationFileService fileService,
                       NovaCoreProperties properties,
                       AbstractDataSource dataSource,
                       ObjectProvider<HealthProbe> healthProbes,
                       ConfigurationValidator validator,
                       NovaSenderService senderService,
                       NovaMessageSender messageSender,
                       ObjectProvider<AccountLoginProvider> loginProviders,
                       PushActivityRecorder activityRecorder,
                       NovaEventHandlerService handlerService,
                       DataSourceServiceRegistry dataSourceServiceRegistry,
                       ConfigurationLevelResolver levelResolver,
                       ConfigurationLabelResolver labelResolver,
                       ConfigurationEffectResolver effectResolver,
                       ConfigurationDangerResolver dangerResolver,
                       RuntimeConfigurationApplier runtimeApplier,
                       ObjectProvider<BotConnectionTester> connectionTesters,
                       ObjectProvider<ConsolePageProvider> pageProviders,
                       EventStreamTokenService eventStreamTokens,
                       ObjectProvider<BuildProperties> buildProperties,
                       PushGate pushGate,
                       LiveDataService liveDataService,
                       TimelineStore timeline,
                       ConfigUiAuthService authService,
                       PushTemplateDefaults templateDefaults,
                       UpdateCheckService updateCheck,
                       AlertService alertService,
                       Clock backupClock) {
        this(metadataService, fileService, properties, dataSource, healthProbes, validator,
                senderService, messageSender, loginProviders, activityRecorder, handlerService,
                dataSourceServiceRegistry, levelResolver, labelResolver, effectResolver, dangerResolver, runtimeApplier,
                connectionTesters, pageProviders, eventStreamTokens, buildProperties, pushGate,
                liveDataService, timeline, authService, templateDefaults, updateCheck,
                noGroupContributors(), noVocabularies(), noAliasContributors(), alertService,
                noBotConnectionContributors(), backupClock);
    }

    public ConfigUiController(ConfigurationMetadataService metadataService,
                              ConfigurationFileService fileService,
                              NovaCoreProperties properties,
                              AbstractDataSource dataSource,
                              ObjectProvider<HealthProbe> healthProbes,
                              ConfigurationValidator validator,
                              NovaSenderService senderService,
                              NovaMessageSender messageSender,
                              ObjectProvider<AccountLoginProvider> loginProviders,
                              PushActivityRecorder activityRecorder,
                              NovaEventHandlerService handlerService,
                              DataSourceServiceRegistry dataSourceServiceRegistry,
                              ConfigurationLevelResolver levelResolver,
                              ConfigurationLabelResolver labelResolver,
                              ConfigurationEffectResolver effectResolver,
                              ConfigurationDangerResolver dangerResolver,
                              RuntimeConfigurationApplier runtimeApplier,
                              ObjectProvider<BotConnectionTester> connectionTesters,
                              ObjectProvider<ConsolePageProvider> pageProviders,
                              EventStreamTokenService eventStreamTokens,
                              ObjectProvider<BuildProperties> buildProperties,
                              PushGate pushGate,
                              LiveDataService liveDataService,
                              TimelineStore timeline,
                              ConfigUiAuthService authService,
                              PushTemplateDefaults templateDefaults,
                              UpdateCheckService updateCheck,
                              ObjectProvider<ConfigurationGroupContributor> groupContributors,
                              ObjectProvider<ConsoleVocabulary> vocabProviders,
                              ObjectProvider<ConfigurationKeyAliasContributor> aliasContributors,
                              AlertService alertService,
                              ObjectProvider<BotConnectionContributor> botConnections) {
        this(metadataService, fileService, properties, dataSource, healthProbes, validator,
                senderService, messageSender, loginProviders, activityRecorder, handlerService,
                dataSourceServiceRegistry, levelResolver, labelResolver, effectResolver, dangerResolver, runtimeApplier,
                connectionTesters, pageProviders, eventStreamTokens, buildProperties, pushGate,
                liveDataService, timeline, authService, templateDefaults, updateCheck,
                groupContributors, vocabProviders, aliasContributors, alertService, botConnections,
                Clock.systemDefaultZone());
    }

    @Autowired
    public ConfigUiController(ConfigurationMetadataService metadataService,
                              ConfigurationFileService fileService,
                              NovaCoreProperties properties,
                              AbstractDataSource dataSource,
                              ObjectProvider<HealthProbe> healthProbes,
                              ConfigurationValidator validator,
                              NovaSenderService senderService,
                              NovaMessageSender messageSender,
                              ObjectProvider<AccountLoginProvider> loginProviders,
                              PushActivityRecorder activityRecorder,
                              NovaEventHandlerService handlerService,
                              DataSourceServiceRegistry dataSourceServiceRegistry,
                              ConfigurationLevelResolver levelResolver,
                              ConfigurationLabelResolver labelResolver,
                              ConfigurationEffectResolver effectResolver,
                              ConfigurationDangerResolver dangerResolver,
                              RuntimeConfigurationApplier runtimeApplier,
                              ObjectProvider<BotConnectionTester> connectionTesters,
                              ObjectProvider<ConsolePageProvider> pageProviders,
                              EventStreamTokenService eventStreamTokens,
                              ObjectProvider<BuildProperties> buildProperties,
                              PushGate pushGate,
                              LiveDataService liveDataService,
                              TimelineStore timeline,
                              ConfigUiAuthService authService,
                              PushTemplateDefaults templateDefaults,
                              UpdateCheckService updateCheck,
                              ObjectProvider<ConfigurationGroupContributor> groupContributors,
                              ObjectProvider<ConsoleVocabulary> vocabProviders,
                              ObjectProvider<ConfigurationKeyAliasContributor> aliasContributors,
                              AlertService alertService,
                              ObjectProvider<BotConnectionContributor> botConnections,
                              StreamerNames streamerNames) {
        this(metadataService, fileService, properties, dataSource, healthProbes, validator,
                senderService, messageSender, loginProviders, activityRecorder, handlerService,
                dataSourceServiceRegistry, levelResolver, labelResolver, effectResolver, dangerResolver, runtimeApplier,
                connectionTesters, pageProviders, eventStreamTokens, buildProperties, pushGate,
                liveDataService, timeline, authService, templateDefaults, updateCheck,
                groupContributors, vocabProviders, aliasContributors, alertService, botConnections,
                Clock.systemDefaultZone(), streamerNames);
    }

    ConfigUiController(ConfigurationMetadataService metadataService,
                       ConfigurationFileService fileService,
                       NovaCoreProperties properties,
                       AbstractDataSource dataSource,
                       ObjectProvider<HealthProbe> healthProbes,
                       ConfigurationValidator validator,
                       NovaSenderService senderService,
                       NovaMessageSender messageSender,
                       ObjectProvider<AccountLoginProvider> loginProviders,
                       PushActivityRecorder activityRecorder,
                       NovaEventHandlerService handlerService,
                       DataSourceServiceRegistry dataSourceServiceRegistry,
                       ConfigurationLevelResolver levelResolver,
                       ConfigurationLabelResolver labelResolver,
                       ConfigurationEffectResolver effectResolver,
                       ConfigurationDangerResolver dangerResolver,
                       RuntimeConfigurationApplier runtimeApplier,
                       ObjectProvider<BotConnectionTester> connectionTesters,
                       ObjectProvider<ConsolePageProvider> pageProviders,
                       EventStreamTokenService eventStreamTokens,
                       ObjectProvider<BuildProperties> buildProperties,
                       PushGate pushGate,
                       LiveDataService liveDataService,
                       TimelineStore timeline,
                       ConfigUiAuthService authService,
                       PushTemplateDefaults templateDefaults,
                       UpdateCheckService updateCheck,
                       ObjectProvider<ConfigurationGroupContributor> groupContributors,
                       ObjectProvider<ConsoleVocabulary> vocabProviders,
                       ObjectProvider<ConfigurationKeyAliasContributor> aliasContributors,
                       AlertService alertService,
                       ObjectProvider<BotConnectionContributor> botConnections,
                       Clock backupClock) {
        this(metadataService, fileService, properties, dataSource, healthProbes, validator,
                senderService, messageSender, loginProviders, activityRecorder, handlerService,
                dataSourceServiceRegistry, levelResolver, labelResolver, effectResolver, dangerResolver, runtimeApplier,
                connectionTesters, pageProviders, eventStreamTokens, buildProperties, pushGate,
                liveDataService, timeline, authService, templateDefaults, updateCheck,
                groupContributors, vocabProviders, aliasContributors, alertService, botConnections,
                backupClock, new StreamerNames(new LiveSessionArchive(properties)));
    }

    ConfigUiController(ConfigurationMetadataService metadataService,
                       ConfigurationFileService fileService,
                       NovaCoreProperties properties,
                       AbstractDataSource dataSource,
                       ObjectProvider<HealthProbe> healthProbes,
                       ConfigurationValidator validator,
                       NovaSenderService senderService,
                       NovaMessageSender messageSender,
                       ObjectProvider<AccountLoginProvider> loginProviders,
                       PushActivityRecorder activityRecorder,
                       NovaEventHandlerService handlerService,
                       DataSourceServiceRegistry dataSourceServiceRegistry,
                       ConfigurationLevelResolver levelResolver,
                       ConfigurationLabelResolver labelResolver,
                       ConfigurationEffectResolver effectResolver,
                       ConfigurationDangerResolver dangerResolver,
                       RuntimeConfigurationApplier runtimeApplier,
                       ObjectProvider<BotConnectionTester> connectionTesters,
                       ObjectProvider<ConsolePageProvider> pageProviders,
                       EventStreamTokenService eventStreamTokens,
                       ObjectProvider<BuildProperties> buildProperties,
                       PushGate pushGate,
                       LiveDataService liveDataService,
                       TimelineStore timeline,
                       ConfigUiAuthService authService,
                       PushTemplateDefaults templateDefaults,
                       UpdateCheckService updateCheck,
                       ObjectProvider<ConfigurationGroupContributor> groupContributors,
                       ObjectProvider<ConsoleVocabulary> vocabProviders,
                       ObjectProvider<ConfigurationKeyAliasContributor> aliasContributors,
                       AlertService alertService,
                       ObjectProvider<BotConnectionContributor> botConnections,
                       Clock backupClock,
                       StreamerNames streamerNames) {
        this.streamerNames = streamerNames;
        this.templateDefaults = templateDefaults;
        this.pushGate = pushGate;
        this.liveDataService = liveDataService;
        this.timeline = timeline;
        this.authService = authService;
        this.updateCheck = updateCheck;
        this.effectResolver = effectResolver;
        this.dangerResolver = dangerResolver;
        this.runtimeApplier = runtimeApplier;
        this.buildProperties = buildProperties;
        this.eventStreamTokens = eventStreamTokens;
        this.pageProviders = pageProviders;
        this.vocabProviders = vocabProviders;
        this.groupContributors = groupContributors;
        this.aliasContributors = aliasContributors;
        this.alertService = alertService;
        this.levelResolver = levelResolver;
        this.labelResolver = labelResolver;
        this.connectionTesters = connectionTesters;
        this.activityRecorder = activityRecorder;
        this.handlerService = handlerService;
        this.dataSourceServiceRegistry = dataSourceServiceRegistry;
        this.metadataService = metadataService;
        this.fileService = fileService;
        this.properties = properties;
        this.dataSource = dataSource;
        this.healthProbes = healthProbes;
        this.validator = validator;
        this.senderService = senderService;
        this.messageSender = messageSender;
        this.loginProviders = loginProviders;
        this.botConnections = botConnections;
        this.backupClock = backupClock;
    }

    /**
     * 无贡献者：旧构造与测试直接 new 时走核心表。
     * @return 空的 ObjectProvider
     */
    private static ObjectProvider<ConfigurationGroupContributor> noGroupContributors() {
        return emptyProvider(ConfigurationGroupContributor.class);
    }

    /**
     * 无词表供方：旧构造与测试直接 new 时走空表。
     * @return 空的 ObjectProvider
     */
    private static ObjectProvider<ConsoleVocabulary> noVocabularies() {
        return emptyProvider(ConsoleVocabulary.class);
    }

    /**
     * 无连接列表申报：旧构造与测试直接 new 时按「无连接列表」走。
     * @return 空的 ObjectProvider
     */
    private static ObjectProvider<BotConnectionContributor> noBotConnectionContributors() {
        return emptyProvider(BotConnectionContributor.class);
    }

    /**
     * 无别名贡献者：旧构造与测试直接 new 时走核心表。
     * @return 空的 ObjectProvider
     */
    private static ObjectProvider<ConfigurationKeyAliasContributor> noAliasContributors() {
        return emptyProvider(ConfigurationKeyAliasContributor.class);
    }

    /**
     * 测试直接 new 时没有告警通道
     * @param properties 核心配置
     * @return 空通道的告警服务
     */
    private static AlertService defaultAlertService(NovaCoreProperties properties) {
        // 一路通道都没有的告警服务本来就报不出任何东西，时间线上也就没有可记的
        return new AlertService(properties, noAlertChannels(), TimelineWriter.NONE);
    }

    private static ObjectProvider<AlertChannel> noAlertChannels() {
        return emptyProvider(AlertChannel.class);
    }

    private static <T> ObjectProvider<T> emptyProvider(Class<T> type) {
        return new ObjectProvider<>() {
            @Override
            public T getObject() {
                throw new NoSuchBeanDefinitionException(type);
            }

            @Override
            public T getObject(Object... args) {
                throw new NoSuchBeanDefinitionException(type);
            }

            @Override
            public T getIfAvailable() {
                return null;
            }

            @Override
            public T getIfUnique() {
                return null;
            }

            @Override
            public Stream<T> stream() {
                return Stream.empty();
            }

            @Override
            public Stream<T> orderedStream() {
                return Stream.empty();
            }
        };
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

    /**
     * 已注册数据源服务的直播平台
     * <p>
     * 添加主播时要给出平台名，而能查得到主播信息的平台正是这些。界面此前把平台名写死成
     * 一个具体平台，于是<b>没装那个插件时按钮照样点得动</b>，点完才在服务端被回一句
     * 「没有可用的数据源服务」；装了第二个平台时，界面上又没有地方选。
     * @return 平台名清单
     */
    @GetMapping("/api/platforms")
    public JSONObject platforms() {
        JSONObject result = new JSONObject();
        result.put("success", true);

        JSONArray platforms = new JSONArray();
        platforms.addAll(dataSourceServiceRegistry.platforms());

        result.put("platforms", platforms);
        return result;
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

        // 组是闭集，先按组开好桶再往里放：这样九个组的先后由那张表定，
        // 而不是由「哪一组的第一个配置项先出现」定
        ConfigurationGroups groupTable = ConfigurationGroups.of(groupContributors.orderedStream().toList());
        Map<ConfigurationGroups.Group, JSONArray> buckets = new LinkedHashMap<>();
        ConfigurationGroups.all().forEach(group -> buckets.put(group, new JSONArray()));
        JSONArray orphans = new JSONArray();

        // 连接卡上的开关只在那里编辑，设置页不再生成第二个控件。
        String channelKey = botChannel().map(BotConnectionTester.ChannelSwitch::key).orElse("");
        for (ConfigurationMetadataService.ConfigurationField field : metadataService.getFields()) {
            if (field.name().equals(channelKey)) continue;
            ConfigurationGroups.Group group = groupTable.groupOf(field.name());

            JSONObject item = new JSONObject();
            item.put("name", field.name());
            item.put("label", labels.getOrDefault(field.name(),
                    field.name().substring(field.name().lastIndexOf('.') + 1)));
            item.put("widget", field.widget());
            item.put("description", field.description());
            // 标了短说明的项：行内只摆这一句，整段说明（details 为真时）进问号。
            // 没标的两栏都是 null，界面照旧在行内摆整段——插件不标也不少一个字
            ConfigurationLabelResolver.Summary summary = summaries.get(field.name());
            item.put("summary", summary == null ? null : summary.text());
            item.put("help", summary == null || !summary.details() ? null : field.description());
            // 值的种类（一天里的时刻、文件位置）。界面据此换控件或换字体，不另记一张键名表
            ConfigFormat.Format format = formats.get(field.name());
            item.put("format", format == null ? null : format.name());
            // 只认几种写法的项：界面摆两项选择而不是自由文本框，存的仍是原来那几个字
            List<String> markedChoices = choices.get(field.name());
            item.put("choices", markedChoices == null ? null : new JSONArray(markedChoices));
            item.put("choiceLabels", choiceLabels.get(field.name()));
            item.put("unit", unitOf(field.description()));
            item.put("defaultValue", field.defaultValue());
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
        Map<ConfigurationGroups.Group, JSONArray> ordered = new LinkedHashMap<>();
        buckets.forEach((group, items) -> ordered.put(group, byMeaning(items, groupTable, orders)));
        JSONArray orderedOrphans = byMeaning(orphans, groupTable, orders);

        JSONArray groups = new JSONArray();
        ordered.forEach((group, items) -> {
            JSONObject node = new JSONObject();
            node.put("group", group.id());
            node.put("title", group.title());
            node.put("description", group.description());
            node.put("advanced", group.advanced());
            node.put("order", ConfigurationGroups.orderOf(group));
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
        List<String> outOfRange = new ArrayList<>(runtimeApplier.validateValues(toValidate));
        try {
            OidcClient.parseManagementUri(toValidate.get("novabot.core.config-ui.oidc.management-uri"));
        } catch (OidcException error) {
            outOfRange.add("novabot.core.config-ui.oidc.management-uri（统一登录 · 账户管理页）：" + error.getMessage());
        }
        String originsKey = EventStreamProperties.PREFIX + ".allowed-origins";
        String origins = toValidate.get(originsKey);
        if (origins != null) {
            List<String> list = java.util.Arrays.stream(origins.split("\n"))
                    .filter(value -> !value.isBlank()).map(String::strip).toList();
            try {
                EventStreamProperties.validateAllowedOrigins(list);
                // 浏览器发来的来源不带默认端口，带着 :80、:443 存进去的那一条永远对不上，存之前去掉
                List<String> stored = list.stream().map(EventStreamProperties::withoutDefaultPort).toList();
                if (!stored.equals(list)) {
                    normalized.put(originsKey, String.join("\n", stored));
                }
            } catch (IllegalArgumentException error) {
                outOfRange.add(error.getMessage());
            }
        }
        if (!outOfRange.isEmpty()) {
            result.put("success", false);
            result.put("issues", outOfRange);
            // 「本批未保存」说的是这一整批的下场，各条只说各条自己的毛病，整批只说一次
            result.put("message", String.join("；", outOfRange) + "；本批未保存");
            return ResponseEntity.badRequest().body(result);
        }

        // 写错的已在上面整批拒了；剩下的能收，但有几项存之前要先问一句。没问过就一项都不写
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
            List<String> changedKeys = fileService.write(toWrite);
            ConfigUiOperationAdvice.changedKeys(changedKeys);
            if (!changedKeys.isEmpty() && ConfigUiAccess.request() != null) {
                botChannel().filter(channel -> changedKeys.contains(channel.key())).ifPresent(channel -> {
                    String value = toWrite.get(channel.key());
                    String action = value == null || Boolean.parseBoolean(value) ? "启用" : "停用";
                    ConfigUiAccess.request().setAttribute(ConfigUiOperationFilter.ACTION,
                            new ConfigUiOperationCatalog.Action("BOT_CHANNEL_TOGGLE", action + " " + channel.name() + " 通道", Map.of()));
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
        } catch (IOException e) {
            log.error("保存配置文件失败", e);
            result.put("success", false);
            result.put("message", "保存失败: " + fileService.describeSaveFailure(e));
        }

        return ResponseEntity.ok(result);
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
     * 查询当前已配置的机器人连接信息
     * <p>
     * 用于界面回填，免得每次改一个字段都要把整套地址端口重敲一遍。
     * 响应中<strong>不含 token</strong>，详见 {@link BotConnectionTester.Connection}。
     * @return 连接信息
     */
    /**
     * 列出事件流的只读口令
     * <p>
     * <b>只给指纹，不给哈希，更不给明文</b>——明文在签发那一刻之后就不存在了，
     * 而哈希虽然不可逆，也没有任何理由送到浏览器里。
     * <p>
     * 已吊销的一并列出：它们是<b>审计事实</b>，「这把曾经存在过、何时被撤」正是事后要查的。
     * @return 口令清单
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

    @GetMapping("/api/event-tokens")
    public JSONObject listEventTokens() {
        JSONObject result = new JSONObject();
        JSONArray items = new JSONArray();
        for (EventStreamToken token : eventStreamTokens.list()) {
            JSONObject item = new JSONObject();
            item.put("fingerprint", eventStreamTokens.fingerprintOf(token));
            item.put("label", token.label());
            item.put("issuedAt", token.issuedAt());
            item.put("revokedAt", token.revokedAt());
            item.put("active", token.active());
            items.add(item);
        }
        result.put("success", true);
        result.put("tokens", items);
        result.put("stream", eventStreamState());
        return result;
    }

    /**
     * 事件输出此刻的运行情况，给连接页外部面板卡用
     * @return state：off / running / paused；unlistedOrigin：最近来连而没登记的页面来源，没有时不带
     */
    private JSONObject eventStreamState() {
        JSONObject stream = new JSONObject();
        EventStreamStatus.State state = eventStreamStatus == null
                ? EventStreamStatus.State.OFF : eventStreamStatus.state();
        stream.put("state", state.name().toLowerCase(Locale.ROOT));
        if (eventStreamStatus != null && eventStreamStatus.unlistedOrigin() != null) {
            stream.put("unlistedOrigin", eventStreamStatus.unlistedOrigin());
        }
        return stream;
    }

    /**
     * 签发一把新的只读口令
     * <p>
     * ⚠️ <b>响应里的明文是它唯一一次出现</b>：库里只存哈希，此后不可能再取回。
     * 界面必须把这句话显示给使用者，否则「怎么看不到了」会被当成缺陷。
     * <b>能再取回来的明文，等于明文落盘。</b>
     * <p>
     * 🔒 签发动作发生在<b>服务器侧</b>，口令带出去给面板。顺序不能反——
     * 反过来就是把控制台令牌送进面板机器，那正是这条路线要避免的。
     * @param body 含 label：签给谁，用于日后定向吊销
     * @return 口令明文，仅此一次
     */
    @PostMapping("/api/event-tokens")
    public JSONObject issueEventToken(@RequestBody Map<String, String> body) {
        JSONObject result = new JSONObject();
        String label = body == null ? null : body.get("label");
        if (label == null || label.isBlank()) {
            result.put("success", false);
            // 没有标签就无法定向吊销，只能一次全撤——那就退回了复用控制台令牌时的粒度
            result.put("message", "请填写令牌名称，否则日后无法单独吊销该令牌");
            result.put("reason", "missing_label");
            return result;
        }

        try {
            String token = eventStreamTokens.issue(label.trim(), ConfigUiAccess.actor());
            result.put("success", true);
            result.put("token", token);
            result.put("message", "这是该令牌唯一一次显示，请立即复制保存；关闭后无法再次查看");
            return result;
        } catch (UncheckedIOException e) {
            log.error("配置界面签发只读口令失败", e);
            result.put("success", false);
            result.put("message", "签发没能写进磁盘，请检查数据目录后重试");
            result.put("reason", "write_failed");
            return result;
        }
    }

    /**
     * 吊销一把只读口令
     * <p>
     * 吊销成功即断开用这把口令认证的已有连接，并报告实际断开的数量。
     * @param fingerprint 口令指纹
     * @return 吊销结果
     */
    @PostMapping("/api/event-tokens/{fingerprint}/revoke")
    public JSONObject revokeEventToken(@PathVariable String fingerprint) {
        JSONObject result = new JSONObject();
        try {
            EventStreamTokenService.RevocationResult revoked = eventStreamTokens.revokeAndDisconnect(fingerprint, ConfigUiAccess.actor());
            boolean found = revoked.found();
            result.put("success", found);
            result.put("message", found
                    ? (revoked.disconnected() == 0
                        ? "已吊销，当前没有用它连着的连接"
                        : "已吊销，用这把口令连着的 " + revoked.disconnected() + " 个连接已断开")
                    : "没有找到该有效令牌（可能已被吊销）");
            // not_found 多半是清单过期（别处已经撤过），界面据此重取；写盘失败则不能重取——
            // 盘上还是旧账，刷新只会把同一份旧账再画一遍。两者原先只靠文案区分，而文案是会改的
            if (!found) {
                result.put("reason", "not_found");
            }
        } catch (UncheckedIOException e) {
            log.error("配置界面吊销只读口令失败", e);
            result.put("success", false);
            result.put("message", "吊销没能写进磁盘，请检查数据目录后重试");
            result.put("reason", "write_failed");
        }
        return result;
    }

    private Optional<BotConnectionTester.ChannelSwitch> botChannel() {
        return connectionTesters.orderedStream().findFirst().flatMap(BotConnectionTester::channelSwitch);
    }

    @GetMapping("/api/setup/bot")
    public JSONObject currentBot() {
        JSONObject result = new JSONObject();

        Optional<BotConnectionTester.Connection> current = connectionTesters.orderedStream()
                .findFirst()
                .flatMap(BotConnectionTester::current);

        result.put("configured", current.isPresent());
        current.ifPresent(connection -> {
            result.put("address", connection.address());
            result.put("httpPort", connection.httpPort());
            result.put("websocketPort", connection.websocketPort());
        });

        return result;
    }

    /**
     * 测试机器人连接
     * @param body 请求体，含 address、httpPort、httpToken
     * @return 测试结果
     */
    @PostMapping("/api/setup/test-bot")
    public JSONObject testBot(@RequestBody JSONObject body) {
        JSONObject result = new JSONObject();

        Optional<BotConnectionTester> tester = connectionTesters.orderedStream().findFirst();
        if (tester.isEmpty()) {
            result.put("success", false);
            result.put("message", "未找到可用的机器人适配器，请确认对应插件已加载");
            return result;
        }

        BotConnectionTester.Result outcome = tester.get().test(
                body.getString("address"),
                body.getIntValue("httpPort"),
                body.getString("httpToken"));

        result.put("success", outcome.ok());
        result.put("message", outcome.detail());
        result.put("advice", outcome.advice());
        return result;
    }

    /**
     * 保存机器人连接信息
     * <p>
     * 这些字段位于 senders 列表的元素内部，常规配置页按设计不展示列表元素，
     * 但它们恰恰是唯一一批「不配置就跑不起来」的配置项，因此单独提供写入入口。
     *
     * <h2>先接上，再落盘</h2>
     * 顺序是有意的：<b>要写进文件里的那一条，正是适配器接上之后的现状</b>。
     * 反着来（先写那一条再去接）的话，核心得自己猜这条元素长什么样——而元素里有哪几个键、
     * 平台叫什么名字、推送接口挂在哪个路径，都是适配器一侧的事。
     * （「文件不在就先建一份」是另一回事，它得排在最前面，理由见下面那一段。）
     * <p>
     * 因此写文件失败时，连接<b>已经是接上的</b>。这时如实说「已经接上、但没存下来，
     * 重启后会恢复原状」，而不是笼统报一句保存失败——后者会让人以为什么都没发生，
     * 于是照着一个其实已经通了的连接反复重试。
     * @param body 请求体，含连接信息
     * @return 保存结果
     */
    @PostMapping("/api/setup/bot")
    public JSONObject saveBot(@RequestBody JSONObject body) {
        JSONObject result = new JSONObject();

        Optional<BotConnectionTester> tester = connectionTesters.orderedStream().findFirst();
        if (tester.isEmpty()) {
            result.put("success", false);
            result.put("message", "未找到可用的机器人适配器，请确认对应插件已加载");
            return result;
        }

        String address = trimmed(body.getString("address"));
        String httpToken = trimmed(body.getString("httpToken"));
        String websocketToken = trimmed(body.getString("websocketToken"));

        int httpPort;
        int websocketPort;
        try {
            httpPort = port(body.getString("httpPort"));
            websocketPort = port(body.getString("websocketPort"));
        } catch (NumberFormatException e) {
            result.put("success", false);
            result.put("message", "端口必须为数字：" + e.getMessage());
            return result;
        }

        if (address.isEmpty() && httpToken.isEmpty() && websocketToken.isEmpty()
                && httpPort == 0 && websocketPort == 0) {
            result.put("success", false);
            result.put("message", "没有需要保存的内容");
            return result;
        }

        try {
            // 文件不在时先建出来，且必须赶在适配器去动运行中的配置之前。
            // 这一份是按配置面现算渲染出来的；适配器接下来要往配置面里添一条连接。
            // 顺序反过来的话，渲染的就是一份已经含着刚添那条连接的配置面——
            // 对象列表现在按字段写得出，但那条连接里可能带着本次运行才生成的推送 Token，
            // 写进文件等于替人把「每次启动换一把」改成了「固定一把」。
            fileService.createIfAbsent();
        } catch (IOException e) {
            log.error("建立配置文件失败", e);
            result.put("success", false);
            result.put("message", "保存失败: " + fileService.describeSaveFailure(e));
            return result;
        }

        BotConnectionTester.Applied applied =
                tester.get().apply(address, httpPort, websocketPort, httpToken, websocketToken);
        result.put("live", applied.live());

        String listKey = connectionListKey();
        if (listKey.isEmpty()) {
            result.put("success", false);
            result.put("message", applied.live()
                    ? "连接已建立，但没有适配器声明连接列表的位置，无法写入配置文件"
                    : "没有适配器声明连接列表的位置");
            return result;
        }

        try {
            fileService.writeListItemFields(listKey, 0, applied.configuration());
            log.info("{} 存了机器人连接", ConfigUiAccess.actor());
            result.put("success", true);
            result.put("message", applied.disabled() ? "已保存，" + applied.detail() : applied.live()
                    ? "已保存，此连接已建立：" + applied.detail()
                    : "已保存，重启后生效：" + applied.detail());
        } catch (IOException e) {
            log.error("保存机器人连接信息失败", e);
            result.put("success", applied.live());
            result.put("message", applied.live()
                    ? "连接已建立，但未能写入配置文件，重启后将恢复原状: " + fileService.describeSaveFailure(e)
                    : "保存失败: " + fileService.describeSaveFailure(e));
        }

        return result;
    }

    /**
     * 把端口读成一个数
     * @param value 请求体里的端口，可为 null 或空白
     * @return 端口号，没填时为 0（语义是「这一项不改」）
     */
    private int port(String value) {
        String text = trimmed(value);
        return text.isEmpty() ? 0 : Integer.parseInt(text);
    }

    private String trimmed(String value) {
        return value == null ? "" : value.trim();
    }

    /**
     * 账号登录状态
     * <p>
     * 二维码在服务端渲染成图片返回：界面页面刻意不引入任何外部依赖，客户端无法自行绘制二维码。
     * @return 各平台的登录状态与待扫描的二维码
     */
    @GetMapping("/api/login")
    public JSONObject login() {
        JSONObject result = new JSONObject();
        result.put("success", true);

        JSONArray accounts = new JSONArray();
        loginProviders.orderedStream().forEach(provider -> {
            JSONObject item = new JSONObject();
            item.put("platform", provider.platform());
            // 同一个平台上可以有几个账号，界面按 id 把账号与连接卡配上对、按 id 退出登录
            item.put("id", accountIdOf(provider));
            item.put("optional", provider.optional());
            item.put("onDemand", provider.loginOnDemand());
            item.put("notice", provider.loginNotice().orElse(null));
            item.put("displayName", provider.displayName());
            item.put("loggedIn", provider.isLoggedIn());
            item.put("accountId", provider.accountId().orElse(null));
            item.put("accountName", provider.accountName().orElse(null));
            item.put("disabledReason", provider.disabledReason().orElse(null));
            // 凭据还能用多久，以及到期之后会不会自己续上。答不上的平台给 null，
            // 界面那一侧就不写「还剩几天」——两个字段都写死成一个字段的话，
            // 「没有到期时刻」与「到期时刻是 0」在浏览器里长得一样
            item.put("expiresAt", provider.credentialExpiresAt().map(Instant::toEpochMilli).orElse(null));
            item.put("credentialNote", provider.credentialNote().orElse(null));

            provider.pendingQrCodeContent()
                    .flatMap(content -> QrCodeUtil.generateQrCodeAndGetBase64(content, QR_CODE_IMAGE_SIZE))
                    .ifPresent(base64 -> item.put("qrCode", base64));

            accounts.add(item);
        });

        result.put("accounts", accounts);
        return result;
    }

    /**
     * 退出登录
     * <p>
     * 按账号标识找人。请求里只有 platform 时（早先的页面脚本就是这么发的），把它当作标识：
     * 平台主账号的标识缺省就是平台名，这样找到的仍是原来那一个，而不是同一平台上恰好排在前面的另一个账号。
     * @param body 请求体，id 字段为账号标识；没有 id 时读 platform
     * @return 退出结果
     */
    @PostMapping("/api/login/logout")
    public JSONObject logout(@RequestBody JSONObject body) {
        JSONObject result = new JSONObject();
        String id = accountIdOf(body);

        Optional<AccountLoginProvider> provider = loginProvider(id);

        if (provider.isEmpty()) {
            result.put("success", false);
            result.put("message", "未找到平台 " + id);
            return result;
        }

        try {
            AccountLoginProvider account = provider.get();
            // 按需扫码的账号被配置停用时，退出什么都不做：如实说没清，不说「已清除」
            Optional<String> disabled = account.loginOnDemand() ? account.disabledReason() : Optional.empty();
            account.logout();
            result.put("success", true);
            result.put("message", disabled.isPresent()
                    ? "这个账号已停用，没有清除任何东西：" + disabled.get()
                    : account.loginOnDemand()
                    ? "已退出登录，本机保存的凭据已清除"
                    : "已退出登录，请扫描新的二维码重新登录");
            log.info("{} 退出了平台 {} 的登录", ConfigUiAccess.actor(), id);
        } catch (Exception e) {
            log.error("退出 {} 的登录失败", id, e);
            result.put("success", false);
            result.put("message", "退出登录失败: " + e.getMessage());
        }

        return result;
    }

    /**
     * 开始一轮扫码登录
     * <p>
     * 只给按需扫码的账号用（见 {@link AccountLoginProvider#loginOnDemand()}）：它们平时不备二维码，
     * 有人点了才去取。立即返回，二维码随后出现在 {@code /api/login} 里。
     * @param body 请求体，id 字段为账号标识
     * @return 结果
     */
    @PostMapping("/api/login/start")
    public JSONObject startLogin(@RequestBody JSONObject body) {
        JSONObject result = new JSONObject();
        String id = accountIdOf(body);

        Optional<AccountLoginProvider> provider = loginProvider(id);
        if (provider.isEmpty() || !provider.get().loginOnDemand()) {
            result.put("success", false);
            result.put("message", provider.isEmpty() ? "未找到账号 " + id : "这个账号无需在此发起扫码");
            return result;
        }

        try {
            result.put("message", provider.get().startLogin());
            result.put("success", true);
            log.info("{} 发起了账号 {} 的扫码登录", ConfigUiAccess.actor(), id);
        } catch (Exception e) {
            log.error("发起 {} 的扫码登录失败", id, e);
            result.put("success", false);
            result.put("message", "发起扫码登录失败: " + e.getMessage());
        }
        return result;
    }

    private static String accountIdOf(JSONObject body) {
        if (body == null) {
            return "";
        }
        String id = body.getString("id");
        return id == null || id.isBlank() ? String.valueOf(body.getString("platform")) : id;
    }

    private Optional<AccountLoginProvider> loginProvider(String id) {
        return loginProviders.orderedStream()
                .filter(item -> accountIdOf(item).equals(id))
                .findFirst();
    }

    /**
     * 账号标识；实现没给（返回空）时退回平台名，与接口的缺省一致
     */
    private static String accountIdOf(AccountLoginProvider provider) {
        String id = provider.id();
        return id == null || id.isBlank() ? String.valueOf(provider.platform()) : id;
    }

    /**
     * 发送测试消息
     * <p>
     * 配置完成后若无法当场验证，群号写错、Token 不匹配、OneBot 未启动、机器人不在群里这四类错误的
     * 表现完全一样：什么都不发生。此处直接发一条消息并把推送接口的原始响应回显出来，
     * 让使用者立刻知道通没通、卡在哪。
     * @param body 请求体，含 platform、type、num，可选 content
     * @return 发送结果与原始响应
     */
    @PostMapping("/api/test-message")
    public JSONObject testMessage(@RequestBody JSONObject body) {
        JSONObject result = new JSONObject();

        String platform = body.getString("platform");
        Integer type = body.getInteger("type");
        Long num = body.getLong("num");

        if (platform == null || platform.isBlank() || type == null || num == null) {
            result.put("success", false);
            result.put("message", "请填写完整的推送平台、类型与号码");
            return result;
        }

        // of() 对未知取值返回 UNKNOWN 而非抛异常，必须显式判断，否则会带着「未知类型」一路发下去
        PushTargetType targetType = PushTargetType.of(type);
        if (targetType == PushTargetType.UNKNOWN) {
            result.put("success", false);
            result.put("message", "推送类型必须为 " + PushTargetType.GROUP.getCode() + "（群聊）或 "
                    + PushTargetType.FRIEND.getCode() + "（私聊）");
            return result;
        }

        String content = body.getString("content");
        if (content == null || content.isBlank()) {
            content = "这是一条来自 NovaBot 的测试消息，收到即表示推送链路正常。";
        }

        // 必须走 create：它负责填充顺序号与创建时间，并处理 {next} 分条，直接 new 会漏字段
        List<Message> messages = Message.create(platform, targetType, num, content);
        if (messages.isEmpty()) {
            result.put("success", false);
            result.put("message", "消息内容为空");
            return result;
        }

        log.info("{} 向会话 {}:{}:{} 发送测试消息", ConfigUiAccess.actor(), platform, type, num);
        try {
            JSONObject raw = null;
            JSONObject failure = null;
            int sent = 0;
            int skipped = 0;

            for (Message message : messages) {
                JSONObject current = messageSender.sendNow(message);

                // 返回 null 表示这一条被**有意跳过**，不是失败：拦截器取消，
                // 或 @全体成员 因无权限、超配额被摘掉后整条为空。
                // 此时必须继续发后面的分条——{next} 会把「{at=all}」与正文拆成两条，
                // 跳过前者就中断的话，正文会一起没了（这个坑真踩过）
                if (current == null) {
                    skipped++;
                    continue;
                }

                raw = current;
                if (!Integer.valueOf(0).equals(current.getInteger("code"))) {
                    failure = current;
                    break;
                }
                sent++;
            }

            boolean ok = failure == null && sent > 0;
            result.put("success", ok);
            result.put("raw", raw);

            if (ok) {
                result.put("message", skipped == 0
                        ? "已发送，请到对应会话中确认是否收到"
                        : "已发送（有 " + skipped + " 条被跳过，多为 @全体成员 无权限或超出每日配额），请到对应会话中确认");
            } else if (failure != null && failure.getBooleanValue(PlatformDeliveryGate.BLOCKED)) {
                result.put("message", failure.getString("message"));
            } else if (failure != null) {
                result.put("message", "发送失败：" + failure.getString("message"));
                result.put("advice", "常见原因：目标号填错、机器人不在该群、机器人程序未启动、Token 不匹配。"
                        + "可到「连接」页的「机器人」卡查看连接状态");
            } else {
                result.put("message", "消息全部被跳过，未实际发出");
                result.put("advice", "可能是推送被拦截器取消，或消息只含 @全体成员 而机器人没有该权限。"
                        + "详情见日志");
            }
        } catch (Exception e) {
            log.error("发送测试消息失败", e);
            result.put("success", false);
            result.put("message", "发送失败：" + e.getMessage());
        }

        return result;
    }

    /*
     * 列出历史备份与回滚到某一份的那两个端点曾经在这里，5.1 随编辑器一并撤掉。
     *
     * 它们是配置文件编辑器的配套：编辑器撤了，「改坏了滚回去」这件事也就没有了界面入口。
     * 备份本身照旧生成——每次保存前 ConfigurationFileService 都留一份带时间戳的 .bak，
     * 那是文件系统上的东西，运维在服务器上直接改回来即可。
     */

    /**
     * 读取推送配置 datasource.json
     * @return 推送配置
     */
    @GetMapping("/api/datasource")
    public JSONObject datasource() {
        synchronized (DATASOURCE_LOCK) {
            return readDatasource();
        }
    }

    private JSONObject readDatasource() {
        JSONObject result = new JSONObject();

        try {
            Path path = Path.of(properties.getDatasource().getJsonPath());
            String content = Files.exists(path) ? Files.readString(path, StandardCharsets.UTF_8) : "[]";

            result.put("success", true);
            result.put("content", content);
        } catch (IOException e) {
            log.error("读取推送配置失败", e);
            result.put("success", false);
            result.put("message", "读取失败: " + e.getMessage());
        }

        return result;
    }

    /**
     * 保存推送配置 datasource.json
     * <p>
     * 写入前除校验 JSON 格式外还检查语义：处理器类名与推送平台写错时，运行期只表现为
     * 「这个主播没有推送」，排查成本极高，因此必须在保存时就拦下。
     * @param body 请求体，content 字段为新内容
     * @return 保存结果
     */
    @PostMapping("/api/datasource")
    public ResponseEntity<JSONObject> saveDatasource(@RequestBody JSONObject body) {
        synchronized (DATASOURCE_LOCK) {
            return writeDatasource(body, "覆盖了整份推送配置");
        }
    }

    private ResponseEntity<JSONObject> writeDatasource(JSONObject body, String action) {
        return writeDatasource(body, action, null);
    }

    private ResponseEntity<JSONObject> writeDatasource(JSONObject body, String action, Set<String> submitted) {
        JSONObject result = new JSONObject();

        String content = body.getString("content");
        JSONArray previous;
        try {
            previous = readDatasourceUsers();
        } catch (IOException | RuntimeException malformed) {
            log.warn("旧推送配置无法读取，将以新配置记录本次操作", malformed);
            previous = new JSONArray();
        }
        JSONArray requested = null;
        try {
            requested = JSONArray.parseArray(content);
        } catch (RuntimeException malformed) {
            // 格式错误仍由校验器给出可读说明。
        }
        Set<String> changed = submitted;
        if (changed == null && requested != null) {
            changed = ConfigurationValidator.changedUsers(previous, requested);
        }
        List<String> issues = validator.validateDatasource(content, senderService.getSenderNames(), changed);
        if (issues.isEmpty() && requested != null) {
            issues = ConfigurationValidator.validateAssistantRevenue(requested, submitted);
        }
        if (!issues.isEmpty()) {
            result.put("success", false);
            result.put("message", "推送配置有误，已拒绝保存");
            result.put("issues", issues);
            return ResponseEntity.badRequest().body(result);
        }

        // 超员在数据源那一层也拦得住，但那层只会拒收并写一行日志：界面照样回「已保存」，
        // 而多出来的几位从此不会被监控，使用者在界面上完全看不出来。所以保存这一步得自己说清楚
        int enabledStreamers = countEnabledStreamers(content);
        if (enabledStreamers > MonitorLimit.MAX_STREAMERS) {
            result.put("success", false);
            result.put("message", "最多同时监控 " + MonitorLimit.MAX_STREAMERS + " 位主播（本次提交 " + enabledStreamers + " 位）");
            return ResponseEntity.badRequest().body(result);
        }

        Path path = Path.of(properties.getDatasource().getJsonPath());
        try {
            if (Files.exists(path)) {
                recordBackupOutcome(new TimestampedFileBackup(path, backupClock)
                        .backupForSave(properties.getConfigUi().getBackupKeep()));
            }
            DurableFiles.replace(path, content);
            try {
                ConfigUiOperationAdvice.datasourceChanged(previous, JSONArray.parseArray(content));
            } catch (RuntimeException error) {
                log.warn("推送配置操作记录失败，配置已保存，将继续重载", error);
            }
            if (dataSource instanceof org.frostnova.nova.core.datasource.JsonDataSource json) json.reload();

            result.put("success", true);
            result.put("message", "已保存，配置已生效");
            log.info("{} {}", ConfigUiAccess.actor(), action);
        } catch (IOException e) {
            log.error("保存推送配置失败", e);
            result.put("success", false);
            result.put("message", "保存失败: " + SaveFailureText.explain(e, path));
        }

        return ResponseEntity.ok(result);
    }

    private static final Object DATASOURCE_LOCK = org.frostnova.nova.core.service.DatasourceChannelStore.LOCK;

    private static final String DATASOURCE_CONFLICT = "这位主播的配置刚被别人改过，请重新载入";

    /** 导航只带身份、开关、通知类型和模板是否自定义，不带消息正文与参数。 */
    @GetMapping("/api/datasource/users")
    public JSONObject datasourceUsers() {
        synchronized (DATASOURCE_LOCK) {
            try {
                JSONArray summaries = new JSONArray();
                for (Object item : readDatasourceUsers()) {
                    JSONObject user = (JSONObject) item;
                    if (!ConfigUiAccess.visible(user.getString("platform"), user.getLong("uid"))) continue;
                    JSONObject summary = fields(user, "platform", "uid", "enabled", "roomId");
                    JSONArray targets = new JSONArray();
                    for (Object entry : user.getJSONArray("targets") == null ? new JSONArray() : user.getJSONArray("targets")) {
                        JSONObject target = (JSONObject) entry;
                        JSONObject brief = fields(target, "platform", "type", "num", "enabled");
                        JSONArray messages = new JSONArray();
                        for (Object messageEntry : target.getJSONArray("messages") == null ? new JSONArray() : target.getJSONArray("messages")) {
                            JSONObject message = (JSONObject) messageEntry;
                            messages.add(fields(message, "handler", "enabled").fluentPut("_custom", datasourceMessageCustom(message)));
                        }
                        brief.put("messages", messages);
                        targets.add(brief);
                    }
                    summary.put("targets", targets);
                    summaries.add(summary);
                }
                return new JSONObject().fluentPut("success", true).fluentPut("users", summaries);
            } catch (IOException | RuntimeException e) {
                return datasourceError("读取推送配置 datasource.json 失败: " + e.getMessage());
            }
        }
    }

    @GetMapping("/api/datasource/users/{platform}/{uid}")
    public JSONObject datasourceUser(@PathVariable String platform, @PathVariable String uid) {
        return readDatasourceUser(platform, uid, false);
    }

    @GetMapping("/api/datasource/users/{platform}/{uid}/version")
    public JSONObject datasourceUserVersion(@PathVariable String platform, @PathVariable String uid) {
        return readDatasourceUser(platform, uid, true);
    }

    private JSONObject readDatasourceUser(String platform, String uid, boolean versionOnly) {
        synchronized (DATASOURCE_LOCK) {
            try {
                JSONObject user = findDatasourceUser(readDatasourceUsers(), platform, uid);
                if (user == null) return datasourceError("未找到这位主播，请重新载入").fluentPut("missing", true);
                JSONObject result = new JSONObject().fluentPut("success", true).fluentPut("version", datasourceVersion(user));
                if (!versionOnly) result.put("user", user);
                return result;
            } catch (IOException | RuntimeException e) {
                return datasourceError("读取推送配置 datasource.json 失败: " + e.getMessage());
            }
        }
    }

    @PostMapping("/api/datasource/users")
    public ResponseEntity<JSONObject> addDatasourceUser(@RequestBody JSONObject body) {
        return changeDatasourceUser(null, null, body, "add");
    }

    @PostMapping("/api/datasource/users/{platform}/{uid}")
    public ResponseEntity<JSONObject> saveDatasourceUser(@PathVariable String platform, @PathVariable String uid,
                                                        @RequestBody JSONObject body) {
        return changeDatasourceUser(platform, uid, body, "save");
    }

    @PostMapping("/api/datasource/users/{platform}/{uid}/delete")
    public ResponseEntity<JSONObject> deleteDatasourceUser(@PathVariable String platform, @PathVariable String uid,
                                                          @RequestBody JSONObject body) {
        return changeDatasourceUser(platform, uid, body, "delete");
    }

    private ResponseEntity<JSONObject> changeDatasourceUser(String platform, String uid, JSONObject body, String action) {
        synchronized (DATASOURCE_LOCK) {
            try {
                JSONObject replacement = body.getJSONObject("user");
                if ("add".equals(action)) {
                    if (replacement == null || replacement.getString("platform") == null || replacement.getString("uid") == null) {
                        return ResponseEntity.badRequest().body(datasourceError("请提供主播的平台与 uid"));
                    }
                    platform = replacement.getString("platform");
                    uid = replacement.getString("uid");
                }
                JSONArray users = readDatasourceUsers();
                JSONObject current = findDatasourceUser(users, platform, uid);
                if ("add".equals(action) ? current != null
                        : current == null || !datasourceVersion(current).equals(body.getString("version"))) {
                    return ResponseEntity.status(HttpStatus.CONFLICT).body(datasourceError("add".equals(action) ? "这位主播已经添加过了" : DATASOURCE_CONFLICT)
                            .fluentPut("conflict", true).fluentPut("missing", current == null));
                }
                if (!"delete".equals(action) && (replacement == null
                        || !Objects.equals(platform, replacement.getString("platform"))
                        || !Objects.equals(uid, replacement.getString("uid")))) {
                    return ResponseEntity.badRequest().body(datasourceError("主播的平台与 uid 不可更改"));
                }
                if ("save".equals(action) && ConfigUiAccess.memberAccount() != null) {
                    String issue = validateMemberTargets(current, replacement);
                    if (issue != null) return ResponseEntity.badRequest().body(datasourceError(issue));
                }
                if ("save".equals(action)) {
                    // 摘要与向导可能没有名单字段；只有显式提供（包括空数组）才替换。
                    for (String field : List.of("dynamicBlockWords", "wordCloudBlockWords", "wordCloudExcludeUids")) {
                        if (!replacement.containsKey(field) && current.containsKey(field)) {
                            replacement.put(field, current.get(field));
                        }
                    }
                }
                String description = switch (action) {
                    case "add" -> "加了主播 ";
                    case "delete" -> "删了主播 ";
                    default -> "存了主播 ";
                } + ConfigUiAudit.streamer(dataSource, platform, uid) + ("delete".equals(action) ? "" : " 的推送配置");
                if ("delete".equals(action)) users.remove(current);
                else if (current == null) users.add(replacement);
                else users.set(users.indexOf(current), replacement);

                ResponseEntity<JSONObject> response = writeDatasource(new JSONObject().fluentPut("content", formatDatasource(users, 0)), description, Set.of(platform + ":" + uid));
                if (response.getBody().getBooleanValue("success") && !"delete".equals(action)) {
                    response.getBody().put("version", datasourceVersion(replacement));
                }
                return response;
            } catch (IOException | RuntimeException e) {
                return ResponseEntity.ok(datasourceError("保存推送配置失败: " + e.getMessage()));
            }
        }
    }

    private String validateMemberTargets(JSONObject current, JSONObject replacement) {
        JSONArray oldTargets = current.getJSONArray("targets");
        JSONArray targets = replacement.getJSONArray("targets");
        if (targets == null) return null;
        for (int index = 0; index < targets.size(); index++) {
            JSONObject target = targets.getJSONObject(index);
            JSONObject previous = oldTargets == null ? null : oldTargets.stream().map(item -> (JSONObject) item).filter(old ->
                    Objects.equals(old.getString("platform"), target.getString("platform"))
                    && Objects.equals(old.getInteger("type"), target.getInteger("type"))
                    && Objects.equals(old.getLong("num"), target.getLong("num"))).findFirst().orElse(null);
            if (ConfigurationValidator.assistantEnabled(target) && !ConfigurationValidator.assistantEnabled(previous)) {
                return "问数开关只有管理员能打开";
            }
            if (previous != null) continue;
            String platform = target.getString("platform");
            Long num = org.frostnova.nova.core.config.ui.auth.ConfigUiStreamerId.positiveDecimal(target.get("num"));
            Integer code = target.getInteger("type");
            PushTargetType type = code == null ? null : PushTargetType.of(code);
            if (platform == null || num == null || type == null || type == PushTargetType.UNKNOWN)
                return "请填写完整的推送平台、会话类型与号码";
            var lookup = targetLookups.orderedStream().filter(item -> item.supports(platform)).findFirst();
            if (lookup.isEmpty()) return "无法核实会话 " + num + "，请联系管理员检查推送平台";
            var found = lookup.get().lookup(platform, type, num, ConfigUiAccess.memberAccount());
            if (!found.found()) return "会话 " + num + "：" + found.message();
        }
        return null;
    }

    private boolean datasourceMessageCustom(JSONObject message) {
        String name = message.getString("handler");
        if (name == null) return false;
        var handler = handlerService.getHandler(name);
        JSONObject params = message.getJSONObject("params");
        if (handler.isEmpty() || params == null) return false;
        JSONObject defaults = templateDefaults.paramsOf(handler.get());
        Set<String> known = new LinkedHashSet<>(defaults.keySet());
        handler.get().options().forEach(option -> known.add(option.key()));
        known.add(AtMode.PARAM_KEY);
        return params.entrySet().stream().anyMatch(entry -> known.contains(entry.getKey())
                && (!defaults.containsKey(entry.getKey())
                || !Objects.equals(String.valueOf(entry.getValue()), String.valueOf(defaults.get(entry.getKey())))));
    }

    private JSONArray readDatasourceUsers() throws IOException {
        Path path = Path.of(properties.getDatasource().getJsonPath());
        String content = Files.exists(path) ? Files.readString(path, StandardCharsets.UTF_8) : "[]";
        if (content.startsWith("\uFEFF")) content = content.substring(1);
        if (content.isBlank()) return new JSONArray();
        JSONArray users = JSONArray.parseArray(content);
        if (users == null) throw new IllegalArgumentException("配置应为数组");
        return users;
    }

    /** 与推送页 JSON.stringify 的两格缩进一致，保留 null 与空容器，不写展示字段。 */
    public static String formatDatasource(Object value, int depth) {
        String indent = "  ".repeat(depth);
        String childIndent = indent + "  ";
        if (value instanceof Map<?, ?> map) {
            List<String> fields = new ArrayList<>();
            map.forEach((key, item) -> {
                if (!String.valueOf(key).startsWith("_")) {
                    fields.add(childIndent + JSONObject.toJSONString(key) + ": " + formatDatasource(item, depth + 1));
                }
            });
            return fields.isEmpty() ? "{}" : "{\n" + String.join(",\n", fields) + "\n" + indent + "}";
        }
        if (value instanceof List<?> list) {
            List<String> items = list.stream().map(item -> childIndent + formatDatasource(item, depth + 1)).toList();
            return items.isEmpty() ? "[]" : "[\n" + String.join(",\n", items) + "\n" + indent + "]";
        }
        return JSONObject.toJSONString(value);
    }

    private JSONObject findDatasourceUser(JSONArray users, String platform, String uid) {
        for (Object entry : users) {
            JSONObject user = (JSONObject) entry;
            if (Objects.equals(platform, user.getString("platform")) && Objects.equals(uid, user.getString("uid"))) return user;
        }
        return null;
    }

    private JSONObject fields(JSONObject source, String... keys) {
        JSONObject result = new JSONObject();
        for (String key : keys) if (source.containsKey(key)) result.put(key, source.get(key));
        return result;
    }

    private JSONObject datasourceError(String message) {
        return new JSONObject().fluentPut("success", false).fluentPut("message", message);
    }

    /** 对象键序与空白不影响版本，数组顺序及所有配置字段都参与摘要。 */
    private Object canonicalDatasource(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, item) -> sorted.put(String.valueOf(key), canonicalDatasource(item)));
            return sorted;
        }
        if (value instanceof List<?> list) return list.stream().map(this::canonicalDatasource).toList();
        return value;
    }

    private String datasourceVersion(JSONObject user) {
        try {
            byte[] bytes = JSONObject.toJSONString(canonicalDatasource(user)).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 备份这一步的结果落到日志页：跳过时记「没留备份」，留成时只有真裁掉了旧份才记一条
     * <p>
     * 与 {@link ConfigurationFileService} 里配置文件那一路同一套字段：同一件事在日志页上
     * 时有时无，比两边都不记更难查——使用者会以为「这一次没删」。
     * @param outcome 保存前的备份这一步的结果
     */
    private void recordBackupOutcome(TimestampedFileBackup.BackupOutcome outcome) {
        if (outcome.skipped()) {
            timeline.record(outcome.skippedEvent("推送配置"));
            return;
        }
        if (outcome.pruned().isEmpty()) {
            return;
        }

        // 一份没删的时候什么也不记：每次保存都记一条「清理了 0 份」，
        // 会让日志页上真正删掉东西的那几条淹在里面
        int keep = properties.getConfigUi().getBackupKeep();
        timeline.record(TimelineEvent.of(TimelineEventType.BACKUP_PRUNED, TimelineEvent.Level.INFO)
                .text("推送配置备份留 " + keep + " 份，清掉最旧的 " + outcome.pruned().size() + " 份")
                .detail("keep", String.valueOf(keep))
                .detail("pruned", String.join(",", outcome.pruned()))
                .build());
    }

    /**
     * 统计推送配置中启用的主播数
     * <p>
     * 缺少 enabled 字段的按启用计，与数据源加载时的认法保持一致；内容不是数组时返回 0，
     * 交由前面的格式校验去回绝，这里不重复报同一件事。
     * @param content 推送配置内容
     * @return 启用的主播数
     */
    private int countEnabledStreamers(String content) {
        JSONArray users;
        try {
            users = JSONArray.parseArray(content);
        } catch (Exception e) {
            return 0;
        }

        if (users == null) {
            return 0;
        }

        int count = 0;
        for (int i = 0; i < users.size(); i++) {
            JSONObject user;
            try {
                user = users.getJSONObject(i);
            } catch (Exception e) {
                continue;
            }

            if (user != null && !Boolean.FALSE.equals(user.getBoolean("enabled"))) {
                count++;
            }
        }

        return count;
    }

    /**
     * 运行状态
     * @return 健康状况、当前已加载的推送用户与运行信息
     */
    @GetMapping("/api/status")
    public JSONObject status() {
        if (ConfigUiAccess.memberAccount() != null) return memberStatus();
        JSONObject result = new ConsoleJsonBody();
        result.put("success", true);
        result.put("health", health());
        botChannel().ifPresent(channel -> result.put("botChannel", channel));

        List<Map<String, Object>> users = new ArrayList<>();
        dataSource.getAllUsers().forEach(user -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("uid", user.getUid());
            item.put("uname", streamerNames.uname(user));
            item.put("roomId", user.getRoomId());
            item.put("platform", user.getPlatform());
            item.put("enabled", user.getEnabled());
            item.put("targets", user.getTargets().size());
            users.add(item);
        });

        Runtime runtime = Runtime.getRuntime();
        JSONObject runtimeInfo = new JSONObject();
        runtimeInfo.put("heapUsedMb", (runtime.totalMemory() - runtime.freeMemory()) / 1024 / 1024);
        runtimeInfo.put("heapMaxMb", runtime.maxMemory() / 1024 / 1024);
        // Thread.activeCount() 只统计当前线程组及其子组，在 Web 请求线程上调用会漏掉大量线程，
        // 实测同一时刻它报 15 而实际存活的 Java 线程为 25。改用 JVM 级别的线程计数。
        // 注意该值不含 VM Thread、编译器线程等 JVM 内部原生线程，因此会小于线程转储的条目数。
        runtimeInfo.put("threads", ManagementFactory.getThreadMXBean().getThreadCount());
        runtimeInfo.put("processors", runtime.availableProcessors());
        // 数据目录所在盘还剩多少。档位在服务端判好再发（diskFreeMb 与 diskLevel）：
        // 阈值只养这一份，界面照着画。量不到时两个键都不发（缺席即没有），
        // 那一格写「—」——发 0 会读成「盘已满」，发编出来的数更糟
        long diskUsable = usableSpaceBytes();
        if (diskUsable >= 0) {
            runtimeInfo.put("diskFreeMb", diskUsable / 1024 / 1024);
            runtimeInfo.put("diskLevel", diskLevel(diskUsable));
        }

        result.put("users", users);
        result.put("runtime", runtimeInfo);
        // 侧栏上显示的版本号。真源是构建期生成的 build-info，不在界面里另写一份——
        // 写死一份的表现是升级之后侧栏还显示旧版本，而没有任何东西会发现这件事。
        // 从源码直接跑（未经打包）时没有 build-info，此时回空串：界面上那一格空着，
        // 比显示一个编出来的版本号要好
        result.put("version", buildVersion());
        // 该提示的新版：侧栏药丸、点开的小面板与首页那条软待办共用这一块。没有新版时整块不下发——
        // 这类字段的读法是「缺席即没有」，与 queue 那种「键必须在、值可以为 0」不是同一种约定，
        // 多发一个空对象只会让界面多一种两头都没定义的中间态。
        // 还没配主播的机器不下发：它连一个主播都还没配，最不该在那一屏上被「有新版」带走。
        // 不按配置文件在不在判——同意使用协议就会写出 application.yml，按文件判的话
        // 刚装好的机器也会挂药丸。
        if (!users.isEmpty()) {
            updateCheck.pendingUpdate().ifPresent(update -> {
                JSONObject updateJson = new JSONObject();
                updateJson.put("latestVersion", update.version());
                updateJson.put("notes", update.notes());
                updateJson.put("url", update.url());
                result.put("update", updateJson);
            });
        }
        // 设置页底部要显示「配置文件在哪」。路径由定位配置文件的那个服务给，不在界面里写死：
        // 写死的那一份在换了工作目录或用 -Dspring.config.location 指过别处时会指错地方
        result.put("configPath", fileService.describeConfigPath());
        // 上限由后端下发，界面不再各写一份，免得两边对不上
        result.put("streamerLimit", MonitorLimit.MAX_STREAMERS);
        result.put("pushEnabled", properties.getPush().isEnabled());
        // 保存过、仍等着重启的那几项。放在这里而不是让界面自己记：这条提示的寿命是「到下次重启为止」，
        // 而只有服务端知道自己是不是刚起来的。记在浏览器里的话，重启完那条提示还挂着
        result.put("restartPending", runtimeApplier.getPendingRestart());
        // 供界面填充「发送测试消息」的推送平台下拉框，避免让使用者手打平台名
        result.put("senders", senderService.getSenderNames().stream().sorted().toList());
        includeSenderMetadata(result);
        // 这台控制台上没上锁。取自签发会话的那一处，界面不另按配置项自己判一遍——
        // 「有没有口令」与「口令登录启不启用」在配置面上不是同一件事，各判各的迟早会说两种话
        result.put("locked", authService.isEnabled());
        result.put("quiet", quiet());
        result.put("live", liveNow());
        result.put("today", todayPushCounts());
        result.put("queue", queue());
        result.put("alerts", alerts());
        return result;
    }

    private String buildVersion() {
        BuildProperties build = buildProperties.getIfAvailable();
        return build == null ? "" : Optional.ofNullable(build.getVersion()).orElse("");
    }

    private JSONObject memberStatus() {
        JSONArray users = new JSONArray();
        for (var user : new ConfigUiConfiguredUsers(properties).users(dataSource.getAllUsers())) {
            if (!ConfigUiAccess.visible(user.getPlatform(), user.getUid())) continue;
            users.add(JSONObject.of("uid", user.getUid(), "uname", streamerNames.uname(user), "roomId", user.getRoomId(),
                    "platform", user.getPlatform(), "enabled", user.getEnabled(), "targets", user.getTargets().stream()
                            .filter(target -> !Boolean.FALSE.equals(target.getEnabled())).count()));
        }
        JSONObject result = JSONObject.of("success", true, "version", buildVersion(), "users", users, "locked", authService.isEnabled(),
                "pushEnabled", properties.getPush().isEnabled(),
                "senders", senderService.getSenderNames().stream().sorted().toList(),
                "quiet", quiet(), "live", liveNow(), "today", todayPushCounts());
        includeSenderMetadata(result);
        return result;
    }

    private void includeSenderMetadata(JSONObject result) {
        var names = senderService.getSenderDisplayNames();
        if (!names.isEmpty()) result.put("senderDisplayNames", names);
        Map<String, String> adapters = new LinkedHashMap<>();
        connectionTesters.orderedStream().forEach(tester -> {
            for (String sender : tester.configuredSenders()) adapters.putIfAbsent(sender, tester.adapter());
        });
        if (!adapters.isEmpty()) result.put("senderAdapters", adapters);
    }

    /**
     * 数据目录所在盘的可用字节数
     * <p>
     * 「磁盘剩余」那一行量的是数据目录那块盘：数据与日志都写在它上面，别处再空也帮不上。
     * 目录按定位直播数据的那一份算（与运行状态、报告同一处）。首启时它可能还没建，
     * 上溯到最近的已存在祖先去问那块盘——不然最该看见这一行的新机器上它永远是「—」。
     * 取不到时给 -1：那是「量不到」的记号，不是 0。包私有给测试留一道缝，
     * 捏造的读数从这里喂，两档阈值才量得全。
     */
    long usableSpaceBytes() {
        try {
            Path parent = Path.of(properties.getLive().getLiveDataPath()).toAbsolutePath().getParent();
            while (parent != null && !Files.exists(parent)) {
                parent = parent.getParent();
            }
            return parent == null ? -1 : Files.getFileStore(parent).getUsableSpace();
        } catch (Exception e) {
            // 一块盘取不到不该让整份运行状态陪葬：堆内存那几行与此无关
            return -1;
        }
    }

    /**
     * 磁盘剩余的两档：不足 2GB 黄、不足 500MB 红，压线的那个字节留在高一档
     * <p>
     * 阈值取的是「还够不够再写几场直播的数据与日志」：一场的弹幕原文与事件流水
     * 合计以百 MB 计，只剩两三场余量时使用者就该去清盘了。
     */
    static String diskLevel(long usableBytes) {
        if (usableBytes < 500L * 1024 * 1024) {
            return "err";
        }
        if (usableBytes < 2L * 1024 * 1024 * 1024) {
            return "warn";
        }
        return "ok";
    }

    /**
     * 三张告警卡各自配好了没有
     * <p>
     * 首页那条「告警有死角」要按 Webhook 与邮件这两位决定出不出——插件通道配没配都出，
     * 它催的是掉线时还有一路能叫到人。判定与设置页药丸同源，见 {@link AlertReadiness}：
     * 插件通道问告警通道是否可用、Webhook 看地址空不空、邮件也问通道是否可用。
     * 通道键来自已登记的 {@link AlertChannel}；没有那只 bean 时对应键消失，而不是报 false。
     * Webhook 由核心自算，不依赖通道 bean 在不在。
     * <p>
     * 邮件不能看配置文件：真的发信认的 SMTP 主机是 Spring 启动时从环境里取的
     * （{@code spring.mail.host} 可被环境变量越过文件改掉），文件里填着不等于此刻发得出去。
     * 通道的 {@code isAvailable()} 用的是此刻发信认的那一份：设置页上没改过时是启动时的，
     * 改过之后是保存时按新值重建发信器用的那个，与发信同源。
     */
    private JSONObject alerts() {
        JSONObject json = new JSONObject();
        for (AlertChannel channel : alertService.declaredChannels()) {
            json.put(channel.id(), channel.isAvailable());
        }
        NovaCoreProperties.Alert alert = properties.getAlert();
        json.put("webhook", StringUtil.isNotBlank(alert.getWebhookUrl()));
        return json;
    }

    /**
     * 适配器申报的连接列表路径。没有申报时为空。
     */
    private String connectionListKey() {
        return botConnections.orderedStream()
                .map(BotConnectionContributor::connectionListKey)
                .filter(key -> key != null && !key.isBlank())
                .findFirst()
                .orElse("");
    }

    /**
     * 记下「这个版本先不提醒」
     * <p>
     * 版本由服务端认定而不是照单全收客户端送来的串：这一动作的真源是页面上那颗按钮，
     * 而隔了几天才送达的请求或乱填的版本号不该被记成使用者的选择。没记下时
     * {@code success=false}，界面据此重取一次状态。
     * @param body 请求体，version 字段为要跳过的版本号
     * @return 记下了没有
     */
    @PostMapping("/api/version/skip")
    public JSONObject skipVersion(@RequestBody JSONObject body) {
        JSONObject result = new JSONObject();
        String version = body == null ? "" : Optional.ofNullable(body.getString("version")).orElse("");
        boolean recorded = updateCheck.skip(version);
        result.put("success", recorded);
        if (recorded) {
            log.info("配置界面已记下版本 {} 先不提醒", version);
        }
        return result;
    }

    /**
     * 发送队列此刻积压多少、累计丢过多少
     * <p>
     * 机器人掉线时消息不会立刻消失，而是在队列里排着——排到队满才开始丢最旧的那条。
     * 连接页上那张卡因此要把这个数写出来：光说「连不上」答不了「刚才那条开播通知还在不在」，
     * 而这两件事使用者关心的程度完全不同。
     * <p>
     * 累计丢弃数一并给：积压回落到 0 有两种走法——发出去了，和被丢掉了，
     * 只看积压数这两种长得一模一样。
     * @return 队列状况
     */
    private JSONObject queue() {
        JSONObject json = new JSONObject();
        json.put("pending", messageSender.getPendingCount());
        json.put("dropped", messageSender.getDroppedCount());
        return json;
    }

    /**
     * 静音时段：此刻在不在，以及区间是什么
     * <p>
     * 「在不在」由推送闸门算，界面不照起止时刻自己判一遍：跨零点、起止相同、格式不对
     * 这几条规则只该有一份实现，两份的分叉表现是屏幕上写着「静音中」而推送照发。
     * @return 静音时段状态
     */
    private JSONObject quiet() {
        NovaCoreProperties.Push push = properties.getPush();
        JSONObject json = new JSONObject();
        json.put("active", pushGate.inQuietHours());
        json.put("start", push.getQuietStart());
        json.put("end", push.getQuietEnd());
        return json;
    }

    /**
     * 此刻正在直播的主播
     * <p>
     * 只列监听清单里的：直播状态是按 平台 + uid 记的，而「这台机器该关心谁」
     * 由推送配置说了算。反过来遍历状态里的全部键的话，删掉主播之后他还会挂在首页上。
     * @return 在播的主播
     */
    private JSONArray liveNow() {
        JSONArray items = new JSONArray();

        boolean member = ConfigUiAccess.memberAccount() != null;
        var users = member ? new ConfigUiConfiguredUsers(properties).users(dataSource.getAllUsers()) : dataSource.getAllUsers();
        users.forEach(user -> {
            if (!ConfigUiAccess.visible(user.getPlatform(), user.getUid()) || Boolean.FALSE.equals(user.getEnabled())) {
                return;
            }
            if (!liveDataService.getLiveStatus(user.getPlatform(), user.getUid()).orElse(false)) {
                return;
            }

            JSONObject item = new JSONObject();
            item.put("uid", user.getUid());
            item.put("uname", streamerNames.uname(user));
            item.put("roomId", user.getRoomId());
            item.put("platform", user.getPlatform());
            // 开播时刻可能没记上（例如程序在别人已经开播之后才起来），此时给 null，
            // 界面那一侧就不写「已播 N 小时」——编一个开始时刻出来，那个时长会一直是错的
            item.put("since", liveDataService.getLiveStartTime(user.getPlatform(), user.getUid()).orElse(null));
            items.add(item);
        });

        return items;
    }

    /**
     * 今天推成功与推失败各几条
     * <p>
     * 按日历上的今天数，取自时间线而不是进程内那份累计计数器：后者从进程启动起算，
     * 重启一次「今天」就归零，而使用者问的今天不会因为谁重启过而变短。
     * @return 今日推送条数
     */
    private JSONObject todayPushCounts() {
        Map<TimelineEventType, Integer> counts = ConfigUiAccess.memberAccount() == null
                ? timeline.countsOn(LocalDate.now()) : timeline.countsOn(LocalDate.now(), ConfigUiAccess::visible);
        JSONObject json = new JSONObject();
        json.put("sent", counts.getOrDefault(TimelineEventType.PUSH_SENT, 0));
        json.put("failed", counts.getOrDefault(TimelineEventType.PUSH_FAILED, 0));
        return json;
    }

    /**
     * 汇总各模块注册的健康探针
     * <p>
     * 单个探针实现出错不应影响整份状态，因此逐个捕获异常并降级为不可用，而非让整个接口失败。
     * @return 健康状况列表
     */
    private JSONArray health() {
        JSONArray items = new JSONArray();
        record ProbeActivation(HealthProbe probe, Exception failure) {}

        healthProbes.orderedStream()
                .<ProbeActivation>mapMulti((probe, remaining) -> {
                    Exception failure = null;
                    try {
                        if (!probe.active()) return;
                    } catch (Exception e) {
                        failure = e;
                    }
                    remaining.accept(new ProbeActivation(probe, failure));
                })
                .sorted(Comparator.comparingInt(activation -> activation.probe().order()))
                .forEach(activation -> {
                    HealthProbe probe = activation.probe();
                    JSONObject item = new JSONObject();
                    item.put("name", probe.name());
                    // 界面据此把探针分派到「机器人」「哔哩哔哩」页签，由探针自己声明，界面不做名称匹配
                    item.put("scope", probe.scope().name());
                    item.put("card", probe.card());
                    // 量的是不是登录态。首页要把「登录掉了」与「连不上」分开说：前者非得有人去扫码不可，
                    // 后者多半会自己恢复。同样由探针自己声明——按名字认的判据在探针改个显示名的那天
                    // 静默失效，失效方向还是「从此再也认不出登录失效」
                    item.put("loginState", probe.loginState());

                    try {
                        if (activation.failure() != null) throw activation.failure();
                        HealthStatus status = probe.checkForConsole();
                        item.put("level", status.level().name());
                        item.put("summary", status.summary());
                        item.put("advice", status.advice());
                        // 首页待办标题按原因码分，不按中文文案匹配
                        item.put("reason", status.reason());
                    } catch (Exception e) {
                        log.warn("健康探针 {} 执行异常", probe.name(), e);
                        item.put("level", HealthStatus.Level.DOWN.name());
                        item.put("summary", "探针执行异常: " + e.getMessage());
                        item.put("advice", "请查看日志确认原因");
                        item.put("reason", "");
                    }

                    items.add(item);
                });

        return items;
    }
}
