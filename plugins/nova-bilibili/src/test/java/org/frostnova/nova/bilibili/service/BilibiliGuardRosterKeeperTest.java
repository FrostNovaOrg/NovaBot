package org.frostnova.nova.bilibili.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import org.frostnova.nova.bilibili.BilibiliPlatform;
import org.frostnova.nova.bilibili.event.live.BilibiliLiveOffEvent;
import org.frostnova.nova.bilibili.model.GuardListFetch;
import org.frostnova.nova.bilibili.model.GuardMedal;
import org.frostnova.nova.bilibili.model.GuardMember;
import org.frostnova.nova.bilibili.util.BilibiliApiUtil;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.model.LiveStreamerInfo;
import org.frostnova.nova.core.plugin.data.LiveDataService;
import org.frostnova.nova.core.service.live.LiveDetailArchive;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;

import java.awt.Color;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 没配下播报告的场次也要留下大航海名单；取失败不能留下空文件。
 */
@DisplayName("下播留下大航海名单")
class BilibiliGuardRosterKeeperTest {
    private static final String PLATFORM = BilibiliPlatform.BILIBILI.id();

    private static final long UID = 19_604_318_752_096L;

    private static final long ROOM = 47_615_208_934_771L;

    private static final long AUDIENCE = 19_000_000_000_011L;

    private static final long START = 1_700_000_222_000L;

    @TempDir
    Path temp;

    @Test
    @DisplayName("没配直播报告：这场的名单仍然留下，而且明细落盘之后还能写")
    void roomWithoutReportStillKeepsTheRoster() throws Exception {
        Order order = BilibiliGuardRosterKeeper.class
                .getMethod("onLiveOff", BilibiliLiveOffEvent.class)
                .getAnnotation(Order.class);
        EventListener listener = BilibiliGuardRosterKeeper.class
                .getMethod("onLiveOff", BilibiliLiveOffEvent.class)
                .getAnnotation(EventListener.class);

        BilibiliApiUtil api = mock(BilibiliApiUtil.class);
        GuardMedal medal = new GuardMedal("星云", 21, true,
                new Color(0x3F, 0xB4, 0xF6, 0x99),
                new Color(0x11, 0x22, 0x33, 0xFF),
                new Color(0x5F, 0xC7, 0xF4, 0xFF),
                new Color(0xFF, 0xFF, 0xFF, 0xFF),
                "https://pic.example.invalid/guard.png");
        List<GuardMember> members = List.of(
                new GuardMember(AUDIENCE, "星港", 3, 1280, medal, 365),
                new GuardMember(AUDIENCE + 1, "小舟", 3, 40));
        when(api.getGuardList(ROOM, UID)).thenReturn(Optional.of(members));

        LiveDataService data = mock(LiveDataService.class);
        when(data.getLiveStartTime(anyString(), eq(UID))).thenReturn(Optional.of(START));
        Path session = temp.resolve("details").resolve(PLATFORM + "-" + UID + "-" + START);
        Files.createDirectories(session);
        Files.writeString(session.resolve("detail.json"), "{}");

        BilibiliGuardRosterKeeper keeper = new BilibiliGuardRosterKeeper(api, archive(), data, Runnable::run);
        BilibiliLiveOffEvent event = new BilibiliLiveOffEvent(new LiveStreamerInfo(UID, "主播甲", ROOM));
        keeper.onLiveOff(event);
        keeper.onLiveOff(event);

        Path file = session.resolve("guards.json");
        assertTrue(Files.isRegularFile(file), "没配直播报告的这场，名单什么都没留下");
        String body = Files.readString(file);
        JSONArray rows = JSON.parseObject(body).getJSONArray("members");
        GuardRosterFile.Parsed parsed = GuardRosterFile.parse(body).orElseThrow();
        assertAll(
                () -> assertNotNull(listener, "下播时进不来，没配报告的场次不会留名单"),
                () -> assertNotNull(order, "取名单没有排到下播文字之后"),
                () -> assertTrue(order != null && order.value() > 0, "取名单排在下播文字之前，文字推送会被拖住"),
                () -> assertEquals(365, rows.getJSONObject(0).getInteger("days")),
                () -> assertFalse(rows.getJSONObject(1).containsKey("days")),
                () -> assertEquals(2, parsed.total(), "留下的人数不是这份名单的人数"),
                () -> assertEquals(members, parsed.members(), "读回的成员应保留粉丝牌和陪伴天数"),
                () -> verify(api, never()).getGuardCount(anyLong(), anyLong()),
                () -> verify(api, times(1)).getGuardList(ROOM, UID));
    }

    @Test
    @DisplayName("没有 days 键的旧名单仍能读取")
    void readsRosterFromBeforeAccompanyDays() throws Exception {
        Path file = temp.resolve("guards.json");
        Files.writeString(file, """
                {"at":1700000222000,"total":1,"members":[{"uid":10001,"name":"星港","level":3,"score":1280}]}
                """);

        GuardRosterFile.Parsed parsed = GuardRosterFile.parse(Files.readString(file)).orElseThrow();

        assertAll(
                () -> assertEquals(new GuardRosterFile.Parsed(START, 1,
                        List.of(new GuardMember(10001L, "星港", 3, 1280))), parsed),
                () -> assertNull(parsed.members().get(0).accompanyDays()));
    }

    @Test
    @DisplayName("取名单失败或拿到空表：不留空文件")
    void failedFetchDoesNotLeaveAnEmptyRoster() {
        long failed = UID + 1;
        long empty = UID + 2;
        long broken = UID + 3;
        BilibiliApiUtil api = mock(BilibiliApiUtil.class);
        when(api.getGuardList(ROOM, failed)).thenReturn(Optional.empty());
        when(api.getGuardList(ROOM, empty)).thenReturn(Optional.of(List.of()));
        when(api.getGuardList(ROOM, broken)).thenThrow(new IllegalStateException("接口坏了"));

        LiveDataService data = mock(LiveDataService.class);
        when(data.getLiveStartTime(anyString(), anyLong())).thenReturn(Optional.of(START));
        BilibiliGuardRosterKeeper keeper = new BilibiliGuardRosterKeeper(api, archive(), data, Runnable::run);

        keeper.onLiveOff(new BilibiliLiveOffEvent(new LiveStreamerInfo(failed, "主播甲", ROOM)));
        keeper.onLiveOff(new BilibiliLiveOffEvent(new LiveStreamerInfo(empty, "主播甲", ROOM)));
        keeper.onLiveOff(new BilibiliLiveOffEvent(new LiveStreamerInfo(broken, "主播甲", ROOM)));

        assertAll(
                () -> assertFetchLeftNothing(api, failed),
                () -> assertFetchLeftNothing(api, empty),
                () -> assertFetchLeftNothing(api, broken));
    }

    @Test
    @DisplayName("没配直播报告：别的下播监听不用等名单取完")
    void otherListenersDoNotWaitForRoster() throws Exception {
        CountDownLatch fetchEntered = new CountDownLatch(1);
        CountDownLatch releaseFetch = new CountDownLatch(1);
        AtomicLong otherAt = new AtomicLong();
        BilibiliApiUtil api = mock(BilibiliApiUtil.class);
        when(api.getGuardList(ROOM, UID)).thenAnswer(invocation -> {
            fetchEntered.countDown();
            releaseFetch.await(3, TimeUnit.SECONDS);
            return Optional.of(List.of(new GuardMember(AUDIENCE, "星港", 3, 1280)));
        });
        LiveDataService data = mock(LiveDataService.class);
        when(data.getLiveStartTime(anyString(), eq(UID))).thenReturn(Optional.of(START));
        BilibiliGuardRosterKeeper keeper = new BilibiliGuardRosterKeeper(api, archive(), data);
        BilibiliLiveOffEvent event = new BilibiliLiveOffEvent(new LiveStreamerInfo(UID, "主播甲", ROOM));

        Thread dispatcher = new Thread(() -> {
            keeper.onLiveOff(event);
            otherAt.set(System.nanoTime());
        });
        dispatcher.start();

        boolean entered = fetchEntered.await(2, TimeUnit.SECONDS);
        boolean otherBeforeRelease = false;
        if (entered) {
            long deadline = System.nanoTime() + 300_000_000L;
            while (System.nanoTime() < deadline && otherAt.get() == 0L) {
                Thread.sleep(10);
            }
            otherBeforeRelease = otherAt.get() != 0L;
        }
        releaseFetch.countDown();
        dispatcher.join(5_000);
        Path file = temp.resolve("details").resolve(PLATFORM + "-" + UID + "-" + START).resolve("guards.json");
        long fileDeadline = System.nanoTime() + 2_000_000_000L;
        while (!Files.isRegularFile(file) && System.nanoTime() < fileDeadline) {
            Thread.sleep(10);
        }
        boolean finishedWhileFetchHeld = otherBeforeRelease;
        assertAll(
                () -> assertTrue(entered, "下播后没有去取名单"),
                () -> assertTrue(finishedWhileFetchHeld,
                        "没配报告推送的直播间，下播时别的监听要等名单取完"),
                () -> assertTrue(Files.isRegularFile(file), "名单取完没有留下"));
    }

    @Test
    @DisplayName("16 场同时下播都留下名单，第 17 场排不上并告警")
    void simultaneousLiveOffsKeepAllSixteenRosters() throws Exception {
        var firstTwoFetching = new CountDownLatch(2);
        var releaseFetch = new CountDownLatch(1);
        var api = mock(BilibiliApiUtil.class);
        when(api.getGuardList(anyLong(), anyLong())).thenAnswer(invocation -> {
            firstTwoFetching.countDown();
            assertTrue(releaseFetch.await(10, TimeUnit.SECONDS), "取名单未获放行");
            return Optional.of(List.of(new GuardMember(AUDIENCE, "星港", 3, 1280)));
        });
        var data = mock(LiveDataService.class);
        when(data.getLiveStartTime(anyString(), anyLong())).thenReturn(Optional.of(START));
        var archive = archive();
        var keeper = new BilibiliGuardRosterKeeper(api, archive, data);
        var logger = (Logger) LoggerFactory.getLogger(BilibiliGuardRosterKeeper.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            var rooms = LongStream.range(UID, UID + 17)
                    .mapToObj(uid -> new BilibiliLiveOffEvent(new LiveStreamerInfo(uid, "主播", ROOM + uid - UID)))
                    .toList();
            rooms.subList(0, 2).forEach(keeper::onLiveOff);
            assertTrue(firstTwoFetching.await(5, TimeUnit.SECONDS), "前两场还没开始取名单");
            rooms.subList(2, 16).forEach(keeper::onLiveOff);
            long warningsAtSixteen = skippedRosterWarnings(logs);
            keeper.onLiveOff(rooms.get(16));
            long warningsAtSeventeen = skippedRosterWarnings(logs);
            releaseFetch.countDown();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
            List<Long> missing = missingRosters(archive);
            while (!missing.isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(10);
                missing = missingRosters(archive);
            }
            var missingUids = missing;
            assertAll(
                    () -> assertEquals(16, 16 - missingUids.size(), "没有留下名单的主播 UID " + missingUids),
                    () -> assertEquals(0, warningsAtSixteen, "16 场同时下播时的排不上告警数"),
                    () -> assertEquals(1, warningsAtSeventeen - warningsAtSixteen, "第 17 场的排不上告警数"),
                    () -> verify(api, never()).getGuardList(ROOM + 16, UID + 16));
        } finally {
            releaseFetch.countDown();
            keeper.stopFetching();
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    @DisplayName("没配直播报告：名单没取全时，留下的人数仍是首页报的总数")
    void shortListKeepsTheCountFromTheFirstPage() throws Exception {
        BilibiliApiUtil api = mock(BilibiliApiUtil.class);
        when(api.getGuardList(ROOM, UID)).thenReturn(Optional.of(new GuardListFetch(
                List.of(new GuardMember(AUDIENCE, "星港", 3, 40)), 1280)));
        LiveDataService data = mock(LiveDataService.class);
        when(data.getLiveStartTime(anyString(), eq(UID))).thenReturn(Optional.of(START));
        BilibiliGuardRosterKeeper keeper = new BilibiliGuardRosterKeeper(api, archive(), data, Runnable::run);
        keeper.onLiveOff(new BilibiliLiveOffEvent(new LiveStreamerInfo(UID, "主播甲", ROOM)));

        Path file = temp.resolve("details").resolve(PLATFORM + "-" + UID + "-" + START).resolve("guards.json");
        int total = Files.isRegularFile(file)
                ? GuardRosterFile.parse(Files.readString(file)).map(GuardRosterFile.Parsed::total).orElse(-1)
                : -1;
        assertAll(
                () -> assertEquals(1280, total, "名单没取全时，留下的人数比首页报的总数少"),
                () -> verify(api, never()).getGuardCount(anyLong(), anyLong()));
    }

    private void assertFetchLeftNothing(BilibiliApiUtil api, long uid) {
        Path file = temp.resolve("details").resolve(PLATFORM + "-" + uid + "-" + START).resolve("guards.json");
        long fetches = mockingDetails(api).getInvocations().stream()
                .filter(invocation -> "getGuardList".equals(invocation.getMethod().getName()))
                .filter(invocation -> Long.valueOf(uid).equals(invocation.getArgument(1)))
                .count();
        boolean left = Files.exists(file);
        assertFalse(fetches == 0 || left,
                "取名单失败，却留下了一份空名单，重画会变成没人上舰（取过=" + fetches + "，文件在=" + left + "）");
    }

    private long skippedRosterWarnings(ListAppender<ILoggingEvent> logs) {
        return logs.list.stream()
                .filter(event -> event.getLevel() == Level.WARN && event.getFormattedMessage().contains("排不上"))
                .count();
    }

    private List<Long> missingRosters(LiveDetailArchive archive) {
        return LongStream.range(UID, UID + 16).boxed()
                .filter(uid -> archive.readText(PLATFORM, uid, START, GuardRosterFile.NAME).isEmpty())
                .toList();
    }

    private LiveDetailArchive archive() {
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getLive().setSaveLiveData(false);
        properties.getLive().setLiveDataPath(temp.resolve("data.json").toString());
        return new LiveDetailArchive(properties);
    }
}
