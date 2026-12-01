package org.frostnova.nova.core.service.live;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.lang.JsonlFiles;
import org.frostnova.nova.core.model.LiveSession;
import org.frostnova.nova.core.model.RoomInfoSnapshot;
import org.frostnova.nova.core.model.SeriesPeak;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/**
 * 直播场次归档测试
 * <p>
 * 归档是运营分析唯一的数据源，且**一旦漏掉就永久补不回来**——
 * 本场数据会在下次开播时清空。因此边界情形要逐个钉死。
 */
@DisplayName("直播场次归档")
class LiveSessionArchiveTest {
    private static final long DAY = 86_400_000L;

    @TempDir
    Path dir;

    private LiveSessionArchive archive;

    @BeforeEach
    void setUp() {
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(dir.resolve("data.json").toString());
        archive = new LiveSessionArchive(properties);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"metrics\":{\"watched_count\":null}}", "{\"metrics\":{\"watched_count\":\"12\"}}",
            "{\"metrics\":{\"unused\":false}}", "{\"userCounts\":{\"enter_users\":\"3\"}}",
            "{\"userCounts\":{\"enter_users\":null}}", "{\"roomId\":{}}",
            "{\"maintenanceGapSeconds\":\"gap\"}", "{\"roomOutageSeconds\":{}}",
            "{\"titles\":[{\"at\":\"later\"}]}", "{\"peaks\":{\"watched_count\":{\"at\":1,\"value\":\"many\"}}}"
    })
    void archiveSkipsMalformedRows(String fields) throws Exception {
        var valid = JSONObject.of("platform", "test", "uid", 910000001L, "startTime", 1_000_000L,
                "metrics", Map.of("watched_count", 10));
        var invalid = JSONObject.parseObject(valid.toJSONString());
        invalid.put("startTime", 2_000_000L);
        invalid.putAll(JSONObject.parseObject(fields));
        Files.writeString(dir.resolve("sessions.jsonl"), valid + "\n"
                + JSON.toJSONString(invalid, com.alibaba.fastjson2.JSONWriter.Feature.WriteMapNullValue) + "\n"
                + valid.fluentPut("startTime", 3_000_000L) + "\n");
        var starts = archive.find(0, Long.MAX_VALUE).stream().map(LiveSession::startTime).toList();
        assertEquals(List.of(1_000_000L, 3_000_000L), starts);
    }

    @Test
    void archiveAcceptsLegacyFields() throws Exception {
        var legacy = JSONObject.of("platform", "test", "uid", 910000001L, "startTime", 1000,
                "userSets", Map.of("enter_users", List.of(920000001L, "viewer-x", Map.of())),
                "endReason", "OLD_REASON", "anonymousCounts", Map.of("enter_users", "unknown"),
                "peaks", Map.of("watched_count", Map.of("value", 5)));
        Files.writeString(dir.resolve("sessions.jsonl"), legacy.toJSONString());
        var starts = archive.find(0, Long.MAX_VALUE).stream().map(LiveSession::startTime).toList();
        assertEquals(List.of(1000L), starts);
    }

    @Test
    @DisplayName("没有归档文件时应返回空表而非报错")
    void emptyWhenNoFile() {
        assertTrue(archive.find(0, Long.MAX_VALUE).isEmpty());
        assertEquals(0, archive.summary().count());
        assertTrue(archive.latestUname("bilibili", STREAMER_UID).isEmpty());
    }

    @Test
    @DisplayName("两次状态刷新同时补昵称时，共用一次归档读取，避免重复读盘拖慢首页")
    void concurrentNameLookupsShareArchiveScan() throws Exception {
        Path file = dir.resolve("sessions.jsonl");
        String row = JSON.toJSONString(session(1_000_000L, 100));
        Files.writeString(file, row + "\n");
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var secondStarted = new CountDownLatch(1);
        var scans = new AtomicInteger();

        var first = new FutureTask<>(() -> {
            try (var files = mockStatic(JsonlFiles.class)) {
                files.when(() -> JsonlFiles.lines(file)).thenAnswer(call -> {
                    scans.incrementAndGet();
                    reading.countDown();
                    assertTrue(release.await(45, TimeUnit.SECONDS), "等待第二次刷新");
                    return Stream.of(row);
                });
                return archive.latestUname("bilibili", STREAMER_UID);
            }
        });
        var second = new FutureTask<>(() -> {
            try (var files = mockStatic(JsonlFiles.class)) {
                files.when(() -> JsonlFiles.lines(file)).thenAnswer(call -> {
                    scans.incrementAndGet();
                    return Stream.of(row);
                });
                secondStarted.countDown();
                return archive.latestUname("bilibili", STREAMER_UID);
            }
        });
        var firstThread = new Thread(first);
        var secondThread = new Thread(second);
        firstThread.start();
        try {
            assertTrue(reading.await(15, TimeUnit.SECONDS), "等待第一次刷新读取归档");
            secondThread.start();
            assertTrue(secondStarted.await(15, TimeUnit.SECONDS), "等待第二次刷新开始");
            var threads = ManagementFactory.getThreadMXBean();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!second.isDone()) {
                var info = threads.getThreadInfo(secondThread.getId());
                if (info != null && info.getLockOwnerId() == firstThread.getId()) break;
                assertTrue(System.nanoTime() < deadline, "等待第二次刷新读盘或等待第一次刷新");
                Thread.sleep(10);
            }
        } finally {
            release.countDown();
        }
        var expected = Optional.of(session(1_000_000L, 100).uname());
        assertEquals(expected, first.get(15, TimeUnit.SECONDS));
        assertEquals(expected, second.get(15, TimeUnit.SECONDS));
        assertEquals(1, scans.get(), "两次刷新同时读取了整份归档");
    }

    @Test
    @DisplayName("首页补昵称时逐场选名，避免历史场次多时整份归档同时留在内存")
    void selectsNameBeforeReadingNextSession() throws Exception {
        Path file = dir.resolve("sessions.jsonl");
        String first = JSONObject.of("platform", "bilibili", "uid", STREAMER_UID, "startTime", 1000,
                "uname", "上一场的昵称").toJSONString();
        String second = JSONObject.of("platform", "bilibili", "uid", STREAMER_UID, "startTime", 2000,
                "uname", "最新场次的昵称").toJSONString();
        Files.writeString(file, first + "\n" + second + "\n");
        var selected = new AtomicInteger();

        try (var files = mockStatic(JsonlFiles.class);
             var sessions = mockConstruction(LiveSession.class, (session, call) -> {
                 when(session.platform()).thenReturn("bilibili");
                 when(session.uid()).thenReturn(STREAMER_UID);
                 when(session.startTime()).thenReturn((Long) call.arguments().get(4));
                 when(session.uname()).thenAnswer(invocation -> {
                     selected.incrementAndGet();
                     return (String) call.arguments().get(2);
                 });
             })) {
            files.when(() -> JsonlFiles.lines(file)).thenReturn(Stream.of(first, second).peek(line -> {
                if (line.equals(second)) {
                    assertEquals(1, selected.get(), "读取下一场前应已选取上一场的昵称");
                }
            }));

            assertEquals(Optional.of("最新场次的昵称"), archive.latestUname("bilibili", STREAMER_UID));
        }
    }

    @Test
    @DisplayName("归档后应能原样读回，含指标与人数")
    void appendThenRead() {
        archive.append(session(1_000_000L, 3600));

        List<LiveSession> found = archive.find(0, Long.MAX_VALUE);

        assertEquals(1, found.size());
        LiveSession s = found.get(0);
        assertEquals("测试主播", s.uname());
        assertEquals(3600, s.durationSeconds());
        assertEquals(455.0, s.metric("danmu_count"));
        assertEquals(33, s.userCount("danmu_users"));
    }

    @Test
    @DisplayName("多场应逐条追加，不覆盖既有记录")
    void appendsWithoutOverwriting() {
        archive.append(session(1_000_000L, 100));
        archive.append(session(2_000_000L, 200));
        archive.append(session(3_000_000L, 300));

        assertEquals(3, archive.find(0, Long.MAX_VALUE).size());
        assertEquals(3, archive.summary().count());
    }

    @Test
    @DisplayName("按时间区间筛选，且以开播时刻归属")
    void filtersByStartTime() {
        long base = 10 * DAY;
        archive.append(session(base, 100));
        archive.append(session(base + DAY, 100));
        archive.append(session(base + 2 * DAY, 100));

        // 左闭右开
        List<LiveSession> found = archive.find(base, base + 2 * DAY);

        assertEquals(2, found.size());
        assertEquals(base, found.get(0).startTime());
        assertEquals(base + DAY, found.get(1).startTime());
    }

    @Test
    @DisplayName("跨零点的直播应整场算在开播那一天，不被拆成两半")
    void sessionSpanningMidnightBelongsToStartDay() {
        // 23:30 开播，播到次日 01:30
        long start = 10 * DAY + 23 * 3600_000L + 1800_000L;
        archive.append(new LiveSession("bilibili", 1L, "测试主播", 2L, start,
                start + 2 * 3600_000L, 7200, Map.of(), Map.of()));

        // 按「开播那一天」查得到
        assertEquals(1, archive.find(10 * DAY, 11 * DAY).size());
        // 按「结束那一天」查不到——否则同一场会在两个周期里各算一次
        assertEquals(0, archive.find(11 * DAY, 12 * DAY).size());
    }

    @Test
    @DisplayName("结果应按开播时间升序，与写入顺序无关")
    void resultsAreSortedByStartTime() throws Exception {
        Files.writeString(dir.resolve("sessions.jsonl"), """
                {"platform":"bilibili","uid":33,"startTime":3000000}
                {"platform":"bilibili","uid":17,"startTime":2000000}
                {"platform":"bilibili","uid":1,"startTime":1000000}
                """);

        List<LiveSession> found = archive.find(0, Long.MAX_VALUE);

        assertEquals(List.of(1_000_000L, 2_000_000L, 3_000_000L),
                found.stream().map(LiveSession::startTime).toList());
        assertEquals(List.of(1L, 17L, 33L), archive.streamerUids("bilibili"));
    }

    @Test
    @DisplayName("坏行应被跳过，不影响其余记录")
    void skipsCorruptLines() throws Exception {
        archive.append(session(1_000_000L, 100));
        Files.writeString(dir.resolve("sessions.jsonl"), "这不是 JSON\n",
                StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
        archive.append(session(2_000_000L, 200));

        // 一份归档不该因为中间一行坏掉就整个不可用
        assertEquals(2, archive.find(0, Long.MAX_VALUE).size());
        assertEquals(2, archive.summary().count());
    }

    @Test
    @DisplayName("归档最后一行是半截时，下一场仍能读出，只丢坏的那一场")
    void truncatedTailDoesNotSwallowTheNextSession() throws Exception {
        Files.writeString(dir.resolve("sessions.jsonl"),
                "{\"platform\":\"bilibili\",\"uid\":1,\"uname\":\"坏掉的那场\"", StandardCharsets.UTF_8);

        archive.append(session(2_000_000L, 200));

        List<LiveSession> found = archive.find(0, Long.MAX_VALUE);
        assertEquals(1, found.size(), "半截的上一行把下一场一起弄丢了");
        assertEquals("测试主播", found.get(0).uname());
        assertEquals(2_000_000L, found.get(0).startTime());
        assertEquals(1, archive.summary().count(), "坏的那一场不该还算在运营统计里");
    }

    @Test
    @DisplayName("概况应给出条数与最早最晚的开播时刻")
    void summaryReportsRange() {
        archive.append(session(3_000_000L, 300));
        archive.append(session(1_000_000L, 100));

        LiveSessionArchive.Summary summary = archive.summary();

        assertEquals(2, summary.count());
        assertEquals(1_000_000L, summary.earliestStart());
        assertEquals(3_000_000L, summary.latestStart());
    }

    @Test
    @DisplayName("停机缺口应原样存回读出")
    void keepsMaintenanceGap() {
        archive.append(new LiveSession("bilibili", 1L, "测试主播", 2L, 1_000_000L, 1_100_000L, 100,
                Map.of(), Map.of(), org.frostnova.nova.core.enums.LiveEndReason.UNCLOSED, List.of(), 42));

        LiveSession session = archive.find(0, Long.MAX_VALUE).get(0);

        assertEquals(42, session.maintenanceGapSeconds());
        assertTrue(session.hasMaintenanceGap());
    }

    @Test
    @DisplayName("4.3.0 之前的记录没有缺口字段，读成 0 且不报错")
    void oldRecordsHaveNoMaintenanceGap() throws Exception {
        // 手工写一行当年格式的记录：没有 endReason、没有 titles、没有 maintenanceGapSeconds
        Files.writeString(dir.resolve("sessions.jsonl"),
                "{\"platform\":\"bilibili\",\"uid\":1,\"uname\":\"测试主播\",\"roomId\":2,"
                        + "\"startTime\":1000000,\"endTime\":1100000,\"durationSeconds\":100,"
                        + "\"metrics\":{\"danmu_count\":455},\"userCounts\":{\"danmu_users\":33}}\n",
                StandardCharsets.UTF_8);

        LiveSession session = archive.find(0, Long.MAX_VALUE).get(0);

        assertEquals(0, session.maintenanceGapSeconds());
        assertFalse(session.hasMaintenanceGap(), "读成 0 表示「当年没在算」，不表示「保证一秒没漏」");
        assertEquals(455.0, session.metric("danmu_count"));
    }

    @Test
    @DisplayName("落盘一行的键集是对外接口，钉死")
    void lineKeySetIsTheInterface() throws Exception {
        // 一行里的键名是外部工具直接消费的接口面：给 LiveSession 加一个字段、
        // 换一种序列化配置，都会悄悄改掉这一行的形状而仓内无一处报错。
        // 这一格把现状钉死——多一个键、少一个键都红。
        archive.append(new LiveSession("bilibili", STREAMER_UID, "测试主播", ROOM_ID,
                1_000_000L, 1_003_600_000L, 3600,
                Map.of("danmu_count", 455.0),
                Map.of("danmu_users", 2),
                org.frostnova.nova.core.enums.LiveEndReason.NORMAL,
                List.of(new RoomInfoSnapshot(1_000_000L, "开播时的标题", "虚拟主播")),
                7,
                Map.of("danmu_users", List.of(19427650908284L, 19471545457530L)),
                3,
                Map.of("danmu_count", new SeriesPeak(1_002_520_000L, 34)), Map.of()));

        JSONObject line = JSON.parseObject(Files.readAllLines(
                dir.resolve("sessions.jsonl"), StandardCharsets.UTF_8).get(0));

        List<String> red = new ArrayList<>();
        try {
            assertEquals(Set.of("platform", "uid", "uname", "roomId", "startTime", "endTime", "durationSeconds",
                    "metrics", "userCounts", "endReason", "titles", "maintenanceGapSeconds", "userSets",
                    "roomOutageSeconds", "peaks", "anonymousCounts"), line.keySet(), "① 顶层键集");
        } catch (Throwable t) {
            red.add("① " + t.getMessage());
        }
        try {
            assertEquals(Set.of("at", "title", "area"), line.getJSONArray("titles").getJSONObject(0).keySet(),
                    "② titles[0] 键集");
            assertEquals(Set.of("at", "value"), line.getJSONObject("peaks").getJSONObject("danmu_count").keySet(),
                    "② peaks 值键集");
        } catch (Throwable t) {
            red.add("② " + t.getMessage());
        }
        if (!red.isEmpty()) {
            fail(red.size() + " 问红：" + String.join("；", red));
        }
    }

    // 防止匿名造成的名单缺项在归档读取时消失，被当成完整名单分析。
    @Test
    @DisplayName("匿名次数原样读回，坏项逐个跳过，不丢本场其余数据")
    void anonymousCountsSurviveReadingBadItems() throws Exception {
        JSONObject row = JSON.parseObject(JSON.toJSONString(session(1_000_000L, 100)));
        row.put("anonymousCounts", Map.of("danmu_users", 3, "gift_users", 2,
                "zero", 0, "negative", -1, "broken", "bad", "fraction", 1.5));
        Files.writeString(dir.resolve("sessions.jsonl"), row.toJSONString() + "\n");

        List<LiveSession> found = archive.find(0, Long.MAX_VALUE);
        assertEquals(1, found.size(), "坏项不能连累整场归档");
        assertEquals(Map.of("danmu_users", 3, "gift_users", 2),
                JSON.parseObject(JSON.toJSONString(found.get(0))).getJSONObject("anonymousCounts"),
                "名单缺项的次数必须留住");
    }

    @Test
    @DisplayName("老归档没有匿名次数时读成未知，不能补成0")
    void oldRecordsHaveUnknownAnonymousCounts() throws Exception {
        JSONObject old = JSON.parseObject(JSON.toJSONString(session(2_000_000L, 100)));
        old.remove("anonymousCounts");
        Files.writeString(dir.resolve("sessions.jsonl"), old.toJSONString() + "\n");
        LiveSession found = archive.find(0, Long.MAX_VALUE).get(0);
        assertNull(found.anonymousCounts(), "老记录缺字段表示当时没有记录，不能补成0");
        assertNull(session(2_000_000L, 100).anonymousCounts(), "旧构造调用也没有记录匿名次数");
    }

    // 防止整场都认得出的新记录被当成当时没有记录，误判名单完整度未知。
    @Test
    @DisplayName("没有匿名事件的新记录写出空表，与老记录的未知分开")
    void zeroAnonymousCountsRemainKnown() throws Exception {
        archive.append(new LiveSession("bilibili", STREAMER_UID, "测试主播", ROOM_ID,
                1_000_000L, 1_100_000L, 100, Map.of(), Map.of(),
                org.frostnova.nova.core.enums.LiveEndReason.NORMAL, List.of(), 0, Map.of(), 0,
                Map.of(), Map.of()));
        String line = Files.readString(dir.resolve("sessions.jsonl"));
        assertTrue(line.contains("\"anonymousCounts\":{}"), "已记录且没有匿名事件，也必须写出空表");
        assertEquals(Map.of(), archive.find(0, Long.MAX_VALUE).get(0).anonymousCounts(),
                "新记录空表表示已记录且没有匿名事件");

        JSONObject old = JSON.parseObject(line);
        old.put("startTime", 2_000_000L);
        old.remove("anonymousCounts");
        Files.writeString(dir.resolve("sessions.jsonl"), old.toJSONString() + "\n",
                java.nio.file.StandardOpenOption.APPEND);
        assertNull(archive.find(2_000_000L, 3_000_000L).get(0).anonymousCounts(),
                "老记录未知不能与新记录的已记录为零混为一谈");
    }

    // ⚠️ 夹具一律用保留段假值。
    // 这里原本写的是真实主播 uid 与房间号——真实身份数据不进测试夹具，
    // 那正是 2026-08-12 那次泄漏的成因（「照真实场景写测试最省事」）
    private static final long STREAMER_UID = 19532742171987L;
    private static final long ROOM_ID = 47789014283216L;

    private LiveSession session(long startTime, long durationSeconds) {
        return new LiveSession("bilibili", STREAMER_UID, "测试主播", ROOM_ID,
                startTime, startTime + durationSeconds * 1000, durationSeconds,
                Map.of("danmu_count", 455.0, "gift_value", 23.6),
                Map.of("danmu_users", 33, "gift_users", 13));
    }

    /**
     * 第③批：序列峰值
     * <p>
     * 峰值是<b>派生字段</b>：从本场序列算出来的，而序列下次开播就清零。
     * 这一批钉的是「算出来的那个数真的跟着场次落了盘」，以及
     * 「本版之前的那些场次读回来是『不知道』而不是 0」。
     */
    @org.junit.jupiter.api.Nested
    @DisplayName("序列峰值")
    class Peaks {
        @Test
        @DisplayName("峰值与时刻原样往返，多条曲线各留各的")
        void peaksRoundTrip() {
            archive.append(new LiveSession("bilibili", STREAMER_UID, "测试主播", ROOM_ID,
                    1_000_000L, 1_003_600_000L, 3600, Map.of(), Map.of(),
                    org.frostnova.nova.core.enums.LiveEndReason.NORMAL, List.of(), 0, Map.of(), 0,
                    Map.of("danmu_count", new SeriesPeak(1_002_520_000L, 34),
                            "watched_count", new SeriesPeak(1_003_500_000L, 8642))));

            LiveSession read = archive.find(0, Long.MAX_VALUE).get(0);

            assertTrue(read.hasPeaks());
            assertEquals(new SeriesPeak(1_002_520_000L, 34), read.peak("danmu_count").orElseThrow());
            assertEquals(new SeriesPeak(1_003_500_000L, 8642), read.peak("watched_count").orElseThrow());
        }

        @Test
        @DisplayName("本版之前的记录没有峰值：读成「不知道」而不是「最高 0」")
        void oldRecordsHaveNoPeaks() throws Exception {
            Files.writeString(dir.resolve("sessions.jsonl"),
                    "{\"platform\":\"bilibili\",\"uid\":1,\"uname\":\"测试主播\",\"roomId\":2,"
                            + "\"startTime\":1000000,\"endTime\":1100000,\"durationSeconds\":100,"
                            + "\"metrics\":{},\"userCounts\":{}}\n",
                    StandardCharsets.UTF_8);

            LiveSession read = archive.find(0, Long.MAX_VALUE).get(0);

            assertFalse(read.hasPeaks(),
                    "那时候的序列早就没了, 事后补不出来——界面上该显示「—」而不是 0");
            assertTrue(read.peak("danmu_count").isEmpty());
        }

        @Test
        @DisplayName("缺时刻的那一项整条跳过，不补一个 0 进去")
        void malformedPeakIsDropped() throws Exception {
            Files.writeString(dir.resolve("sessions.jsonl"),
                    "{\"platform\":\"bilibili\",\"uid\":1,\"uname\":\"测试主播\",\"roomId\":2,"
                            + "\"startTime\":1000000,\"endTime\":1100000,\"durationSeconds\":100,"
                            + "\"metrics\":{},\"userCounts\":{},"
                            + "\"peaks\":{\"danmu_count\":{\"value\":34},"
                            + "\"watched_count\":{\"at\":1050000,\"value\":8642}}}\n",
                    StandardCharsets.UTF_8);

            LiveSession read = archive.find(0, Long.MAX_VALUE).get(0);

            assertTrue(read.peak("danmu_count").isEmpty(),
                    "「峰值 34, 出现在开播那一刻」是一句会被人当真的假话");
            assertEquals(8642, read.peak("watched_count").orElseThrow().value());
        }
    }

    /**
     * 第②批：名单落盘（F5）与单房断线缺口
     * <p>
     * 两者<b>同动归档结构</b>，所以一批做完、一起测。
     */
    @org.junit.jupiter.api.Nested
    @DisplayName("名单落盘与单房断线缺口")
    class UserSetsAndOutage {
        /** 观众 uid 一律用保留段假值，绝不拿实抓语料里的真 uid 当夹具 */
        private LiveSession withSets(Map<String, List<Long>> sets, long gap, long outage) {
            return new LiveSession("bilibili", STREAMER_UID, "测试主播", ROOM_ID,
                    1_000_000L, 1_003_600_000L, 3600,
                    Map.of("danmu_count", 455.0),
                    Map.of("danmu_users", sets.getOrDefault("danmu_users", List.of()).size()),
                    org.frostnova.nova.core.enums.LiveEndReason.NORMAL, List.of(), gap, sets, outage);
        }

        @Test
        @DisplayName("⚠️ 守卫：归档必须留下参与者名单，只留人数等于每播一场丢一场")
        void archivesUserSets() {
            archive.append(withSets(Map.of(
                    "danmu_users", List.of(19427650908284L, 19471545457530L, 19879099161950L),
                    "gift_users", List.of(19427650908284L)), 0, 0));

            LiveSession s = archive.find(0, Long.MAX_VALUE).get(0);

            assertEquals(List.of(19427650908284L, 19471545457530L, 19879099161950L), s.userSet("danmu_users"),
                    "名单必须原样读回——它一次性，这一场丢了就再也补不回来");
            assertEquals(List.of(19427650908284L), s.userSet("gift_users"));
            assertTrue(s.hasUserSets());
        }

        @Test
        @DisplayName("名单长度必须与人数对得上——对不上说明落盘漏了")
        void userSetsAgreeWithCounts() {
            archive.append(withSets(Map.of("danmu_users", List.of(19427650908284L, 19471545457530L)), 0, 0));

            LiveSession s = archive.find(0, Long.MAX_VALUE).get(0);

            assertEquals(s.userCount("danmu_users"), s.userSet("danmu_users").size(),
                    "同一批数据落盘再读回，两者必须一致");
            assertFalse(s.userSetSuspicious("danmu_users"), "一致时不该报可疑");
        }

        @Test
        @DisplayName("尺子先过阳性对照：造一次故意不一致，上面那条断言必须抓得到")
        void inconsistencyIsDetectable() {
            // 人数写 9、名单只给 2 个——若断言写错方向或比了同一个值，这里会假绿
            archive.append(new LiveSession("bilibili", STREAMER_UID, "测试主播", ROOM_ID,
                    1_000_000L, 1_003_600_000L, 3600,
                    Map.of("danmu_count", 455.0),
                    Map.of("danmu_users", 9),
                    org.frostnova.nova.core.enums.LiveEndReason.NORMAL, List.of(), 0,
                    Map.of("danmu_users", List.of(19427650908284L, 19471545457530L)), 0));

            LiveSession s = archive.find(0, Long.MAX_VALUE).get(0);

            assertEquals(9, s.userCount("danmu_users"));
            assertEquals(2, s.userSet("danmu_users").size());
            assertTrue(s.userCount("danmu_users") != s.userSet("danmu_users").size(),
                    "阳性对照：不一致必须能被读出来，否则一致性断言是摆设");
        }

        @Test
        @DisplayName("两种缺口分开存、各自读回，不相加")
        void gapsStaySeparate() {
            archive.append(withSets(Map.of(), 754, 123));

            LiveSession s = archive.find(0, Long.MAX_VALUE).get(0);

            assertEquals(754, s.maintenanceGapSeconds(), "程序停机");
            assertEquals(123, s.roomOutageSeconds(), "单房断线");
            assertTrue(s.hasGap());
            // 停机期间所有房间都在断，两段必然重叠；相加就是重复计数
            assertEquals(877, s.maintenanceGapSeconds() + s.roomOutageSeconds(),
                    "这个和本身没有意义，写在这里是为了说明它不该被当成总缺口");
        }

        @Test
        @DisplayName("老记录没有这两项：名单读成空表、断线读成 0，且能与「真的是 0」分开")
        void oldRecordsRemainReadable() throws Exception {
            Files.writeString(dir.resolve("sessions.jsonl"),
                    "{\"platform\":\"bilibili\",\"uid\":1,\"uname\":\"测试主播\",\"roomId\":2,"
                            + "\"startTime\":1000000,\"endTime\":1100000,\"durationSeconds\":100,"
                            + "\"metrics\":{\"danmu_count\":455},\"userCounts\":{\"danmu_users\":33}}\n",
                    StandardCharsets.UTF_8);

            LiveSession s = archive.find(0, Long.MAX_VALUE).get(0);

            assertTrue(s.userSet("danmu_users").isEmpty());
            assertEquals(0, s.roomOutageSeconds());
            assertFalse(s.hasUserSets(),
                    "空名单要能与「这场真的没人」分开——否则历史场次会显示成零观众");
            // 老记录的既有字段一个都不能读坏
            assertEquals(455.0, s.metric("danmu_count"));
            assertEquals(33, s.userCount("danmu_users"));
        }

        @Test
        @DisplayName("名单里有一个坏项时，只跳过那一个，不丢掉整场")
        void oneBadUidDoesNotDropTheWholeList() throws Exception {
            Files.writeString(dir.resolve("sessions.jsonl"),
                    "{\"platform\":\"bilibili\",\"uid\":1,\"uname\":\"测试主播\",\"roomId\":2,"
                            + "\"startTime\":1000000,\"endTime\":1100000,\"durationSeconds\":100,"
                            + "\"metrics\":{},\"userCounts\":{},"
                            + "\"userSets\":{\"danmu_users\":[19427650908284,\"坏了\",19471545457530]}}\n",
                    StandardCharsets.UTF_8);

            LiveSession s = archive.find(0, Long.MAX_VALUE).get(0);

            assertEquals(List.of(19427650908284L, 19471545457530L), s.userSet("danmu_users"),
                    "名单一次性，坏一个不能连累其余的");
        }
        @Test
        @DisplayName("自校验绊线放宽到 ±1：差 1 是正常竞态不报，差 2 才当缺陷查")
        void toleratesOneOffButFlagsMore() {
            // 归档时人数与名单是两次独立调用取的，两次之间来一个人就差 1。
            // 绊线写成严格相等会在正常竞态上误报，而误报会把人训练成忽略告警
            LiveSession offByOne = new LiveSession("bilibili", STREAMER_UID, "测试主播", ROOM_ID,
                    1_000_000L, 1_003_600_000L, 3600, Map.of(), Map.of("danmu_users", 3),
                    org.frostnova.nova.core.enums.LiveEndReason.NORMAL, List.of(), 0,
                    Map.of("danmu_users", List.of(19427650908284L, 19471545457530L)), 0);
            assertFalse(offByOne.userSetSuspicious("danmu_users"), "差 1 属正常竞态，不该报");

            LiveSession offByTwo = new LiveSession("bilibili", STREAMER_UID, "测试主播", ROOM_ID,
                    1_000_000L, 1_003_600_000L, 3600, Map.of(), Map.of("danmu_users", 4),
                    org.frostnova.nova.core.enums.LiveEndReason.NORMAL, List.of(), 0,
                    Map.of("danmu_users", List.of(19427650908284L, 19471545457530L)), 0);
            assertTrue(offByTwo.userSetSuspicious("danmu_users"), "差 2 超出容差，必须报");
        }

        @Test
        @DisplayName("老记录没有名单时一律不报——那是个不存在的问题")
        void oldRecordsAreNeverSuspicious() throws Exception {
            // 名单 0 条 vs 人数 33，若不特判就会报缺陷，
            // 但那时候本来就不写名单，报的是一个不存在的问题
            Files.writeString(dir.resolve("sessions.jsonl"),
                    "{\"platform\":\"bilibili\",\"uid\":1,\"uname\":\"测试主播\",\"roomId\":2,"
                            + "\"startTime\":1000000,\"endTime\":1100000,\"durationSeconds\":100,"
                            + "\"metrics\":{},\"userCounts\":{\"danmu_users\":33}}\n",
                    StandardCharsets.UTF_8);

            LiveSession s = archive.find(0, Long.MAX_VALUE).get(0);

            assertEquals(33, s.userCount("danmu_users"));
            assertTrue(s.userSet("danmu_users").isEmpty());
            assertFalse(s.userSetSuspicious("danmu_users"),
                    "没有名单的年代不该被当成落盘缺陷");
        }
    }

    /**
     * 断电或被强杀恰好卡在写一个中文字的中间，盘上留下半个字。
     * 写入那头会把这半行隔开，可半个字本身留在文件里——每次按行读都会撞上它。
     */
    @org.junit.jupiter.api.Nested
    @DisplayName("归档里夹着半个中文字的一行")
    class HalfCharacterLine {
        private void archiveAroundHalfCharacter() throws Exception {
            archive.append(session(1_000_000L, 100));
            // 「截」是 E6 88 AA，只写进前两个字节，也没有换行
            Files.write(dir.resolve("sessions.jsonl"),
                    concat("{\"platform\":\"bilibili\",\"uid\":1,\"uname\":\"半".getBytes(StandardCharsets.UTF_8),
                            new byte[]{(byte) 0xE6, (byte) 0x88}),
                    java.nio.file.StandardOpenOption.APPEND);
            archive.append(new LiveSession("bilibili", STREAMER_UID, "改名以后", ROOM_ID,
                    2_000_000L, 2_200_000L, 200, Map.of(), Map.of()));
        }

        @Test
        @DisplayName("主播页场次照旧列得出坏行前后的场次，只少坏的那一行")
        void sessionsStillListed() throws Exception {
            archiveAroundHalfCharacter();

            assertEquals(List.of(1_000_000L, 2_000_000L),
                    archive.find(0, Long.MAX_VALUE).stream().map(LiveSession::startTime).toList(),
                    "半个字让整份归档读不出来，主播页场次与趋势一场都不剩");
        }

        @Test
        @DisplayName("归档概况照旧数得出条数")
        void summaryStillCounts() throws Exception {
            archiveAroundHalfCharacter();

            assertEquals(2, archive.summary().count());
        }

        @Test
        @DisplayName("推送取名的退路照旧取得到坏行之后那一场的昵称")
        void latestNameStillFound() throws Exception {
            archiveAroundHalfCharacter();

            assertEquals(java.util.Optional.of("改名以后"), archive.latestUname("bilibili", STREAMER_UID),
                    "取名退路抛了异常，要靠归档取昵称的那次推送发不出去");
        }

        @Test
        @DisplayName("坏行一直留在文件里，同一份文件只警告一次，文件变了再警告")
        void badLineWarnsOncePerFileState() throws Exception {
            archiveAroundHalfCharacter();
            Logger logger = (Logger) LoggerFactory.getLogger(LiveSessionArchive.class);
            ListAppender<ILoggingEvent> appender = new ListAppender<>();
            appender.start();
            logger.addAppender(appender);
            try {
                archive.find(0, Long.MAX_VALUE);
                archive.find(0, Long.MAX_VALUE);
                archive.find(0, Long.MAX_VALUE);
                assertEquals(1L, skipWarnings(appender), "主播页每开一次就记一行，日志被同一句刷屏");

                archive.append(session(3_000_000L, 300));
                archive.find(0, Long.MAX_VALUE);
                assertEquals(2L, skipWarnings(appender), "文件变了之后不再提示，坏行还在也没人知道");
            } finally {
                logger.detachAppender(appender);
            }
        }

        private long skipWarnings(ListAppender<ILoggingEvent> appender) {
            return appender.list.stream()
                    .filter(event -> event.getLevel() == Level.WARN)
                    .filter(event -> event.getFormattedMessage().startsWith("跳过归档中无法解析的一行"))
                    .count();
        }

        @Test
        @DisplayName("归档读不了时三处都按读不了处置，不往外抛")
        void unreadableArchiveIsNotThrown() throws Exception {
            // 同名的是个目录：属性取得到，读内容时才出错
            Files.createDirectories(dir.resolve("sessions.jsonl"));

            assertTrue(archive.find(0, Long.MAX_VALUE).isEmpty());
            assertEquals(0, archive.summary().count());
            assertTrue(archive.latestUname("bilibili", STREAMER_UID).isEmpty());
        }
    }

    private static byte[] concat(byte[] head, byte[] tail) {
        byte[] all = java.util.Arrays.copyOf(head, head.length + tail.length);
        System.arraycopy(tail, 0, all, head.length, tail.length);
        return all;
    }
}
