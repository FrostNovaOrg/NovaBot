package org.frostnova.nova.bilibili.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.bilibili.BilibiliPlatform;
import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.bilibili.enums.ConnectStatus;
import org.frostnova.nova.bilibili.enums.DataHeaderType;
import org.frostnova.nova.bilibili.enums.DataPackType;
import org.frostnova.nova.bilibili.event.live.BilibiliConnectedEvent;
import org.frostnova.nova.bilibili.health.BilibiliDisconnectCause;
import org.frostnova.nova.bilibili.health.BilibiliDisconnectDigest;
import org.frostnova.nova.bilibili.health.BilibiliRiskMetrics;
import org.frostnova.nova.bilibili.event.live.BilibiliDisconnectedEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliLiveOffEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliLiveOnEvent;
import org.frostnova.nova.bilibili.model.ConnectAddress;
import org.frostnova.nova.bilibili.model.ConnectInfo;
import org.frostnova.nova.bilibili.protocol.BilibiliPacket;
import org.frostnova.nova.bilibili.protocol.BilibiliPacketCodec;
import org.frostnova.nova.bilibili.util.BilibiliApiUtil;
import org.frostnova.nova.core.event.live.NovaBaseLiveEvent;
import org.frostnova.nova.core.model.LiveGap;
import org.frostnova.nova.core.model.LiveStreamerInfo;
import org.frostnova.nova.core.plugin.data.LiveDataService;
import org.frostnova.nova.core.plugin.health.HealthStatus;
import lombok.Getter;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.WebSocketClient;
import org.springframework.web.socket.handler.BinaryWebSocketHandler;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 直播间长连接连接器
 * <p>
 * 负责与单个直播间的弹幕服务器保持长连接：建立连接、发送认证与心跳、接收并分发消息、断线重连。
 * 数据包的编解码由 {@link BilibiliPacketCodec} 承担，本类只关注连接生命周期。
 */
@Slf4j
public class BilibiliLiveRoomConnector extends BinaryWebSocketHandler {
    /**
     * 等手头那条消息的上限。
     * 退出时全部直播间，加上备用直播推送里已经开始发布的那一趟，共用从关闭监听开头量起的这一段。
     */
    static final Duration INTAKE_DRAIN_BUDGET = Duration.ofSeconds(3);

    /**
     * 心跳发送间隔
     */
    private static final Duration HEARTBEAT_INTERVAL = Duration.ofSeconds(30);

    /**
     * 心跳响应超时时间，超过此时长未收到任何消息即判定连接已失效
     */
    private static final Duration HEARTBEAT_TIMEOUT = Duration.ofSeconds(90);

    /**
     * 重连退避的最大间隔
     */
    private static final Duration MAX_RECONNECT_INTERVAL = Duration.ofMinutes(5);

    /**
     * 观看心跳的上报间隔
     * <p>
     * 与心跳报文里声明的间隔保持一致——声明 60 就每 60 秒发一次。
     * 上游声明 60 却实发 30，我们按声明值发，更保守。
     */
    private static final Duration WATCH_HEARTBEAT_INTERVAL = Duration.ofSeconds(60);

    /**
     * WebSocket 关闭码 1006：连接异常中断且未收到关闭帧
     */
    private static final int ABNORMAL_CLOSURE = 1006;

    /**
     * 业务消息的 cmd 集合
     * <p>
     * 「业务消息」指主播真正关心、也是我们真正要采的那些：弹幕、礼物、上舰、醒目留言。
     * 进房、排行、点赞、看过人数这些属于环境消息，被限制下发时它们照样会来。
     * 只收分派表里会解析成事件的 cmd；与已计事件重复的汇总类消息不收。
     */
    static final Set<String> BUSINESS_COMMANDS = Set.of(
            "DANMU_MSG", "SEND_GIFT", "SEND_GIFT_V2", "GUARD_BUY",
            "USER_TOAST_MSG", "USER_TOAST_MSG_V2", "SUPER_CHAT_MESSAGE");

    private final LiveStreamerInfo source;

    private final BilibiliApiUtil api;

    private final BilibiliEventParser parser;

    private final NovaBilibiliProperties properties;

    private final ApplicationEventPublisher publisher;

    private final TaskScheduler scheduler;

    /**
     * 长连接客户端
     * <p>
     * 由外部传入并在所有直播间之间共享：每次 new 一个客户端都会创建独立的 WebSocket 容器与线程池，
     * 监听 N 个直播间就会产生 N 套线程池，在小内存机器上开销相当可观。
     */
    private final WebSocketClient client;

    @Getter
    private volatile HealthStatus proxyProblem;

    private final BilibiliLiveStateGate stateGate;

    /**
     * 全局连接放行闸门。首连与重连都要经过它，否则多房间同时断线会叠成请求洪峰
     */
    private final BilibiliConnectGate connectGate;

    private final BilibiliRiskMetrics riskMetrics;

    private final BilibiliDisconnectDigest disconnectDigest;

    /**
     * 记录单房断线缺口，并在启动那一波首次认证成功时读本次停机段。
     */
    private final LiveDataService liveDataService;

    private BilibiliGapRecovery gapRecovery;

    void setGapRecovery(BilibiliGapRecovery gapRecovery) {
        this.gapRecovery = gapRecovery;
    }

    /**
     * 停机开始后置为 false。建连回来时看见它，就关掉新建的会话，不再往下收。
     */
    private final AtomicBoolean acceptingConnectors;

    /**
     * 本进程第一次同步直播间时排进闸门的那一批。
     * 热重载之后新加的房间为 false，首次认证成功时不补停机尾巴。
     */
    private final boolean startupWave;

    /**
     * 建连与关掉套接字共用这把锁。停机只在截止时刻之内等它让出，等不到就先去存盘。
     */
    private final ReentrantLock connectLock = new ReentrantLock();

    /**
     * 本条连接认证成功的时刻，未认证时为 null
     * <p>
     * 断线归因要用它算「这条连接活了多久」：认证都没过就断，与活了两小时才断，
     * 是两件完全不同的事，而关闭码把它们说成同一个 1006
     */
    private volatile Instant authenticatedAt;

    /**
     * 本段断线的起点。非空表示「正在断」，认证成功时清空并记一段采集缺口
     */
    private volatile Instant disconnectedAt;

    /**
     * 下一次关闭若是本端为核实弹幕礼物是否还会下来而主动重连，缺口用这个成因。
     * 对端关闭、心跳超时不设它，仍记断流。
     */
    private volatile LiveGap.Reason pendingGapReason;

    /**
     * 当前这段缺口的成因，在关闭回调里从 {@link #pendingGapReason} 抄下来
     */
    private volatile LiveGap.Reason gapReason;

    /**
     * 这条连接器是否认证成功过。断线之后 {@link #authenticatedAt} 会清空，
     * 不能靠它分辨「是不是头一次」。
     */
    private boolean authenticatedOnce;

    /**
     * 当前连接状态
     */
    @Getter
    private volatile ConnectStatus status = ConnectStatus.INIT;

    private volatile WebSocketSession session;

    /**
     * 最近一次建立的会话
     * <p>
     * 与 {@link #session} 不同，关会话时不清空。重连后旧会话的关闭回调可能晚于新会话建立才到，
     * 靠它认出那是旧会话，不让它停掉新会话的心跳、改状态或再排一次重连。
     */
    private volatile WebSocketSession latestSession;

    private volatile ScheduledFuture<?> heartbeatTask;

    /**
     * 观看心跳任务，与长连接心跳分开：一个走 WebSocket 每 30 秒，一个走 HTTP 每 60 秒
     */
    private volatile ScheduledFuture<?> watchHeartbeatTask;

    /**
     * 最近一次收到消息的时间，用于判定连接是否已静默失效
     */
    private volatile Instant lastMessageTime = Instant.now();

    /**
     * 连续重连失败次数，用于计算退避间隔
     */
    private final AtomicInteger reconnectAttempts = new AtomicInteger();

    /**
     * 是否已被主动关闭，关闭后不再触发重连
     */
    private final AtomicBoolean closed = new AtomicBoolean();

    /**
     * 停收与「这条消息算不算已经在处理」共用这一把锁。
     * <p>
     * 两步若不在同一把锁里，会出现这样的空窗：消息看过「还没收」，
     * 断开已经把在途条数看成 0 并返回，下播就落在存盘之后。
     */
    private final Object intake = new Object();

    /**
     * 已经进入消息处理、尚未离开的条数
     */
    private int inFlight;

    /**
     * 当前线程正处理着的条数。
     * <p>
     * 断开若由这条消息自己触发，不能等自己，否则永远等不到。
     */
    private final ThreadLocal<Integer> intakeDepth = ThreadLocal.withInitial(() -> 0);

    /**
     * 是否已有一次重连排在闸门里等着执行
     * <p>
     * 同一次断开会从两条路径各排一次队（详见 {@link #scheduleReconnect()}），
     * 这个标记把它们合成一次。执行那次重连时放开（{@link #runScheduledConnect()}）。
     */
    private final AtomicBoolean reconnectScheduled = new AtomicBoolean();

    /**
     * 被本端关掉的那条会话，用于断线归因
     * <p>
     * 本端主动关闭时容器回调给的关闭码是 1000，与服务端正常关闭无法区分，
     * 所以「是谁关的」只能由这里记着。建立新连接时清空：一条新会话上不该背着旧账。
     */
    private volatile WebSocketSession closedByUsSession;

    /**
     * 风控检测窗口内收到的消息总数
     */
    private final AtomicInteger totalMessages = new AtomicInteger();

    /**
     * 风控检测窗口内收到的进房类消息数，与业务消息一起构成样本量下限的分子
     */
    private final AtomicInteger interactMessages = new AtomicInteger();

    /**
     * 风控检测窗口内收到的业务消息数，这才是判据
     */
    private final AtomicInteger businessMessages = new AtomicInteger();

    /**
     * 风控检测窗口内收到但解析失败的条数（未知 cmd 与解析异常）
     * <p>
     * 与业务、进房分开记：解析失败的条目算进哪一类，哪一类就会被污染——
     * 算进业务会把「弹幕还在到达只是解析不出」伪装成业务恢复，断流判定从此永远不触发。
     * 它也<b>不参与</b>样本量下限，见 {@link BilibiliLiveRoomRiskDetector.Window}。
     */
    private final AtomicInteger parseFailedMessages = new AtomicInteger();

    /**
     * 跨窗口的判定器
     */
    private final BilibiliLiveRoomRiskDetector riskDetector;

    /**
     * 判定所需的连续窗口数
     * <p>
     * 判定成立时解析降级缺口要按「窗口数 × 窗口时长」回溯区间，因此留存一份。
     * 窗口时长与 {@link BilibiliLiveRoomService} 里调度 detectRisk 的间隔同一取法。
     */
    private final int riskWindows;

    /**
     * 本段断流是否已经用掉那一次「先重连再判」的机会
     * <p>
     * 一段断流只重连一次。业务消息恢复后清零，下一段断流可以再用——
     * 不清零会让长时间运行的实例失去这道防线，一直清零则会变成断流期间反复重连。
     * <p>
     * 只在 {@code detectRisk} 里读写，而它由单线程的调度器串行调用，因此不用加锁。
     */
    private boolean reconnectedForStall;

    /**
     * 未知操作码计数。逐次写入指标，按码去重的只是文本样本，1/10/100… 量级各换一次。
     */
    private final ConcurrentHashMap<Integer, AtomicLong> unknownOps = new ConcurrentHashMap<>();

    /**
     * 未知协议版本计数。逐次写入指标，按版本去重的只是文本样本，1/10/100… 量级各换一次。
     */
    private final ConcurrentHashMap<Integer, AtomicLong> unknownVers = new ConcurrentHashMap<>();

    /**
     * 数据包异常计数。逐次写入指标，按异常类型去重的只是文本样本，1/10/100… 量级各换一次。
     */
    private final ConcurrentHashMap<String, AtomicLong> packetAnomalies = new ConcurrentHashMap<>();

    /**
     * 1、10、100、1000… 这样的量级
     * <p>
     * 它决定的是<b>换不换一份文本样本、打不打一条日志</b>，不决定计不计数：
     * 计数漏一条就等于让那一条静默消失，而健康页的阈值全都建在计数上。
     */
    private static boolean isMagnitude(long count) {
        return Long.toString(count).matches("10*");
    }

    /**
     * 是否为 {@link DataPackType} 枚举未收录的操作码。
     * 已知但非 NOTICE 的码（心跳、认证等）不算未知。
     */
    static boolean isUnknownOperation(int operation) {
        for (DataPackType type : DataPackType.values()) {
            if (type.getCode() == operation) {
                return false;
            }
        }
        return true;
    }

    /**
     * 未知操作码记账：每条都计数，已知码直接忽略。
     * @return 这一次是否落在量级上（值得换文本样本、打一条日志）
     */
    static boolean noteUnknownOperation(int operation, ConcurrentHashMap<Integer, AtomicLong> ledger,
                                        BilibiliRiskMetrics metrics) {
        if (!isUnknownOperation(operation) || ledger == null || metrics == null) {
            return false;
        }
        long count = ledger.computeIfAbsent(operation, key -> new AtomicLong()).incrementAndGet();
        boolean sample = isMagnitude(count);
        metrics.record(BilibiliRiskMetrics.Kind.UNKNOWN_OP, sample ? "op=" + operation : null);
        return sample;
    }

    /**
     * 未知协议版本记账：每条都计数。
     * <p>
     * 判定不在这里：是不是未知版本由 {@link org.frostnova.nova.bilibili.protocol.BilibiliPacketCodec}
     * 的解码入口说了算（它才有完整的已知版本表），这里只对 sink 转来的版本记账。
     * @return 这一次是否落在量级上（值得换文本样本、打一条日志）
     */
    static boolean noteUnknownVersion(int version, ConcurrentHashMap<Integer, AtomicLong> ledger,
                                      BilibiliRiskMetrics metrics) {
        if (ledger == null || metrics == null) {
            return false;
        }
        long count = ledger.computeIfAbsent(version, key -> new AtomicLong()).incrementAndGet();
        boolean sample = isMagnitude(count);
        metrics.record(BilibiliRiskMetrics.Kind.UNKNOWN_VER, sample ? "ver=" + version : null);
        return sample;
    }

    /**
     * 数据包异常记账：每条都计数。
     * <p>
     * 判定同样不在这里——解压失败、预算爆掉、长度字段异常、嵌套超深都由解码器认定，
     * 这里只对 sink 转来的类型记账。detail 的第一段是异常类型的 ASCII token，
     * 健康页取它当「最近一次是什么」。
     * @return 这一次是否落在量级上（值得换文本样本、打一条日志）
     */
    static boolean notePacketAnomaly(BilibiliPacketCodec.PacketAnomaly anomaly,
                                     ConcurrentHashMap<String, AtomicLong> ledger,
                                     BilibiliRiskMetrics metrics) {
        if (anomaly == null || ledger == null || metrics == null) {
            return false;
        }
        long count = ledger.computeIfAbsent(anomaly.getToken(), key -> new AtomicLong()).incrementAndGet();
        boolean sample = isMagnitude(count);
        metrics.record(BilibiliRiskMetrics.Kind.PACKET_CORRUPT, sample
                ? anomaly.getToken() + " count=" + count + " unique=" + ledger.size()
                : null);
        return sample;
    }

    public BilibiliLiveRoomConnector(@NonNull LiveStreamerInfo source,
                                     @NonNull BilibiliApiUtil api,
                                     @NonNull BilibiliEventParser parser,
                                     @NonNull NovaBilibiliProperties properties,
                                     @NonNull ApplicationEventPublisher publisher,
                                     @NonNull TaskScheduler scheduler,
                                     @NonNull WebSocketClient client,
                                     @NonNull BilibiliLiveStateGate stateGate,
                                     @NonNull BilibiliConnectGate connectGate,
                                     @NonNull BilibiliRiskMetrics riskMetrics,
                                     @NonNull BilibiliDisconnectDigest disconnectDigest,
                                     @NonNull LiveDataService liveDataService,
                                     @NonNull AtomicBoolean acceptingConnectors) {
        this(source, api, parser, properties, publisher, scheduler, client, stateGate, connectGate,
                riskMetrics, disconnectDigest, liveDataService, acceptingConnectors, false);
    }

    /**
     * @param startupWave 首次同步排进闸门，或首次同步起一直启用且待补房间号、补全当次即排进闸门的为 true；其余为 false
     */
    public BilibiliLiveRoomConnector(@NonNull LiveStreamerInfo source,
                                     @NonNull BilibiliApiUtil api,
                                     @NonNull BilibiliEventParser parser,
                                     @NonNull NovaBilibiliProperties properties,
                                     @NonNull ApplicationEventPublisher publisher,
                                     @NonNull TaskScheduler scheduler,
                                     @NonNull WebSocketClient client,
                                     @NonNull BilibiliLiveStateGate stateGate,
                                     @NonNull BilibiliConnectGate connectGate,
                                     @NonNull BilibiliRiskMetrics riskMetrics,
                                     @NonNull BilibiliDisconnectDigest disconnectDigest,
                                     @NonNull LiveDataService liveDataService,
                                     @NonNull AtomicBoolean acceptingConnectors,
                                     boolean startupWave) {
        this.source = source;
        this.api = api;
        this.parser = parser;
        this.properties = properties;
        this.publisher = publisher;
        this.scheduler = scheduler;
        this.client = client;
        this.stateGate = stateGate;
        this.connectGate = connectGate;
        this.riskMetrics = riskMetrics;
        this.disconnectDigest = disconnectDigest;
        this.liveDataService = liveDataService;
        this.acceptingConnectors = acceptingConnectors;
        this.startupWave = startupWave;
        this.riskWindows = properties.getLive().getAutoDetectLiveRoomRiskWindows();
        this.riskDetector = new BilibiliLiveRoomRiskDetector(riskWindows);
    }

    /**
     * 建立连接
     * <p>
     * 取连接信息与握手都在这把锁里。直连按容器的单步 IO 限时，SOCKS5 握手使用全局连接限时。
     * 停机若已经开始，或这一间已经标记关闭，回来后立刻关掉新建的会话，不再收消息，也不再重连。
     */
    public void connect() {
        connectLock.lock();
        try {
            if (closed.get() || !acceptingConnectors.get()
                    || status == ConnectStatus.CONNECTING || status == ConnectStatus.CONNECTED) {
                return;
            }

            status = ConnectStatus.CONNECTING;

            try {
                ConnectInfo info = api.getLiveRoomConnectInfo(source.getRoomId());
                if (stopIfClosing()) {
                    return;
                }
                if (!info.isAvailable()) {
                    throw new IllegalStateException("未取得可用的弹幕服务器地址");
                }

                // 服务器地址列表按优先级排列，重连时轮换以避开单点故障
                List<ConnectAddress> addresses = info.getAddresses();
                ConnectAddress address = addresses.get(reconnectAttempts.get() % addresses.size());

                WebSocketHttpHeaders headers = new WebSocketHttpHeaders();
                headers.add("User-Agent", properties.getNetwork().getUserAgent());
                headers.add("Origin", "https://live.bilibili.com");

                // 正常情况下 afterConnectionEstablished 已经把它赋好了，这里是兜底：
                // 万一某个客户端实现不在握手期回调，也不能让 session 空着。
                // 两次赋的是同一个对象，重复赋值无害。
                // 直连沿用容器的 IO 限时，代理客户端对整个握手计时。
                this.session = client.execute(this, headers, URI.create(address.toWebSocketUrl())).get();
                this.latestSession = this.session;
                if (stopIfClosing()) {
                    return;
                }
                sendVerify(info);
                if (stopIfClosing()) {
                    return;
                }

                // 认证包发出之后才开始心跳，保证它一定是这条连接上的第一个包
                startHeartbeat();
            } catch (Exception e) {
                if (stopIfClosing()) {
                    return;
                }
                proxyProblem = api.proxyFailure(e);
                log.error("连接直播间 {} 失败: {}", source.getRoomId(), e.getMessage());
                status = ConnectStatus.ERROR;
                scheduleReconnect();
            }
        } finally {
            connectLock.unlock();
        }
    }

    /**
     * 已经停收，或停机后不再接受新连接。有会话就关掉。
     * @return 这次建连是否应当就此停下
     */
    private boolean stopIfClosing() {
        if (!closed.get() && acceptingConnectors.get()) {
            return false;
        }
        if (!closed.get()) {
            sealIntake();
        }
        cancelHeartbeat();
        closeSession();
        status = ConnectStatus.CLOSED;
        return true;
    }

    /**
     * 关闭连接，关闭后不再自动重连
     * <p>
     * 先停收新消息，再等已经在处理的那一条走完，最后才关套接字。
     * 这一等有上限，到点就继续关，不一直占着退出。
     * 停机时这一步必须在存盘之前返回：手头那条若是下播，归档和累计要赶在写盘前落定；
     * 停收之后才到的消息不再处理。重连、退避与放行闸门不在这里改。
     */
    public void close() {
        long deadlineNanos = System.nanoTime() + INTAKE_DRAIN_BUDGET.toNanos();
        if (!closeUntil(deadlineNanos)) {
            log.warn("直播间 {} 手头的消息没能在时限内办完", source.getRoomId());
        }
    }

    /**
     * 先停收（不必拿建连锁），再等到截止时刻。
     * 建连若还占着锁，只在剩余时间里等它让出；等不到就返回，调用方照常往下存盘。
     * 那次建连回来时会看见已经停收，自己关掉新建的会话。
     * @param deadlineNanos 截止时刻，按 {@link System#nanoTime()} 计。退出时各间共用同一个截止时刻
     * @return 手头那条是否在截止前办完，且建连已经让出。已经关过的连接算办完
     */
    boolean closeUntil(long deadlineNanos) {
        if (!sealIntake()) {
            return true;
        }
        boolean drained = awaitIntakeDrained(deadlineNanos);
        if (!awaitConnectYield(deadlineNanos)) {
            return false;
        }
        try {
            status = ConnectStatus.CLOSING;
            cancelHeartbeat();
            closeSession();
            status = ConnectStatus.CLOSED;
        } finally {
            connectLock.unlock();
        }
        return drained;
    }

    /**
     * 在截止时刻之前等建连放下锁。到点还没放下就返回，不再干等。
     * @param deadlineNanos 截止时刻，按 {@link System#nanoTime()} 计
     * @return 是否已经拿到锁。拿到时由调用方负责放开
     */
    private boolean awaitConnectYield(long deadlineNanos) {
        long waitMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
        try {
            if (waitMs <= 0) {
                return connectLock.tryLock();
            }
            return connectLock.tryLock(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("等待直播间 {} 建连让出时被打断", source.getRoomId());
            return false;
        }
    }

    /** 监看证据写入失败不能打断连接的恢复与关闭。 */
    private void recordMonitoring(long at, boolean watching) {
        try {
            liveDataService.recordMonitoring(BilibiliPlatform.BILIBILI.id(), source.getUid(),
                    source.getRoomId(), at, watching);
        } catch (Exception e) {
            log.warn("直播间 {} 记录监看状态失败: {}", source.getRoomId(), e.toString());
        }
    }

    /**
     * 停收新消息
     * @return 这一次是不是由本调用停的收。已经停过则返回 false
     */
    private boolean sealIntake() {
        synchronized (intake) {
            boolean sealed = closed.compareAndSet(false, true);
            if (sealed) recordMonitoring(System.currentTimeMillis(), false);
            return sealed;
        }
    }

    /**
     * 等已经在处理的消息离开。当前线程自己正在处理的那几条不算，避免自己等自己。
     * 到了截止时刻还没离开就返回，调用方照常往下关连接。
     * @param deadlineNanos 截止时刻，按 {@link System#nanoTime()} 计
     * @return 截止前是否已经没有别人的消息在处理
     */
    private boolean awaitIntakeDrained(long deadlineNanos) {
        int mine = intakeDepth.get();
        synchronized (intake) {
            while (inFlight > mine) {
                long waitMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
                if (waitMs <= 0) {
                    return false;
                }
                try {
                    intake.wait(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.warn("等待直播间 {} 手头的消息处理完时被打断", source.getRoomId());
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * 收下一条消息。已经停收时返回 false，调用方不得再处理这条。
     */
    private boolean beginIntake() {
        synchronized (intake) {
            if (closed.get() || !acceptingConnectors.get()) {
                return false;
            }
            inFlight++;
        }
        intakeDepth.set(intakeDepth.get() + 1);
        return true;
    }

    /**
     * 一条消息处理完，在途条数归零时叫醒正在等的断开
     */
    private void endIntake() {
        int depth = intakeDepth.get() - 1;
        intakeDepth.set(Math.max(depth, 0));
        synchronized (intake) {
            inFlight--;
            if (inFlight <= 0) {
                inFlight = 0;
                intake.notifyAll();
            }
        }
    }

    /**
     * 发送认证包
     * @param info 长连接信息，其中的 uid 与 token 取自同一瞬间
     * @throws IOException 发送失败时抛出
     */
    private void sendVerify(ConnectInfo info) throws IOException {
        JSONObject verify = new JSONObject();
        // uid 必须与取 token 时的身份一致，所以直接用 ConnectInfo 里那份快照，
        // 不要在这里重新读一次 api.getLoginUid()：本方法在 WebSocket 握手完成之后才执行，
        // 距离取 token 已经隔了一次网络往返，登录若恰好在这个窗口内完成就会两边对不上。
        // 服务端遇到不一致会握手后立刻切断且不发关闭帧——表现为 1006，
        // 重连再拿到新的绑定 token 又被拒，形成死循环（2026-08-04 实际发生过 96 次）
        Long identity = info.getUid();
        verify.put("uid", identity == null ? 0L : identity);
        verify.put("roomid", source.getRoomId());
        verify.put("protover", DataHeaderType.BROTLI_JSON.getCode());
        verify.put("platform", "web");
        verify.put("type", 2);
        verify.put("key", info.getToken());

        send(BilibiliPacketCodec.encode(DataPackType.VERIFY, verify.toJSONString()));
    }

    /**
     * 发送心跳包
     */
    private void sendHeartbeat() {
        if (closed.get()) {
            return;
        }

        // 超过超时时间未收到任何消息，说明连接已静默失效，主动重连
        if (Duration.between(lastMessageTime, Instant.now()).compareTo(HEARTBEAT_TIMEOUT) > 0) {
            log.warn("直播间 {} 超过 {} 秒未收到消息, 判定连接已失效", source.getRoomId(), HEARTBEAT_TIMEOUT.toSeconds());
            status = ConnectStatus.TIMEOUT;
            reconnect();
            return;
        }

        try {
            send(BilibiliPacketCodec.encode(DataPackType.HEARTBEAT, "[object Object]"));
        } catch (IOException e) {
            log.debug("直播间 {} 发送心跳失败: {}", source.getRoomId(), e.getMessage());
            reconnect();
        }
    }

    /**
     * 发送数据包
     * @param data 数据包
     * @throws IOException 发送失败时抛出
     */
    private void send(byte[] data) throws IOException {
        WebSocketSession current = session;
        if (current == null || !current.isOpen()) {
            throw new IOException("连接尚未建立或已断开");
        }

        synchronized (current) {
            current.sendMessage(new BinaryMessage(ByteBuffer.wrap(data)));
        }
    }

    @Override
    public void afterConnectionEstablished(@NonNull WebSocketSession session) {
        // 必须在这里就把会话记下来，不能等 connect() 里 client.execute().get() 返回。
        // 停机已经开始时，记下来是为了马上关掉，不能让这条新会话继续收消息。
        // 本回调发生在那个 future 完成之前，而它下面就要启动心跳，
        // 而 scheduleAtFixedRate 是「尽快开始」——第一次心跳完全可能跑在赋值之前。
        // 那时 send() 看到 null 会抛 IOException，被当成发送失败走进 reconnect()：
        // 轻则给一条刚建好的连接白排一次重连，重则 closeSession() 正好赶上赋值完成，
        // 把这条好连接直接掐掉。回调参数里的 session 就是权威的那一个，用它没有窗口。
        this.session = session;
        this.latestSession = session;
        if (closed.get() || !acceptingConnectors.get()) {
            if (!closed.get()) {
                sealIntake();
            }
            closeSession();
            this.status = ConnectStatus.CLOSED;
            return;
        }

        log.info("已连接到直播间 {}", source.getRoomId());

        this.proxyProblem = null;
        this.status = ConnectStatus.CONNECTED;
        this.lastMessageTime = Instant.now();
        // 新会话不背旧账：上一条会话若关了却没等到回调，那笔记录到此作废
        this.closedByUsSession = null;

        // 心跳<b>不在这里</b>启动，改由 connect() 在认证包发出之后启动。
        // 原因是把 session 提前赋值之后，这里启动的心跳就真的发得出去了——
        // 而 sendVerify 排在本回调之后，于是心跳会抢在认证包前面发出去。
        // 服务端要求认证包打头，未认证就发包同样会被切断，等于把一个竞态换成另一个。
        // 这一条是脚手架建成后第一次审启动时序就抓到的，测试 verifyMustBeTheFirstPacket 钉住了它。
        publisher.publishEvent(new BilibiliConnectedEvent(source));
    }

    @Override
    protected void handleBinaryMessage(@NonNull WebSocketSession session, BinaryMessage message) {
        // 断开之后到达的一律不再处理。已经在处理的那一条由 close() 等它走完再返回
        if (!beginIntake()) {
            return;
        }
        try {
            acceptBinaryMessage(session, message);
        } finally {
            endIntake();
        }
    }

    /**
     * 这个数据包照用的两项解压上限，一次取一组
     * <p>
     * 设置页保存时这两项在配置对象那把锁下一起写回（{@code BilibiliRuntimeAppliers#apply}），
     * 这里在同一把锁下一起读：分两次读的话，保存那一刻的包可能拿到新的字节上限配旧的层数。
     * @return 解压上限
     */
    BilibiliPacketCodec.Limits decodeLimits() {
        synchronized (properties) {
            return new BilibiliPacketCodec.Limits(
                    properties.getLive().getMaxDecompressedBytes(),
                    properties.getLive().getMaxDecodeNestingDepth());
        }
    }

    /**
     * 处理一条已经收下的二进制消息
     */
    private void acceptBinaryMessage(@NonNull WebSocketSession session, BinaryMessage message) {
        lastMessageTime = Instant.now();
        // 退避计数在此清零而非握手完成时。握手成功不代表连接可用：认证被拒时服务端会
        // 握手后立刻切断，若在握手处清零，每次重连都从最短间隔重来，指数退避形同虚设——
        // 实测曾因此每秒重连约 10 次，最终把 getDanmuInfo 打成 -352 限流。
        // 服务端只在认证通过后才会下发数据包，故「收到消息」才是连接确实可用的证据
        reconnectAttempts.set(0);

        byte[] data = new byte[message.getPayload().remaining()];
        message.getPayload().get(data);

        BilibiliPacketCodec.Limits limits = decodeLimits();

        for (BilibiliPacket packet : BilibiliPacketCodec.decode(data, limits, version -> {
            // 是不是未知版本由解码器判定，这里只管记账与留一条人能看见的日志
            if (noteUnknownVersion(version, unknownVers, riskMetrics)) {
                log.warn("直播间 {} 收到未知协议版本 {}", source.getRoomId(), version);
            }
        }, anomaly -> {
            if (notePacketAnomaly(anomaly, packetAnomalies, riskMetrics)) {
                log.warn("直播间 {} 的数据包在协议层没读下来 ({}), 这一批消息整批丢失",
                        source.getRoomId(), anomaly.getToken());
            }
        })) {
            handlePacket(packet);
        }
    }

    /**
     * 重连认证成功，把这一段断线记成采集缺口
     * <p>
     * <b>缺口的终点是「认证成功」而不是「TCP 连上」</b>：认证完成之前服务端不发业务消息，
     * 那段时间同样什么都没收到。
     * <p>
     * 记的是<b>绝对区间</b>而不是时长，因为归档时要按场次窗口裁剪——
     * 主播没在播的时候断线不算任何一场的缺口，
     * 而跨越开播时刻的那一段只有开播之后那一截才算。
     * <p>
     * ⚠️ 这一段与「程序停机」是两个口径，存在两个字段里，<b>不相加</b>。
     */
    private void closeOutageGap(boolean recover) {
        Instant from = disconnectedAt;
        if (from == null) {
            return;
        }
        disconnectedAt = null;

        Instant now = Instant.now();
        if (!now.isAfter(from)) {
            gapReason = null;
            return;
        }

        LiveGap.Reason reason = gapReason == null ? LiveGap.Reason.STREAM_LOSS : gapReason;
        gapReason = null;
        if (reason == LiveGap.Reason.STREAM_LOSS) {
            liveDataService.recordRoomOutage(BilibiliPlatform.BILIBILI.id(), source.getUid(),
                    from.toEpochMilli(), now.toEpochMilli());
        } else {
            liveDataService.recordRoomOutage(BilibiliPlatform.BILIBILI.id(), source.getUid(),
                    from.toEpochMilli(), now.toEpochMilli(), reason);
        }
        if (recover && gapRecovery != null) {
            gapRecovery.recover(source, from, now);
        }
        log.debug("直播间 {} 空了 {} 秒后恢复, 已记入采集缺口（{}）",
                source.getRoomId(), Duration.between(from, now).toSeconds(), reason.getDescription());
    }

    /**
     * 启动那一波的房间，头一次认证成功时，把「进程就绪到真开始收数据」补成一段按房缺口。
     * <p>
     * 区间是 {@code [停机段终点, 认证成功)}，成因跟这次停机走（维护、重启或原因未定），
     * 不落成断流。运行中新加的房间、这次启动没记过停机的，都不补。
     * 首连重试很久才认证成功的，仍按停机成因整段记，不再拆开。
     */
    private void recordStartupTail(Instant authenticatedAt) {
        if (!startupWave) {
            return;
        }
        Optional<LiveGap> downtime = liveDataService.startupDowntime();
        if (downtime.isEmpty()) {
            return;
        }
        long from = downtime.get().to();
        long to = authenticatedAt.toEpochMilli();
        if (to <= from) {
            return;
        }
        liveDataService.recordRoomOutage(BilibiliPlatform.BILIBILI.id(), source.getUid(),
                from, to, downtime.get().reason());
    }

    /**
     * 处理单个数据包
     * @param packet 数据包
     */
    private void handlePacket(BilibiliPacket packet) {
        if (packet.getOperation() == DataPackType.VERIFY_SUCCESS_RESPONSE.getCode()) {
            log.debug("直播间 {} 认证成功", source.getRoomId());
            Instant now = Instant.now();
            boolean firstSuccess = !authenticatedOnce;
            authenticatedOnce = true;
            authenticatedAt = now;
            if (firstSuccess) {
                recordStartupTail(now);
            }
            closeOutageGap(!firstSuccess);
            synchronized (intake) {
                if (!closed.get() && acceptingConnectors.get()) {
                    recordMonitoring(now.toEpochMilli(), true);
                }
            }
            return;
        }

        if (packet.getOperation() == DataPackType.HEARTBEAT_RESPONSE.getCode()) {
            log.trace("直播间 {} 当前人气值 {}", source.getRoomId(), packet.getBodyAsInt());
            return;
        }

        if (packet.getOperation() != DataPackType.NOTICE.getCode()) {
            if (noteUnknownOperation(packet.getOperation(), unknownOps, riskMetrics)) {
                log.warn("直播间 {} 收到未知操作码 {}", source.getRoomId(), packet.getOperation());
            }
            return;
        }

        JSONObject data;
        try {
            data = JSON.parseObject(packet.getBodyAsText());
        } catch (Exception e) {
            // 这条消息就此消失，而它此前只有一条 debug 日志：负载编码若真变了，
            // 整个直播间的弹幕与礼物会一起静默归零，计数上完全说得通。
            // cmd 在负载里，负载解不开就读不出来，只能记作未知
            log.debug("直播间 {} 的消息不是合法 JSON, 已忽略", source.getRoomId());
            parser.noteParseFailure(null);
            return;
        }

        // 单条消息的处理失败不应影响同批次的其他消息
        BilibiliEventParser.ParsedMessage parsed;
        try {
            parsed = parser.parseMessage(data, source);
        } catch (Exception e) {
            log.error("处理直播间 {} 的消息异常", source.getRoomId(), e);
            return;
        }

        // 计数在解析之后：解析失败的条目按降级类目记账，不再混进业务或进房
        countForRiskDetection(data, parsed.degraded());
        // 一条礼物消息可以带几个礼物块，每块一个事件、各是一笔账，都要发出去
        parsed.events().forEach(this::publish);
    }

    /**
     * 发布事件
     * @param event 事件
     */
    private void publish(NovaBaseLiveEvent event) {
        // 开播与下播另有备用轮询这条发现路径，同一次状态变化只应推送一次，
        // 因此两条路径都要先过共享闸门。弹幕、礼物等事件只有长连接一条来源，不需要
        if (event instanceof BilibiliLiveOnEvent && !stateGate.admit(source.getUid(), true)) {
            log.debug("直播间 {} 的开播事件已由备用轮询推送, 跳过", source.getRoomId());
            return;
        }
        if (event instanceof BilibiliLiveOffEvent && !stateGate.admit(source.getUid(), false)) {
            log.debug("直播间 {} 的下播事件已由备用轮询推送, 跳过", source.getRoomId());
            return;
        }

        try {
            publisher.publishEvent(event);
        } catch (Exception e) {
            log.error("发布直播间 {} 的 {} 事件异常", source.getRoomId(), event.getClass().getSimpleName(), e);
        }
    }

    /**
     * 累计风控检测所需的计数
     * <p>
     * 判据是业务消息是否断流；进房类与业务一起构成样本量下限的分子，理由见
     * {@link BilibiliLiveRoomRiskDetector}。解析失败单列一类，不与它们相混。
     * @param data 消息内容
     * @param degraded 这条消息是否解析降级（未知 cmd 或解析异常）
     */
    private void countForRiskDetection(JSONObject data, boolean degraded) {
        if (!properties.getLive().isAutoDetectLiveRoomRisk()) {
            return;
        }

        totalMessages.incrementAndGet();
        String cmd = data.getString("cmd");
        if (cmd == null) {
            return;
        }
        if (degraded) {
            parseFailedMessages.incrementAndGet();
        } else if (cmd.startsWith("INTERACT_WORD")) {
            interactMessages.incrementAndGet();
        } else if (BUSINESS_COMMANDS.contains(cmd)) {
            businessMessages.incrementAndGet();
        }
    }

    /** 网页确认安静后的冷却截止时间，只在单线程调度的 detectRisk 中读写。 */
    private long quietUntil;

    /**
     * 执行一次风控检测，并重置计数窗口
     * @return 是否判定为风控
     */
    public boolean detectRisk() {
        if (!properties.getLive().isAutoDetectLiveRoomRisk()
                || (status != ConnectStatus.CONNECTED && status != ConnectStatus.RISK)) {
            return false;
        }

        // 是否在播必须一起交给判据：未开播的直播间没人发弹幕、业务消息必然为零，
        // 而排行、观看人数这些环境消息照旧在来，样本量下限挡不住，判据会稳定误报
        BilibiliLiveRoomRiskDetector.Window window = new BilibiliLiveRoomRiskDetector.Window(
                totalMessages.getAndSet(0), businessMessages.getAndSet(0), interactMessages.getAndSet(0),
                parseFailedMessages.getAndSet(0), stateGate.isLiving(source.getUid()));

        if (window.business() > 0) {
            quietUntil = 0;
        }

        if (status == ConnectStatus.RISK) {
            if (window.business() > 0) {
                reconnectedForStall = false;
                riskDetector.reset();
                status = ConnectStatus.CONNECTED;
            } else {
                riskDetector.accept(window);
            }
            return false;
        }

        if (window.business() > 0) {
            // 业务消息回来了，这一段结束，下一段可以重新用掉那次重连机会
            reconnectedForStall = false;
        }

        return riskDetector.accept(window).map(judgment -> {
            // 先重连一次再判：重连是我们手上最便宜的动作（退避与闸门都现成），
            // 而它恰好就是区分「连接半死」与「平台真限制」的那个实验——
            // 半死的连接重连即恢复，真被限制时换一条连接照样收不到。
            // 少了这一步，一个重连就能自愈的故障会被报成平台问题，人也就白查一趟
            if (!reconnectedForStall) {
                reconnectedForStall = true;
                log.warn("{}（{}）连续多个窗口没收到弹幕礼物, 先重连一次看看还会不会下来: {}",
                        sourceLabel(), source.getRoomId(), judgment.observation());
                // 判定历史由 afterConnectionClosed 清空，重连后从零重新攒窗口
                pendingGapReason = LiveGap.Reason.VERIFY_RECONNECT;
                reconnect();
                return false;
            }

            long recentDanmus = -1;
            // 解析降级已有收到消息的证据；普通断流再看网页，分清房间安静与未下发。
            if (!judgment.parseDegraded()) {
                long now = System.currentTimeMillis();
                if (now < quietUntil) {
                    log.debug("{}（{}）网页确认安静后的十分钟内，按房间安静处理: {}",
                            sourceLabel(), source.getRoomId(), judgment.observation());
                    riskDetector.reset();
                    return false;
                }
                Long roomId = source.getRoomId();
                if (roomId == null) {
                    log.debug("{} 网页弹幕查询失败: 缺少房间号", sourceLabel());
                } else {
                    try {
                        long windowMillis = Duration.ofSeconds(
                                Math.max(10, properties.getLive().getAutoDetectLiveRoomRiskInterval())).toMillis();
                        Instant since = Instant.ofEpochMilli(now - (long) riskWindows * windowMillis);
                        recentDanmus = api.getLiveRoomLatestDanmus(roomId).stream()
                                .filter(danmu -> danmu.getTimestamp().isAfter(since)).count();
                    } catch (Exception e) {
                        log.debug("{}（{}）网页弹幕查询失败: {}",
                                sourceLabel(), roomId, e.getClass().getSimpleName());
                    }
                }
                if (recentDanmus == 0) {
                    quietUntil = System.currentTimeMillis() + Duration.ofMinutes(10).toMillis();
                    log.info("{}（{}）连续多个窗口没收到弹幕礼物，网页上这段时间也没有新弹幕，按房间安静处理: {}",
                            sourceLabel(), source.getRoomId(), judgment.observation());
                    riskDetector.reset();
                    return false;
                }
            }
            if (recentDanmus > 0) {
                log.warn("{}（{}）重连后仍然没收到弹幕礼物，网页上这段时间有 {} 条新弹幕，像是平台没把弹幕下发到这条连接: {}",
                        sourceLabel(), source.getRoomId(), recentDanmus, judgment.observation());
            } else {
                log.warn("{}（{}）重连后仍然没收到弹幕礼物: {}",
                        sourceLabel(), source.getRoomId(), judgment.observation());
            }
            status = ConnectStatus.RISK;

            // 业务为零且确有解析失败：这一段采集缺口的成因是解析降级，与断流分开记。
            // 连接一直在、消息照收，缺口长度按判定窗口回溯——窗口时长与
            // BilibiliLiveRoomService 调度 detectRisk 的间隔同一取法。
            // 只有判据报了降级才允许写这个成因，普通断流绝不许落（报告两栏靠它分开）
            if (judgment.parseDegraded()) {
                long windowMillis = Duration.ofSeconds(
                        Math.max(10, properties.getLive().getAutoDetectLiveRoomRiskInterval())).toMillis();
                long now = System.currentTimeMillis();
                liveDataService.recordRoomOutage(BilibiliPlatform.BILIBILI.id(), source.getUid(),
                        now - (long) riskWindows * windowMillis, now, LiveGap.Reason.PARSE_DEGRADED);
            }
            return true;
        }).orElse(false);
    }

    @Override
    public void handleTransportError(@NonNull WebSocketSession session, @NonNull Throwable exception) {
        log.debug("直播间 {} 连接异常: {}", source.getRoomId(), exception.getMessage());
        if (isSuperseded(session)) {
            return;
        }
        status = ConnectStatus.ERROR;
        recordMonitoring(System.currentTimeMillis(), false);
    }

    @Override
    public void afterConnectionClosed(@NonNull WebSocketSession session, @NonNull CloseStatus closeStatus) {
        // 新会话已经建立后才到的旧会话回调：只收它自己的那笔「本端关的」记录。
        // 心跳、计数、状态、断线事件与重连都属于新会话，不动
        if (isSuperseded(session)) {
            if (session.equals(closedByUsSession)) {
                closedByUsSession = null;
            }
            log.debug("直播间 {} 的旧连接已关闭 ({}), 当前连接不受影响",
                    source.getRoomId(), closeStatus.getCode());
            return;
        }

        cancelHeartbeat();

        // 断线后清空判定历史：跨连接累计会把重连前后的窗口混在一起
        riskDetector.reset();
        totalMessages.set(0);
        businessMessages.set(0);
        interactMessages.set(0);
        parseFailedMessages.set(0);

        // 1006 是「连接被切断且没有关闭帧」。单次属正常抖动，成串出现才是风暴，
        // 计数交给健康探针按窗口判定，这里只如实记一笔
        if (closeStatus.getCode() == ABNORMAL_CLOSURE) {
            riskMetrics.record(BilibiliRiskMetrics.Kind.DISCONNECT_1006,
                    "直播间 " + source.getRoomId());
        }

        Instant authAt = authenticatedAt;
        Duration lived = authAt == null ? null : Duration.between(authAt, Instant.now());
        authenticatedAt = null;
        recordMonitoring(System.currentTimeMillis(), false);

        BilibiliDisconnectCause cause = BilibiliDisconnectCause.classify(
                closerOf(session), closeStatus.getCode(), authAt != null, lived);
        disconnectDigest.record(source.getRoomId(), cause, lived);

        // 从这一刻起就收不到这个房间的任何消息，直到重连认证成功——那才是缺口的终点，
        // 所以起点记在这里、终点在 handlePacket 的认证成功那一支补上。
        // ⚠️ 只对**认证过**的连接记：从没认证成功的那次本来就没在采，
        // 把首连失败也算成「采集中断」会让缺口凭空变大。
        // ⚠️ 已经在断的不覆盖起点：一段断线里可能反复触发关闭回调，
        // 覆盖会把缺口越记越短
        if (authAt != null && disconnectedAt == null) {
            disconnectedAt = Instant.now();
            gapReason = pendingGapReason != null ? pendingGapReason : LiveGap.Reason.STREAM_LOSS;
        }
        pendingGapReason = null;

        if (closed.get()) {
            return;
        }

        // 逐次一行在断线风暴里数不清也看不出集中在哪，走 DEBUG；
        // 按窗口汇总的那条带归因的摘要由 BilibiliDisconnectDigest 打 WARN
        log.debug("与直播间 {} 的连接已断开 ({}, {}), 将尝试重连",
                source.getRoomId(), closeStatus.getCode(), cause.getLabel());
        status = ConnectStatus.CLOSED;

        publisher.publishEvent(new BilibiliDisconnectedEvent(source));
        scheduleReconnect();
    }

    /**
     * 回调来自的会话是否已被后来建立的会话顶替
     * <p>
     * 一条会话都还没建立过时不算顶替。
     */
    private boolean isSuperseded(WebSocketSession callbackSession) {
        WebSocketSession latest = latestSession;
        return latest != null && latest != callbackSession;
    }

    /**
     * 立即重连
     * <p>
     * 关会话与排队两步都要做：会话已经不在（或从未建立）时容器不会回调
     * {@code afterConnectionClosed}，只关不排就再也不会重连了。
     * 重复排队由 {@link #scheduleReconnect()} 里的闸门挡住。
     */
    private void reconnect() {
        recordMonitoring(System.currentTimeMillis(), false);
        closeSession();
        scheduleReconnect();
    }

    /**
     * 按退避间隔安排一次重连
     * <p>
     * 连续失败时逐步拉长间隔，避免在服务端故障或本机断网时高频重试加重风控。
     * <p>
     * <b>一次断开只排一次。</b>{@code reconnect()} 先关会话再排队，而 {@code closeSession()}
     * 触发的容器回调 {@code afterConnectionClosed} 也会排一次，两条路径叠加让
     * {@code reconnectAttempts} <b>每断一次加 2</b>。2026-08-11 08:46:12 的日志里
     * 两条相隔 5 毫秒，是同一次断开：
     * <pre>
     * 08:46:12.865 直播间 500001 第 1 次重连，退避 1000 毫秒   ← 关闭回调排的
     * 08:46:12.870 直播间 500001 第 2 次重连，退避 2000 毫秒   ← reconnect() 自己排的
     * </pre>
     * 多排的那次本身是空转（第二个 {@code connect()} 看到状态已是 CONNECTING/CONNECTED
     * 就直接返回），真实代价在<b>后续</b>的重试上：计数虚高一级，于是从第二次真实重试起
     * 每次退避都是设计值的两倍，退避阶梯爬到上限所需的真实重试次数减半。
     * 同一段日志里下一次连接失败排的是「第 3 次、退避 4000 毫秒」，
     * 按设计本该是「第 2 次、退避 2000 毫秒」。
     */
    private void scheduleReconnect() {
        if (closed.get()) {
            return;
        }

        // 闸门在排出去的那次重连真的开始执行时打开（见 runScheduledConnect），
        // 而不是在握手成功时——握手前的这段时间里再来几次断开回调都只是同一次断开
        if (!reconnectScheduled.compareAndSet(false, true)) {
            log.debug("直播间 {} 已有待执行的重连, 不再重复排队", source.getRoomId());
            return;
        }

        int attempts = reconnectAttempts.incrementAndGet();
        long base = Math.max(1000, properties.getLive().getLiveRoomReconnectInterval());
        long delay = Math.min(base * (1L << Math.min(attempts - 1, 8)), MAX_RECONNECT_INTERVAL.toMillis());

        try {
            // 退避是本房间自己的节奏，闸门再把它和别的房间排到同一条时间轴上，
            // 两者叠加：既不会比退避更早重连，也不会和其它房间挤在同一瞬间
            Instant at = connectGate.submit(this::runScheduledConnect, Instant.now().plusMillis(delay));
            log.debug("直播间 {} 第 {} 次重连，退避 {} 毫秒，闸门放行于 {}",
                    source.getRoomId(), attempts, delay, at);
        } catch (RuntimeException e) {
            // 排不进去（如停机时调度器已拒收）就得把闸门放回去：
            // 留在「已排队」状态而实际没有任务，等于这个房间从此不再重连
            reconnectScheduled.set(false);
            throw e;
        }
    }

    /**
     * 执行一次排队中的重连
     * <p>
     * 先放开「已排队」的闸门再连：{@code connect()} 失败时会同步调
     * {@code scheduleReconnect()} 排下一次，闸门必须在那之前就已经开着，
     * 否则一次失败之后这个房间就永远不再重连了。
     */
    private void runScheduledConnect() {
        reconnectScheduled.set(false);
        connect();
    }

    /**
     * 启动心跳任务
     */
    private void startHeartbeat() {
        cancelHeartbeat();
        heartbeatTask = scheduler.scheduleAtFixedRate(this::sendHeartbeat, HEARTBEAT_INTERVAL);
        // 观看心跳只在连接存活期间上报：连接断了就不再声称自己在看
        watchHeartbeatTask = scheduler.scheduleAtFixedRate(
                () -> api.liveRoomHeartbeat(source.getRoomId(),
                        (int) WATCH_HEARTBEAT_INTERVAL.toSeconds()),
                WATCH_HEARTBEAT_INTERVAL);
    }

    /**
     * 取消心跳任务
     */
    private void cancelHeartbeat() {
        ScheduledFuture<?> task = heartbeatTask;
        if (task != null) {
            task.cancel(false);
            heartbeatTask = null;
        }

        ScheduledFuture<?> watch = watchHeartbeatTask;
        if (watch != null) {
            watch.cancel(false);
            watchHeartbeatTask = null;
        }
    }

    /**
     * 关闭当前会话
     * <p>
     * 关掉之前先记下「这一条是本端关的」。容器随后回调 {@code afterConnectionClosed}
     * 时给的关闭码是 <b>1000</b>，与服务端正常关闭一模一样——
     * 「是谁关的」这个信息不在关闭码里，只有这里知道。
     */
    private void closeSession() {
        WebSocketSession current = session;
        session = null;

        if (current != null && current.isOpen()) {
            // 记的是会话对象本身而不是一个布尔：布尔会在「关闭回调迟迟不来」时留给
            // 下一次断开，把平台关的说成我们关的。按对象比对就没有这个窗口
            closedByUsSession = current;
            try {
                current.close();
            } catch (IOException e) {
                log.debug("关闭直播间 {} 的连接时发生异常: {}", source.getRoomId(), e.getMessage());
            }
        }
    }

    /**
     * 判断这次关闭是谁发起的
     * <p>
     * 顺序有讲究：已被永久关闭时一律算停止监听，哪怕它同时也是本端关的会话——
     * 停止监听不是故障，不该进断线摘要。
     */
    private BilibiliDisconnectCause.Closer closerOf(WebSocketSession closedSession) {
        boolean byUs = closedSession.equals(closedByUsSession);
        if (byUs) {
            closedByUsSession = null;
        }

        if (closed.get()) {
            return BilibiliDisconnectCause.Closer.US_STOPPING;
        }
        return byUs
                ? BilibiliDisconnectCause.Closer.US_RECONNECTING
                : BilibiliDisconnectCause.Closer.PLATFORM;
    }

    /**
     * 获取所连接的直播间信息
     * @return 直播间信息
     */
    public LiveStreamerInfo getSource() {
        return source;
    }

    /**
     * 日志里用的主播名。房间号由调用处另写。
     */
    private String sourceLabel() {
        String name = source.getUname();
        if (name == null || name.isBlank()) {
            name = "未命名";
        }
        return name;
    }
}
