package org.frostnova.nova.bilibili.service;

import org.frostnova.nova.bilibili.BilibiliPlatform;
import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.bilibili.model.BilibiliStreamerMetric;
import org.frostnova.nova.bilibili.model.Up;
import org.frostnova.nova.bilibili.util.BilibiliApiUtil;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.model.StreamerSnapshot;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.service.live.StreamerSnapshotArchive;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.TaskScheduler;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 主播基础数据定时采样
 * <p>
 * 粉丝数、粉丝团人数、大航海人数都不在弹幕流里，只能主动去问接口——于是此前它们只在
 * 开播那一刻被记过一次。<b>不播的日子里这些数字照样在动，而我们一无所知。</b>
 * 本服务按固定间隔采样，把这段空白补上。
 * <p>
 * <b>不播的时候也采。</b>这正是它存在的理由：直播期间的变化早已由开播快照与下播报告覆盖，
 * 真正缺的是两场之间。
 */
@Slf4j
@NovaComponent
public class BilibiliStreamerSnapshotService {
    /**
     * 每位主播之间的请求间隔
     * <p>
     * 一轮要给每位主播打三个接口。串成一串连发容易撞上风控，而这是个后台任务，
     * <b>慢一点毫无代价</b>，没有任何人在等这个结果。
     */
    private static final Duration REQUEST_GAP = Duration.ofSeconds(2);

    private final BilibiliApiUtil api;

    private final NovaBilibiliProperties properties;

    private final StreamerSnapshotArchive archive;

    private final TaskScheduler scheduler;

    private volatile AbstractDataSource dataSource;

    @Autowired
    public BilibiliStreamerSnapshotService(BilibiliApiUtil api, NovaBilibiliProperties properties,
                                           StreamerSnapshotArchive archive,
                                           @Qualifier("bilibiliTaskScheduler") TaskScheduler scheduler) {
        this.api = api;
        this.properties = properties;
        this.archive = archive;
        this.scheduler = scheduler;
    }

    /**
     * 启动定时采样
     * @param dataSource 数据源
     */
    public void start(AbstractDataSource dataSource) {
        int hours = properties.getLive().getSnapshotInterval();
        if (hours <= 0) {
            log.info("主播基础数据留档已关闭");
            return;
        }

        this.dataSource = dataSource;

        Duration interval = Duration.ofHours(hours);
        scheduler.scheduleAtFixedRate(this::sample, interval);

        log.info("主播基础数据留档已启动, 采样间隔 {} 小时", hours);
    }

    /**
     * 执行一轮采样
     */
    private void sample() {
        AbstractDataSource source = this.dataSource;
        if (source == null) {
            return;
        }

        List<Up> ups = source.getUsers(BilibiliPlatform.BILIBILI.id()).stream()
                .filter(user -> !Boolean.FALSE.equals(user.getEnabled()))
                .map(Up::new)
                .filter(up -> up.getUid() != null)
                .toList();

        long at = System.currentTimeMillis();
        for (int i = 0; i < ups.size(); i++) {
            if (i > 0) {
                sleep();
            }
            archive.append(snapshot(ups.get(i), at));
        }

        if (!ups.isEmpty()) {
            log.debug("已留档 {} 位主播的基础数据", ups.size());
        }
    }

    /**
     * 采一位主播的数据
     * <p>
     * 三个接口各自失败互不影响，<b>取不到的项不写进快照而不是写成 0</b>——
     * 后者会在趋势图上留下一个假的断崖。
     */
    private StreamerSnapshot snapshot(Up up, long at) {
        Map<String, Double> metrics = new HashMap<>();

        collect(metrics, BilibiliStreamerMetric.FANS,
                () -> api.getFansCount(up.getUid()), "粉丝数", up.getUid());
        collect(metrics, BilibiliStreamerMetric.FANS_MEDAL,
                () -> api.getFansMedalCount(up.getUid()), "粉丝团人数", up.getUid());
        if (up.getRoomId() != null) {
            collect(metrics, BilibiliStreamerMetric.GUARD,
                    () -> api.getGuardCount(up.getRoomId(), up.getUid()), "大航海人数", up.getUid());
        }

        return new StreamerSnapshot(BilibiliPlatform.BILIBILI.id(), up.getUid(), up.getUname(), at, metrics);
    }

    /**
     * 采一项：取得到就写入，取不到或抛了都不写——写成 0 会在趋势图上留下假断崖
     */
    private <T extends Number> void collect(Map<String, Double> metrics, String key,
                                            Supplier<Optional<T>> fetch, String what, Long uid) {
        try {
            fetch.get().ifPresent(value -> metrics.put(key, value.doubleValue()));
        } catch (Exception e) {
            log.debug("采样 {} 的{}失败: {}", uid, what, e.getMessage());
        }
    }

    private void sleep() {
        try {
            Thread.sleep(REQUEST_GAP.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
