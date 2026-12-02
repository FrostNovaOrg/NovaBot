package org.frostnova.nova.bilibili.listener;

import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.bilibili.service.BilibiliAccountService;
import org.frostnova.nova.bilibili.service.BilibiliBackupLivePushService;
import org.frostnova.nova.bilibili.service.BilibiliDynamicService;
import org.frostnova.nova.bilibili.service.BilibiliLiveRoomService;
import org.frostnova.nova.bilibili.service.BilibiliStreamerSnapshotService;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.event.datasource.base.NovaDataSourceChangeEvent;
import org.frostnova.nova.core.plugin.NovaComponent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.TaskScheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * NovaBilibili 启动监听器
 * <p>
 * 在主程序启动完毕后依次完成登录与各项服务的启动。登录可能需要等待用户扫码，
 * 因此整个流程放在调度线程上执行，不阻塞主程序启动。
 */
@Slf4j
@NovaComponent
public class BilibiliStartupListener {
    private final BilibiliAccountService accountService;

    private final BilibiliLiveRoomService liveRoomService;

    private final BilibiliBackupLivePushService backupLivePushService;

    private final BilibiliDynamicService dynamicService;

    private final BilibiliStreamerSnapshotService snapshotService;

    private final AbstractDataSource dataSource;

    private final TaskScheduler scheduler;

    private final NovaBilibiliProperties properties;

    /**
     * 各项服务是否已完成启动。启动完成前收到的数据源变更先记下「有过」，置真后补一次同步
     */
    private final AtomicBoolean servicesStarted = new AtomicBoolean(false);

    /**
     * 首次同步已开始。只有这之后到的变更才记下「有过变更」——启动载入时每位主播各一个的
     * 新增事件在首次同步之前到，同步本来看得到，不记；记了就每次启动多补一轮
     */
    private final AtomicBoolean firstSyncStarted = new AtomicBoolean(false);

    /**
     * 首次同步之后、启动完成之前是否收到过数据源变更。有的话置真之后补一次同步，不然那次变更就丢了
     */
    private final AtomicBoolean changeSeenBeforeStartup = new AtomicBoolean(false);

    /**
     * 是否已有待执行的重新同步任务。一次热重载会对每个用户各发一个变更事件，
     * 以此把短时间内的连发事件合并为一次同步
     */
    private final AtomicBoolean resyncPending = new AtomicBoolean(false);

    /**
     * 重新同步的合并窗口
     */
    private static final Duration RESYNC_DEBOUNCE = Duration.ofSeconds(2);

    /**
     * 凭据暂未确认时第一次补问的等待
     */
    private static final Duration UNVERIFIED_LOGIN_REASK_FIRST_DELAY = Duration.ofSeconds(60);

    /**
     * 复检关闭时补问等待的封顶值，取复检间隔的默认值（见 NovaBilibiliProperties.Account 的 verifyInterval）
     */
    private static final int DEFAULT_VERIFY_INTERVAL_SECONDS = 600;

    @Autowired
    public BilibiliStartupListener(BilibiliAccountService accountService,
                                   BilibiliLiveRoomService liveRoomService,
                                   BilibiliBackupLivePushService backupLivePushService,
                                   BilibiliDynamicService dynamicService,
                                   BilibiliStreamerSnapshotService snapshotService,
                                   AbstractDataSource dataSource,
                                   @Qualifier("bilibiliTaskScheduler") TaskScheduler scheduler,
                                   NovaBilibiliProperties properties) {
        this.accountService = accountService;
        this.liveRoomService = liveRoomService;
        this.backupLivePushService = backupLivePushService;
        this.dynamicService = dynamicService;
        this.snapshotService = snapshotService;
        this.dataSource = dataSource;
        this.scheduler = scheduler;
        this.properties = properties;
    }

    /**
     * 启动哔哩哔哩相关服务
     */
    @Order(1000)
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReadyEvent() {
        scheduler.schedule(this::start, Instant.now());
    }

    /**
     * 依次执行登录与服务启动
     * <p>
     * <b>两条通道是分开的。</b> 直播通道（长连接采集、备用直播推送、基础数据留档）不需要登录态，
     * 动态通道（动态推送、自动关注）才需要。此前登录一旦失败就整个 {@code return}，
     * 把不相干的直播采集也一并连坐了——而绝大多数使用者要的恰恰是直播那半边。
     */
    private void start() {
        if (accountService.proxyConfigurationProblem() != null) return;
        boolean loggedIn = tryLogin();

        // 登录可能等了很久，这期间可能已经开始停机
        if (accountService.isStopping()) {
            log.info("正在停机, 已跳过哔哩哔哩服务启动");
            return;
        }

        startLiveChannel();
        startDynamicChannel(loggedIn);
        startUnverifiedLoginReask(loggedIn);

        servicesStarted.set(true);
        if (changeSeenBeforeStartup.get()) {
            // 启动完成之前到过的变更（后台补全拿到的房间号）在置真后补一次同步，走防抖那条路
            scheduleResync();
        }
        log.info("NovaBilibili 已就绪{}", accountService.isAnonymous() ? "（匿名模式）" : "");
    }

    /**
     * 尝试登录
     * @return 是否已登录。匿名模式、登录失败、停机中止都返回 false
     */
    private boolean tryLogin() {
        try {
            if (accountService.login()) {
                return true;
            }

            if (accountService.isAnonymous()) {
                // 说明已由账号服务打过了，不重复刷屏
                return false;
            }

            // 登录流程被停机信号中止属于正常关闭，不是故障，不应以 ERROR 惊扰使用者
            if (accountService.isStopping()) {
                log.info("正在停机, 已中止哔哩哔哩登录流程");
            } else {
                log.warn("哔哩哔哩登录未完成, 动态推送与自动关注将不可用; 直播采集不受影响");
            }
        } catch (Exception e) {
            log.error("哔哩哔哩登录失败, 动态推送与自动关注将不可用; 直播采集不受影响", e);
        }
        return false;
    }

    /**
     * 启动直播通道
     * <p>
     * 这三项都不依赖登录态，登录成不成功都照常启动。
     */
    private void startLiveChannel() {
        firstSyncStarted.set(true);
        try {
            liveRoomService.sync(dataSource);
        } catch (Exception e) {
            log.error("同步直播间连接失败", e);
        }

        try {
            backupLivePushService.start(dataSource);
        } catch (Exception e) {
            log.error("启动备用直播推送失败", e);
        }

        try {
            snapshotService.start(dataSource);
        } catch (Exception e) {
            log.error("启动主播基础数据留档失败", e);
        }
    }

    /**
     * 启动动态通道
     * <p>
     * 没有登录态时不启动，并把「为什么没启动」说清楚：动态接口对未登录请求返回的是空列表
     * 而不是错误，启动了也只会安安静静地一条都不推，看着像功能坏了。
     * @param loggedIn 是否已登录
     */
    private void startDynamicChannel(boolean loggedIn) {
        if (!loggedIn) {
            log.warn("动态推送与自动关注已禁用: {}", accountService.isAnonymous()
                    ? "当前为匿名模式，它们必须有登录态"
                    : "尚未登录，扫码登录后重启程序即可启用");
            return;
        }

        try {
            dynamicService.start(dataSource);
        } catch (Exception e) {
            log.error("启动动态推送失败", e);
        }

        startLoginStateVerification();
    }

    /**
     * 数据源内容变更后重新同步直播间连接
     * <p>
     * 推送配置支持热重载，但直播间长连接不会自己跟着变：为既有用户补配直播事件后，
     * 新房间要到下次重启才会建立连接。此处监听数据源变更事件补上这一环。
     * 首次同步开始之后、启动完成之前到的变更先记下「有过」，置真之后补一次同步——
     * 不然后台补全拿到的房间号落在启动窗口里就丢了，那位主播一直连不上。
     * 首次同步之前的变更（含启动载入时每位主播各一个的新增事件）同步本来看得到，不记。
     */
    @EventListener(NovaDataSourceChangeEvent.class)
    public void onDataSourceChangeEvent() {
        if (accountService.isStopping()) {
            return;
        }

        if (!servicesStarted.get()) {
            if (firstSyncStarted.get()) {
                changeSeenBeforeStartup.set(true);
            }
            return;
        }

        scheduleResync();
    }

    /**
     * 挂一轮防抖后的重新同步。短时间内的连发事件合并为一次
     */
    private void scheduleResync() {
        if (!resyncPending.compareAndSet(false, true)) {
            return;
        }

        scheduler.schedule(() -> {
            // 先复位再同步：同步期间又有变更进来时，能再触发一轮而不是被吞掉
            resyncPending.set(false);
            log.info("推送配置已变更, 重新同步直播间连接");
            try {
                liveRoomService.sync(dataSource);
            } catch (Exception e) {
                log.error("重新同步直播间连接失败", e);
            }
        }, Instant.now().plus(RESYNC_DEBOUNCE));
    }

    /**
     * 启动登录态定期复检
     * <p>
     * 凭据失效后动态推送会静默停摆，定期复检的意义在于把这种静默失败转为显式告警，
     * 并在配置界面的运行状态中体现出来。同一周期内还会顺带按需续期凭据，
     * 从源头上减少「某天突然掉登录」的发生。
     */
    private void startLoginStateVerification() {
        int interval = properties.getAccount().getVerifyInterval();
        if (interval <= 0) {
            log.info("登录态复检已关闭, 凭据失效后将不会有任何提示, 凭据自动续期也不会执行");
            return;
        }

        Duration period = Duration.ofSeconds(interval);
        scheduler.scheduleAtFixedRate(accountService::maintain, Instant.now().plus(period), period);

        log.info("登录态复检已启动, 每 {} 秒检查一次; 凭据自动续期{}",
                interval, properties.getAccount().isAutoRefreshCookie() ? "已启用" : "已关闭");
    }

    /**
     * 凭据暂未确认时的补问
     * <p>
     * 保留凭据按已登录启动后，uid 要等第一次成功复检才补上，而首次复检在一个复检间隔之后
     * 才跑（默认十分钟）；复检间隔配成 0 时定期复检压根不登记，uid 永远补不上，自动关注
     * 也就一直停着。这里独立登记一串补问：一分钟后问第一次，没答复逐次加倍再等，封顶为
     * 复检间隔（复检关闭时按默认间隔封顶）。答复的处理与定期复检同一条路，拿到明确答复就停。
     */
    private void startUnverifiedLoginReask(boolean loggedIn) {
        if (!loggedIn || accountService.getLoginUid() != null || accountService.isStopping()) {
            return;
        }

        int configured = properties.getAccount().getVerifyInterval();
        Duration cap = Duration.ofSeconds(configured > 0 ? configured : DEFAULT_VERIFY_INTERVAL_SECONDS);
        log.info("登录凭据暂未确认, {} 秒后先试着确认一次", UNVERIFIED_LOGIN_REASK_FIRST_DELAY.toSeconds());
        scheduleReask(UNVERIFIED_LOGIN_REASK_FIRST_DELAY, cap);
    }

    /**
     * 排一次补问；到点仍没拿到答复时，按加倍的间隔（封顶为复检间隔）再排下一次
     * @param delay 距这次补问的等待
     * @param cap 等待的封顶
     */
    private void scheduleReask(Duration delay, Duration cap) {
        scheduler.schedule(() -> {
            // 定期复检可能已先给出答案；已掉登录或正在停机时也不用再问
            if (accountService.isStopping() || !accountService.isLoggedIn() || accountService.getLoginUid() != null) {
                return;
            }

            // 与定期复检同一条路：拿到 uid 补上，明确未登录走既有失效告警
            accountService.verify();

            if (accountService.isLoggedIn() && accountService.getLoginUid() == null) {
                Duration next = delay.multipliedBy(2);
                scheduleReask(next.compareTo(cap) > 0 ? cap : next, cap);
            }
        }, Instant.now().plus(delay));
    }
}
