package org.frostnova.nova.bilibili.service;

import org.frostnova.nova.bilibili.model.BilibiliLiveMetric;
import org.frostnova.nova.bilibili.health.BilibiliRiskMetrics;
import org.frostnova.nova.bilibili.model.Room;
import org.frostnova.nova.bilibili.util.BilibiliApiUtil;
import org.frostnova.nova.bilibili.util.BilibiliApiUtil.CountResult;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.event.live.common.LiveOnEvent;
import org.frostnova.nova.core.model.LiveStreamerInfo;
import org.frostnova.nova.core.model.RoomInfoSnapshot;
import org.frostnova.nova.core.service.live.DefaultLiveDataService;
import org.frostnova.nova.core.service.live.LiveRoomInfoHistory;
import org.frostnova.nova.core.service.state.NovaStateStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 开播数据快照测试
 * <p>
 * 快照是「本场涨了多少」的基准，错一次整场的涨幅都是错的，
 * 因此重点覆盖断线重连与接口失败这两种会污染基准的情形。
 */
@DisplayName("开播数据快照")
class BilibiliRoomStatsSnapshotterTest {
    private static final String PLATFORM = "bilibili";

    private static final Long UID = 19142561034510L;

    private static final Long ROOM = 47121903112096L;

    private BilibiliApiUtil api;

    private DefaultLiveDataService liveDataService;

    private LiveRoomInfoHistory roomInfoHistory;

    private BilibiliRoomStatsSnapshotter snapshotter;


    private BilibiliRiskMetrics riskMetrics;

    @BeforeEach
    void setUp() {
        api = mock(BilibiliApiUtil.class);
        when(api.readFansCount(anyLong())).thenReturn(new CountResult<>(243L, false));
        when(api.readFansMedalCount(anyLong())).thenReturn(new CountResult<>(36, false));
        when(api.readGuardCount(anyLong(), anyLong())).thenReturn(new CountResult<>(3, false));

        when(api.getLiveInfoByRoomId(anyLong())).thenReturn(new Room(1, null, "早八人的自习室", null));

        liveDataService = new DefaultLiveDataService(new NovaCoreProperties());
        roomInfoHistory = new LiveRoomInfoHistory(new NovaStateStore(new NovaCoreProperties()));
        riskMetrics = new BilibiliRiskMetrics();
        snapshotter = new BilibiliRoomStatsSnapshotter(liveDataService, api, roomInfoHistory, riskMetrics);
    }

    @Test
    @DisplayName("有快照项取不到时应记入风控指标，而不是悄悄少一项")
    void recordsSnapshotMissing() {
        // 大航海端点若被平台下线，取数结果为空，调用方直接跳过，
        // 报告里那张卡整个消失、数值不会变成 0 —— 这种静默降级必须能被自动发现
        when(api.readGuardCount(anyLong(), anyLong())).thenReturn(new CountResult<>(null, false));

        snapshotter.onLiveOn(event(false));

        assertEquals(1, riskMetrics.count(BilibiliRiskMetrics.Kind.SNAPSHOT_MISSING, Duration.ofMinutes(1)));
        assertTrue(riskMetrics.lastDetail(BilibiliRiskMetrics.Kind.SNAPSHOT_MISSING)
                .orElse("").contains("大航海"), "要记下缺的是哪一项");
    }

    @Test
    @DisplayName("三项都取到时不应记入风控指标")
    void noRecordWhenSnapshotComplete() {
        snapshotter.onLiveOn(event(false));

        assertEquals(0, riskMetrics.count(BilibiliRiskMetrics.Kind.SNAPSHOT_MISSING, Duration.ofMinutes(1)));
    }

    @Test
    @DisplayName("开播时应记下初始标题，作为标题变更记录的起点")
    void recordsInitialTitle() {
        snapshotter.onLiveOn(event(false));

        assertEquals(List.of(new RoomInfoSnapshot(0, "早八人的自习室", "")),
                roomInfoHistory.history(PLATFORM, UID).stream()
                        .map(snapshot -> new RoomInfoSnapshot(0, snapshot.title(), snapshot.area()))
                        .toList());
    }

    @Test
    @DisplayName("取不到直播间信息时不应影响其余快照")
    void titleFailureDoesNotBreakSnapshot() {
        when(api.getLiveInfoByRoomId(anyLong())).thenThrow(new IllegalStateException("接口失败"));

        snapshotter.onLiveOn(event(false));

        assertEquals(243.0, liveDataService.getLiveMetric(PLATFORM, UID, BilibiliLiveMetric.FANS_AT_START));
        assertEquals(List.of(), roomInfoHistory.history(PLATFORM, UID));
    }

    @Test
    @DisplayName("开播时应记下三项快照")
    void recordsSnapshot() {
        snapshotter.onLiveOn(event(false));

        assertEquals(243.0, liveDataService.getLiveMetric(PLATFORM, UID, BilibiliLiveMetric.FANS_AT_START));
        assertEquals(36.0, liveDataService.getLiveMetric(PLATFORM, UID, BilibiliLiveMetric.FANS_MEDAL_AT_START));
        assertEquals(3.0, liveDataService.getLiveMetric(PLATFORM, UID, BilibiliLiveMetric.GUARD_AT_START));
    }

    @Test
    @DisplayName("断线重连不应改写快照，否则涨幅基准会在直播中途挪位")
    void reconnectKeepsOriginalSnapshot() {
        snapshotter.onLiveOn(event(false));
        when(api.readFansCount(anyLong())).thenReturn(new CountResult<>(999L, false));

        snapshotter.onLiveOn(event(true));

        assertEquals(243.0, liveDataService.getLiveMetric(PLATFORM, UID, BilibiliLiveMetric.FANS_AT_START));
    }

    @Test
    @DisplayName("单个接口取不到时其余仍应记下")
    void partialFailureStillRecordsOthers() {
        when(api.readFansMedalCount(anyLong())).thenReturn(new CountResult<>(null, false));

        snapshotter.onLiveOn(event(false));

        assertEquals(243.0, liveDataService.getLiveMetric(PLATFORM, UID, BilibiliLiveMetric.FANS_AT_START));
        assertEquals(0.0, liveDataService.getLiveMetric(PLATFORM, UID, BilibiliLiveMetric.FANS_MEDAL_AT_START));
    }

    @Test
    @DisplayName("没有房间号时不应去问大航海接口")
    void skipsGuardWithoutRoomId() {
        snapshotter.onLiveOn(new LiveOnEvent(PLATFORM, new LiveStreamerInfo(UID, "测试主播", null)));

        verify(api, never()).readGuardCount(anyLong(), anyLong());
        assertEquals(243.0, liveDataService.getLiveMetric(PLATFORM, UID, BilibiliLiveMetric.FANS_AT_START));
    }

    @Test
    @DisplayName("其他平台的开播事件不应触发哔哩哔哩接口")
    void ignoresOtherPlatforms() {
        LiveOnEvent event = new LiveOnEvent("douyu", new LiveStreamerInfo(UID, "测试主播", ROOM));

        snapshotter.onLiveOn(event);

        verify(api, never()).readFansCount(anyLong());
    }

    private LiveOnEvent event(boolean reconnect) {
        LiveOnEvent event = new LiveOnEvent(PLATFORM, new LiveStreamerInfo(UID, "测试主播", ROOM));
        event.setReconnect(reconnect);
        return event;
    }
}
