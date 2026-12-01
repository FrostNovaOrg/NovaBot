package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.frostnova.nova.core.alert.AlertService;
import org.frostnova.nova.core.config.AlertProperties;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.PushProperties;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.datasource.MonitorLimit;
import org.frostnova.nova.core.lang.StringUtil;
import org.frostnova.nova.core.plugin.account.BotConnectionTester;
import org.frostnova.nova.core.plugin.console.ConsolePaths;
import org.frostnova.nova.core.plugin.data.LiveDataService;
import org.frostnova.nova.core.plugin.data.TimelineEventType;
import org.frostnova.nova.core.plugin.health.AlertChannel;
import org.frostnova.nova.core.plugin.health.HealthProbe;
import org.frostnova.nova.core.plugin.health.HealthStatus;
import org.frostnova.nova.core.sender.NovaMessageSender;
import org.frostnova.nova.core.sender.PushGate;
import org.frostnova.nova.core.service.push.NovaSenderService;
import org.frostnova.nova.core.service.streamer.StreamerNames;
import org.frostnova.nova.core.timeline.TimelineStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.info.BuildProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 控制台首页与侧栏的运行状态，以及「这个版本先不提醒」。 */
@Slf4j
@RestController
@RequestMapping(ConsolePaths.BASE_PATH)
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiStatusController {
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

    private final NovaSenderService senderService;

    private final NovaMessageSender messageSender;

    /**
     * 保存之后把能即时生效的那几项落到运行中的程序上，并记着还欠一次重启的是哪些
     */
    private final RuntimeConfigurationApplier runtimeApplier;

    private final ObjectProvider<BotConnectionTester> connectionTesters;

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
     * 首页与状态接口上的主播名。补全没查到昵称时退回最近一场的，与主播页一致
     */
    private final StreamerNames streamerNames;

    public ConfigUiStatusController(NovaCoreProperties properties,
                                    AbstractDataSource dataSource,
                                    ObjectProvider<HealthProbe> healthProbes,
                                    NovaSenderService senderService,
                                    NovaMessageSender messageSender,
                                    ConfigurationFileService fileService,
                                    RuntimeConfigurationApplier runtimeApplier,
                                    ObjectProvider<BotConnectionTester> connectionTesters,
                                    ObjectProvider<BuildProperties> buildProperties,
                                    PushGate pushGate,
                                    LiveDataService liveDataService,
                                    TimelineStore timeline,
                                    ConfigUiAuthService authService,
                                    UpdateCheckService updateCheck,
                                    AlertService alertService,
                                    StreamerNames streamerNames) {
        this.properties = properties;
        this.dataSource = dataSource;
        this.healthProbes = healthProbes;
        this.senderService = senderService;
        this.messageSender = messageSender;
        this.fileService = fileService;
        this.runtimeApplier = runtimeApplier;
        this.connectionTesters = connectionTesters;
        this.buildProperties = buildProperties;
        this.pushGate = pushGate;
        this.liveDataService = liveDataService;
        this.timeline = timeline;
        this.authService = authService;
        this.updateCheck = updateCheck;
        this.alertService = alertService;
        this.streamerNames = streamerNames;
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

    private Optional<BotConnectionTester.ChannelSwitch> botChannel() {
        return connectionTesters.orderedStream().findFirst().flatMap(BotConnectionTester::channelSwitch);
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
        AlertProperties alert = properties.getAlert();
        json.put("webhook", StringUtil.isNotBlank(alert.getWebhookUrl()));
        return json;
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
        PushProperties push = properties.getPush();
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
