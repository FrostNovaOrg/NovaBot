package org.frostnova.nova.core.service.live;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.model.LiveGap;
import org.frostnova.nova.core.model.UserScore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 默认直播数据服务测试
 * <p>
 * 覆盖本场直播统计指标的累计、取最大、独立人数与重置语义，
 * 以及保存写到一半失败时原来的本场数据还在。
 */
@DisplayName("直播数据服务")
class DefaultLiveDataServiceTest {
    private static final String PLATFORM = "bilibili";

    private static final Long UID = 10001L;

    private DefaultLiveDataService service;

    @BeforeEach
    void setUp() {
        service = new DefaultLiveDataService(new NovaCoreProperties());
    }

    @Test
    @DisplayName("未记录过的指标应为 0")
    void unknownMetricIsZero() {
        assertEquals(0.0, service.getLiveMetric(PLATFORM, UID, "danmu_count"));
        assertEquals(0, service.getLiveMetricUserCount(PLATFORM, UID, "danmu_users"));
    }

    @Test
    @DisplayName("累加指标应逐次叠加")
    void incrementAccumulates() {
        service.incrementLiveMetric(PLATFORM, UID, "gift_value", 5.2);
        service.incrementLiveMetric(PLATFORM, UID, "gift_value", 4.8);

        assertEquals(10.0, service.getLiveMetric(PLATFORM, UID, "gift_value"));
    }

    @Test
    @DisplayName("取最大指标应只保留最大值")
    void maxKeepsLargest() {
        service.maxLiveMetric(PLATFORM, UID, "like_total", 100);
        service.maxLiveMetric(PLATFORM, UID, "like_total", 80);
        service.maxLiveMetric(PLATFORM, UID, "like_total", 120);

        assertEquals(120.0, service.getLiveMetric(PLATFORM, UID, "like_total"));
    }

    @Test
    @DisplayName("直接设定指标应覆盖而非叠加，用于记录快照类的值")
    void setOverwrites() {
        service.incrementLiveMetric(PLATFORM, UID, "fans_at_start", 100);
        service.setLiveMetric(PLATFORM, UID, "fans_at_start", 243);

        assertEquals(243.0, service.getLiveMetric(PLATFORM, UID, "fans_at_start"));
    }

    @Test
    @DisplayName("独立人数应对同一用户去重")
    void userCountDeduplicates() {
        service.recordLiveMetricUser(PLATFORM, UID, "danmu_users", 1L);
        service.recordLiveMetricUser(PLATFORM, UID, "danmu_users", 2L);
        service.recordLiveMetricUser(PLATFORM, UID, "danmu_users", 1L);

        assertEquals(2, service.getLiveMetricUserCount(PLATFORM, UID, "danmu_users"));
    }

    @Test
    @DisplayName("不同主播的指标应相互隔离")
    void metricsIsolatedPerStreamer() {
        service.incrementLiveMetric(PLATFORM, UID, "danmu_count", 3);
        service.incrementLiveMetric(PLATFORM, 20002L, "danmu_count", 7);

        assertEquals(3.0, service.getLiveMetric(PLATFORM, UID, "danmu_count"));
        assertEquals(7.0, service.getLiveMetric(PLATFORM, 20002L, "danmu_count"));
    }

    @Test
    @DisplayName("重置直播数据应清空指标与独立人数，且不影响其他主播")
    void resetClearsMetricsForSingleStreamer() {
        service.incrementLiveMetric(PLATFORM, UID, "danmu_count", 5);
        service.recordLiveMetricUser(PLATFORM, UID, "danmu_users", 1L);
        service.incrementLiveMetric(PLATFORM, 20002L, "danmu_count", 9);

        service.resetLiveData(PLATFORM, UID);

        assertEquals(0.0, service.getLiveMetric(PLATFORM, UID, "danmu_count"));
        assertEquals(0, service.getLiveMetricUserCount(PLATFORM, UID, "danmu_users"));
        assertEquals(9.0, service.getLiveMetric(PLATFORM, 20002L, "danmu_count"));
    }

    @Test
    @DisplayName("重置不影响开播时间等非指标数据")
    void resetKeepsNonMetricData() {
        service.setLiveStartTime(PLATFORM, UID, 123456L);
        service.incrementLiveMetric(PLATFORM, UID, "danmu_count", 5);

        service.resetLiveData(PLATFORM, UID);

        assertEquals(123456L, service.getLiveStartTime(PLATFORM, UID).orElseThrow());
    }

    // ============ 按用户计分（排行榜与个人数据） ============

    @Test
    @DisplayName("按用户计分应逐次累加")
    void userMetricAccumulates() {
        service.incrementLiveUserMetric(PLATFORM, UID, "gift_value", 1L, 5.2);
        service.incrementLiveUserMetric(PLATFORM, UID, "gift_value", 1L, 4.8);
        service.incrementLiveUserMetric(PLATFORM, UID, "gift_value", 2L, 3.0);

        assertEquals(10.0, service.getLiveUserMetric(PLATFORM, UID, "gift_value", 1L));
        assertEquals(3.0, service.getLiveUserMetric(PLATFORM, UID, "gift_value", 2L));
    }

    @Test
    @DisplayName("排行榜应按得分降序并截断到指定名次")
    void rankingSortsDescendingAndLimits() {
        service.incrementLiveUserMetric(PLATFORM, UID, "danmu_users", 1L, 3);
        service.incrementLiveUserMetric(PLATFORM, UID, "danmu_users", 2L, 9);
        service.incrementLiveUserMetric(PLATFORM, UID, "danmu_users", 3L, 5);

        List<UserScore> top2 = service.getLiveUserRanking(PLATFORM, UID, "danmu_users", 2);

        assertEquals(2, top2.size());
        assertEquals(2L, top2.get(0).userUid());
        assertEquals(9.0, top2.get(0).score());
        assertEquals(3L, top2.get(1).userUid());
    }

    @Test
    @DisplayName("排行榜取前 N 名时不足 N 人应返回实际人数")
    void rankingReturnsFewerWhenNotEnoughUsers() {
        service.incrementLiveUserMetric(PLATFORM, UID, "danmu_users", 1L, 1);

        assertEquals(1, service.getLiveUserRanking(PLATFORM, UID, "danmu_users", 10).size());
    }

    @Test
    @DisplayName("取前 0 名应返回空表而非全部")
    void rankingWithZeroLimitIsEmpty() {
        service.incrementLiveUserMetric(PLATFORM, UID, "danmu_users", 1L, 1);

        assertEquals(0, service.getLiveUserRanking(PLATFORM, UID, "danmu_users", 0).size());
    }

    @Test
    @DisplayName("记录参与用户等价于以增量 1 计分，且仍能正确统计人数")
    void recordUserIsIncrementByOne() {
        service.recordLiveMetricUser(PLATFORM, UID, "enter_users", 1L);
        service.recordLiveMetricUser(PLATFORM, UID, "enter_users", 1L);
        service.recordLiveMetricUser(PLATFORM, UID, "enter_users", 2L);

        assertEquals(2, service.getLiveMetricUserCount(PLATFORM, UID, "enter_users"));
        assertEquals(2.0, service.getLiveUserMetric(PLATFORM, UID, "enter_users", 1L));
    }

    @Test
    @DisplayName("名次应从 1 开始，未参与者为 0")
    void rankStartsAtOne() {
        service.incrementLiveUserMetric(PLATFORM, UID, "gift_value", 1L, 3);
        service.incrementLiveUserMetric(PLATFORM, UID, "gift_value", 2L, 9);
        service.incrementLiveUserMetric(PLATFORM, UID, "gift_value", 3L, 5);

        assertEquals(1, service.getLiveUserRank(PLATFORM, UID, "gift_value", 2L));
        assertEquals(2, service.getLiveUserRank(PLATFORM, UID, "gift_value", 3L));
        assertEquals(3, service.getLiveUserRank(PLATFORM, UID, "gift_value", 1L));
        assertEquals(0, service.getLiveUserRank(PLATFORM, UID, "gift_value", 99L));
    }

    @Test
    @DisplayName("同分应并列取较优名次")
    void rankTiesShareBestPosition() {
        service.incrementLiveUserMetric(PLATFORM, UID, "danmu_users", 1L, 5);
        service.incrementLiveUserMetric(PLATFORM, UID, "danmu_users", 2L, 5);
        service.incrementLiveUserMetric(PLATFORM, UID, "danmu_users", 3L, 1);

        // 两人同为 5 分时都算第 1，而不是一个第 1 一个第 2
        assertEquals(1, service.getLiveUserRank(PLATFORM, UID, "danmu_users", 1L));
        assertEquals(1, service.getLiveUserRank(PLATFORM, UID, "danmu_users", 2L));
        assertEquals(3, service.getLiveUserRank(PLATFORM, UID, "danmu_users", 3L));
    }

    @Test
    @DisplayName("未记录过的指标查名次应为 0 而非报错")
    void rankOfUnknownMetricIsZero() {
        assertEquals(0, service.getLiveUserRank(PLATFORM, UID, "gift_value", 1L));
    }

    @Test
    @DisplayName("重置直播数据应一并清空计分表")
    void resetClearsUserScores() {
        service.incrementLiveUserMetric(PLATFORM, UID, "gift_value", 1L, 5);

        service.resetLiveData(PLATFORM, UID);

        assertEquals(0.0, service.getLiveUserMetric(PLATFORM, UID, "gift_value", 1L));
        assertEquals(0, service.getLiveUserRanking(PLATFORM, UID, "gift_value", 10).size());
    }

    // ============ 时间序列（互动曲线） ============

    @Test
    @DisplayName("同一分钟内的互动应合并到同一个时间格")
    void seriesBucketsByMinute() {
        long minute = 1_700_000_040_000L;

        service.incrementLiveSeries(PLATFORM, UID, "danmu_count", minute, 3);
        service.incrementLiveSeries(PLATFORM, UID, "danmu_count", minute + 19_000, 5);

        java.util.Map<Long, Double> series = service.getLiveSeries(PLATFORM, UID, "danmu_count");
        assertEquals(1, series.size());
        assertEquals(8.0, series.values().iterator().next());
    }

    @Test
    @DisplayName("跨分钟的互动应落在不同时间格，且键为该格的起始时刻")
    void seriesSplitsAcrossMinutes() {
        long base = 1_700_000_040_000L;

        service.incrementLiveSeries(PLATFORM, UID, "danmu_count", base, 3);
        service.incrementLiveSeries(PLATFORM, UID, "danmu_count", base + 60_000, 5);

        java.util.Map<Long, Double> series = service.getLiveSeries(PLATFORM, UID, "danmu_count");
        assertEquals(2, series.size());
        // 键应是分钟的起点，而不是事件到达的那一刻
        assertEquals(3.0, series.get(1_700_000_040_000L));
        assertEquals(5.0, series.get(1_700_000_100_000L));
    }

    @Test
    @DisplayName("时间序列应按时间递增返回，绘图直接照单画即可")
    void seriesIsOrdered() {
        long base = 1_700_000_040_000L;
        service.incrementLiveSeries(PLATFORM, UID, "danmu_count", base + 180_000, 1);
        service.incrementLiveSeries(PLATFORM, UID, "danmu_count", base, 1);
        service.incrementLiveSeries(PLATFORM, UID, "danmu_count", base + 60_000, 1);

        List<Long> keys = new java.util.ArrayList<>(service.getLiveSeries(PLATFORM, UID, "danmu_count").keySet());
        assertEquals(List.of(base, base + 60_000, base + 180_000), keys);
    }

    @Test
    @DisplayName("重置直播数据应一并清空时间序列")
    void resetClearsSeries() {
        service.incrementLiveSeries(PLATFORM, UID, "danmu_count", 1_700_000_040_000L, 3);

        service.resetLiveData(PLATFORM, UID);

        assertTrue(service.getLiveSeries(PLATFORM, UID, "danmu_count").isEmpty());
    }

    @Test
    @DisplayName("词频应逐次累计")
    void wordFrequencyAccumulates() {
        service.incrementLiveWordFrequency(PLATFORM, UID, "唱歌");
        service.incrementLiveWordFrequency(PLATFORM, UID, "唱歌");
        service.incrementLiveWordFrequency(PLATFORM, UID, "好听");

        assertEquals(2, service.getLiveWordFrequencies(PLATFORM, UID).get("唱歌"));
        assertEquals(1, service.getLiveWordFrequencies(PLATFORM, UID).get("好听"));
    }

    @Test
    @DisplayName("重置直播数据应一并清空词频")
    void resetClearsWordFrequencies() {
        service.incrementLiveWordFrequency(PLATFORM, UID, "唱歌");

        service.resetLiveData(PLATFORM, UID);

        assertEquals(0, service.getLiveWordFrequencies(PLATFORM, UID).size());
    }

    @Test
    @DisplayName("指标快照应含全部本场指标")
    void snapshotsLiveMetrics() {
        service.incrementLiveMetric(PLATFORM, UID, "danmu_count", 144);
        service.incrementLiveMetric(PLATFORM, UID, "gift_value", 0.4);

        java.util.Map<String, Double> snapshot = service.getLiveMetrics(PLATFORM, UID);

        assertEquals(2, snapshot.size());
        assertEquals(144.0, snapshot.get("danmu_count"));
        assertEquals(0.4, snapshot.get("gift_value"));
    }

    @Test
    @DisplayName("头像应以压缩态存储，但排行榜里拿到的是可直接下载的完整地址")
    void faceIsStoredCompactButReadBackWhole(@TempDir Path dir) throws Exception {
        Path data = dir.resolve("data.json");
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(data.toString());
        service = new DefaultLiveDataService(properties);

        String url = "https://i0.hdslb.com/bfs/face/00112233445566778899aabbccddeeff00112233.jpg";
        service.incrementLiveUserMetric(PLATFORM, UID, "gift_users", 1L, 5);
        service.recordLiveUserFace(PLATFORM, UID, 1L, url);

        service.onContextClosedEvent();
        JSONObject saved = JSONObject.parseObject(Files.readString(data));
        assertEquals("0:00112233445566778899aabbccddeeff00112233.jpg",
                saved.getJSONObject("LiveUserFace:bilibili").getJSONObject("10001").getString("1"));

        // 但排行榜拿到的必须是能直接下载的完整地址
        assertEquals(url, service.getLiveUserRanking(PLATFORM, UID, "gift_users", 1).get(0).userFace());
    }

    @Test
    @DisplayName("升级前存下的完整地址仍读得回来，不必迁移数据")
    void legacyWholeUrlStillReadable() {
        // 模拟升级前的数据：压缩逻辑上线前，库里存的是完整地址
        String url = "https://i0.hdslb.com/bfs/face/legacy.jpg";
        service.incrementLiveUserMetric(PLATFORM, UID, "gift_users", 1L, 5);
        service.recordLiveUserFace(PLATFORM, UID, 1L, url);

        assertEquals(url, service.getLiveUserRanking(PLATFORM, UID, "gift_users", 1).get(0).userFace());
    }

    @Test
    @DisplayName("重置直播数据应一并清空头像表")
    void resetClearsFaces() {
        service.recordLiveUserFace(PLATFORM, UID, 1L, "https://i0.hdslb.com/bfs/face/a.jpg");

        service.resetLiveData(PLATFORM, UID);

        service.incrementLiveUserMetric(PLATFORM, UID, "gift_users", 1L, 5);
        assertNull(service.getLiveUserRanking(PLATFORM, UID, "gift_users", 1).get(0).userFace());
    }

    @Test
    @DisplayName("本场排行显示记录的昵称")
    void liveRankingUsesRecordedName() {
        service.recordLiveUserName(PLATFORM, UID, 1L, "甲乙丙");

        service.incrementLiveUserMetric(PLATFORM, UID, "gift_users", 1L, 5);
        assertEquals("甲乙丙", service.getLiveUserRanking(PLATFORM, UID, "gift_users", 1).get(0).userName());
    }

    @Test
    @DisplayName("无数据时快照应为空表而非报错")
    void snapshotsEmptyWhenNoData() {
        assertTrue(service.getLiveMetrics(PLATFORM, UID).isEmpty());
        assertTrue(service.getLiveMetricUserSets(PLATFORM, UID).isEmpty());
    }

    @Test
    @DisplayName("带旧累计记录的直播数据可继续记入本场，旧记录无需再落盘")
    void resumesLiveDataWithLegacyTotals(@TempDir Path dir) throws Exception {
        Path data = dir.resolve("data.json");
        Files.writeString(data, """
                {
                  "LiveStatus:bilibili": {"10001": true},
                  "LiveStartTime:bilibili": {"10001": 1700000000000},
                  "LiveMetric:bilibili": {"10001": {"danmu_count": 17}},
                  "LiveMetricUser:bilibili": {"10001": {"danmu_users": {"1": 4}}},
                  "LiveMergedTotal:bilibili": {
                    "10001": {"metrics": {"danmu_count": 12}, "users": {"danmu_users": {"1": 3}}}
                  }
                }
                """);

        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(data.toString());
        DefaultLiveDataService opened = new DefaultLiveDataService(properties);
        opened.onApplicationReadyEvent();
        try {
            assertTrue(opened.getLiveStatus(PLATFORM, UID).orElseThrow());
            assertEquals(1700000000000L, opened.getLiveStartTime(PLATFORM, UID).orElseThrow());
            assertEquals(17.0, opened.getLiveMetric(PLATFORM, UID, "danmu_count"));
            assertEquals(4.0, opened.getLiveUserMetric(PLATFORM, UID, "danmu_users", 1L));

            opened.incrementLiveMetric(PLATFORM, UID, "danmu_count", 2);
            opened.incrementLiveUserMetric(PLATFORM, UID, "danmu_users", 1L, 2);
        } finally {
            opened.onContextClosedEvent();
        }
        JSONObject saved = JSONObject.parseObject(Files.readString(data));
        assertEquals(19, saved.getJSONObject("LiveMetric:bilibili").getJSONObject("10001").getIntValue("danmu_count"));
        assertEquals(6, saved.getJSONObject("LiveMetricUser:bilibili").getJSONObject("10001")
                .getJSONObject("danmu_users").getIntValue("1"));
        assertFalse(saved.containsKey("LiveMergedTotal:bilibili"));
    }

    /**
     * 失败的注入：临时文件的位置先被占成一个目录。
     * 启动时会立刻再存一次；直写会改掉原文件，先写临时文件再换上则写不进去。
     */
    @Test
    @DisplayName("保存直播数据写到一半失败时，原来的本场数据还在")
    void failedSaveLeavesPreviousLiveData(@TempDir Path dir) throws Exception {
        Path data = dir.resolve("data.json");
        String original = "{\"LiveMetric:bilibili\":{\"10001\":{\"danmu_count\":455}}}";
        Files.writeString(data, original);
        Files.createDirectory(dir.resolve("data.json.tmp"));

        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(data.toString());
        DefaultLiveDataService opened = new DefaultLiveDataService(properties);
        opened.onApplicationReadyEvent();
        try {
            assertEquals(original, Files.readString(data), "写到一半失败时盘上的直播数据被改掉了");
        } finally {
            opened.onContextClosedEvent();
        }

        DefaultLiveDataService restarted = new DefaultLiveDataService(properties);
        restarted.onApplicationReadyEvent();
        try {
            assertEquals(455.0, restarted.getLiveMetric(PLATFORM, UID, "danmu_count"),
                    "重启后原来的本场弹幕数没了");
            assertEquals(original, Files.readString(data), "重启后又把原来的直播数据盖掉了");
        } finally {
            restarted.onContextClosedEvent();
        }
    }

    /**
     * 直播数据不含秘密，新建时跟系统默认权限走，不必收得比直接写还紧
     */
    @Test
    @DisplayName("新建的直播数据文件跟着系统默认权限走")
    void newLiveDataFileFollowsSystemDefault(@TempDir Path dir) throws Exception {
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(dir.resolve("data.json").toString());
        DefaultLiveDataService opened = new DefaultLiveDataService(properties);
        opened.onApplicationReadyEvent();
        try {
            opened.incrementLiveMetric(PLATFORM, UID, "danmu_count", 1);
            opened.saveNow(false);

            Path probe = dir.resolve("probe.txt");
            Files.writeString(probe, "p\n", StandardCharsets.UTF_8);
            assertEquals(Files.getPosixFilePermissions(probe),
                    Files.getPosixFilePermissions(dir.resolve("data.json")),
                    "不含秘密的件新建时该跟直接写一样宽");
        } finally {
            opened.onContextClosedEvent();
        }
    }

    /**
     * 注入：直播数据停在多字节字「名」的中间。
     * 字节读到了，解不成文本。这不是权限问题，应按解析不了改名留底，随后的保存照常写盘。
     */
    @Test
    @DisplayName("直播数据停在多字节字的中间时，按解析不了改名留底，之后的保存照常写盘")
    void truncatedMultibyteLiveDataIsParkedAndWritten(@TempDir Path dir) throws Exception {
        Path data = dir.resolve("data.json");
        byte[] broken = cutInsideCharacter("{\"主播名\":{\"10001\":{\"danmu_count\":455}}}");
        Files.write(data, broken);

        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(data.toString());
        DefaultLiveDataService opened = new DefaultLiveDataService(properties);
        opened.onApplicationReadyEvent();
        try {
            assertEquals(0.0, opened.getLiveMetric(PLATFORM, UID, "danmu_count"),
                    "半截多字节直播数据不该读出半份指标");

            Path parked = parkedCopy(dir, "data.json.bad-");
            assertArrayEquals(broken, Files.readAllBytes(parked), "留底的半截多字节坏件字节变了");

            opened.incrementLiveMetric(PLATFORM, UID, "danmu_count", 1);
            opened.saveNow(false);

            assertArrayEquals(broken, Files.readAllBytes(parked), "之后的保存把留底的坏件盖掉了");
            assertFalse(Arrays.equals(broken, Files.readAllBytes(data)), "坏内容还占着直播数据的位置");
        } finally {
            opened.onContextClosedEvent();
        }

        DefaultLiveDataService restarted = new DefaultLiveDataService(properties);
        restarted.onApplicationReadyEvent();
        try {
            assertEquals(1.0, restarted.getLiveMetric(PLATFORM, UID, "danmu_count"),
                    "半截多字节被当成读不了，这一轮没有写盘");
        } finally {
            restarted.onContextClosedEvent();
        }
    }

    /**
     * 注入：把直播数据文件的读权限拿掉，跑完再放回。
     * 权限不足时文件本身是好的；改名挪走之后，权限修好了也读不回原来的本场数据。
     */
    @Test
    @DisplayName("直播数据一时读不了时，文件留在原名、字节不动，这一轮自动保存和收尾保存都不写盘，修好后重启本场数据还在")
    void unreadableLiveDataIsLeftUntouched(@TempDir Path dir) throws Exception {
        Path data = dir.resolve("data.json");
        byte[] original = "{\"LiveMetric:bilibili\":{\"10001\":{\"danmu_count\":455}}}"
                .getBytes(StandardCharsets.UTF_8);
        Files.write(data, original);
        denyRead(data);

        Logger logger = (Logger) LoggerFactory.getLogger(DefaultLiveDataService.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            NovaCoreProperties properties = new NovaCoreProperties();
            properties.getLive().setLiveDataPath(data.toString());
            DefaultLiveDataService opened = new DefaultLiveDataService(properties);
            try {
                opened.onApplicationReadyEvent();
                try {
                    assertEquals(0.0, opened.getLiveMetric(PLATFORM, UID, "danmu_count"),
                            "读不了时仍应以内空数据跑");
                    opened.incrementLiveMetric(PLATFORM, UID, "danmu_count", 1);
                    opened.saveNow(false);
                    opened.saveNow(false);
                } finally {
                    opened.onContextClosedEvent();
                }
            } finally {
                if (Files.exists(data)) {
                    allowOwnerReadWrite(data);
                }
            }

            assertFalse(anyNameStartsWith(dir, "data.json.bad-"), "读不了时把直播数据改名挪走了");
            assertArrayEquals(original, Files.readAllBytes(data), "读不了时自动保存或收尾保存把直播数据盖掉了");

            DefaultLiveDataService restarted = new DefaultLiveDataService(properties);
            restarted.onApplicationReadyEvent();
            try {
                assertEquals(455.0, restarted.getLiveMetric(PLATFORM, UID, "danmu_count"),
                        "修好后重启，原来的本场弹幕数没了");
            } finally {
                restarted.onContextClosedEvent();
            }

            assertTrue(appender.list.stream().anyMatch(event ->
                            event.getLevel() == Level.ERROR
                                    && event.getFormattedMessage().contains("常见原因是文件权限")),
                    "启动时没说明常见原因是文件权限");
            long skipNotes = appender.list.stream()
                    .filter(event -> event.getLevel() == Level.WARN)
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(message -> message.contains("这次运行里的改动都不会存盘，修好后重启才恢复"))
                    .count();
            assertEquals(1L, skipNotes, "挂起后第一次跳过保存应记一条，第二次不再记");
        } finally {
            logger.detachAppender(appender);
        }
    }

    /** 在「名」这个多字节字的中间截断，留下解不成字的半截。 */
    private static byte[] cutInsideCharacter(String text) {
        int at = text.indexOf('名');
        if (at < 0) {
            throw new IllegalStateException("样例里没有用来截断的字");
        }
        byte[] head = text.substring(0, at).getBytes(StandardCharsets.UTF_8);
        byte[] character = "名".getBytes(StandardCharsets.UTF_8);
        byte[] broken = Arrays.copyOf(head, head.length + character.length - 1);
        System.arraycopy(character, 0, broken, head.length, character.length - 1);
        return broken;
    }

    private static Path parkedCopy(Path dir, String prefix) throws Exception {
        try (Stream<Path> children = Files.list(dir)) {
            return children.filter(path -> path.getFileName().toString().startsWith(prefix))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("坏件没有改名留底"));
        }
    }

    private static void denyRead(Path path) throws Exception {
        Files.setPosixFilePermissions(path, Set.of());
    }

    private static void allowOwnerReadWrite(Path path) throws Exception {
        Files.setPosixFilePermissions(path, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
    }

    private static boolean anyNameStartsWith(Path dir, String prefix) throws Exception {
        try (Stream<Path> children = Files.list(dir)) {
            return children.anyMatch(path -> path.getFileName().toString().startsWith(prefix));
        }
    }
    @Nested
    @DisplayName("停机与断线记录保留期及条数上限")
    class GapRetention {
        private static final long DAY = 86_400_000L;
        private static final String PLATFORM = "bilibili";
        private static final long UID = 10001L;

        @TempDir
        Path dir;

        // 防止历史停机被误当作全程在线，进而把未采到的日子算成确认没播。
        @Test
        @DisplayName("停机记录保留31天与399天前的缺口，删除401天前的缺口")
        void downtimeKeepsNearlyAYear() throws Exception {
            retention(false);
        }

        // 防止历史房间断线被误当作一直在看，进而把未采到的日子算成确认没播。
        @Test
        @DisplayName("房间断线保留31天与399天前的缺口，删除401天前的缺口")
        void roomOutageKeepsNearlyAYear() throws Exception {
            retention(true);
        }

        @Test
        @DisplayName("停机记录超过5000条时删掉最早的，防止数据文件持续膨胀")
        void downtimeDropsOldestAboveLimit() throws Exception {
            cap(false);
        }

        @Test
        @DisplayName("每个房间断线各限5000条，防止数据文件持续膨胀")
        void roomOutageDropsOldestAboveLimit() throws Exception {
            cap(true);
        }

        // 防止记录超限后重叠的断线被归给另一种成因。
        @Test
        @DisplayName("断线记录超限后仍按原顺序划分重叠区间的成因")
        void roomOutageCapPreservesOverlappingReasons() throws Exception {
            long base = System.currentTimeMillis() - DAY;
            DefaultLiveDataService control = new DefaultLiveDataService(new NovaCoreProperties());
            control.recordRoomOutage(PLATFORM, UID, base + 100_000, base + 200_000, LiveGap.Reason.STREAM_LOSS);
            control.recordRoomOutage(PLATFORM, UID, base, base + 300_000, LiveGap.Reason.PARSE_DEGRADED);
            List<LiveGap> expected = List.of(
                    new LiveGap(base, base + 100_000, LiveGap.Reason.PARSE_DEGRADED),
                    new LiveGap(base + 100_000, base + 200_000, LiveGap.Reason.STREAM_LOSS),
                    new LiveGap(base + 200_000, base + 300_000, LiveGap.Reason.PARSE_DEGRADED));
            assertEquals(expected, control.roomOutageIntervals(PLATFORM, UID, base, base + 300_000));

            JSONArray entries = new JSONArray();
            IntStream.rangeClosed(1, 4999).forEach(i -> entries.add(entry(base - i * 10_000L)));
            DefaultLiveDataService loaded = boot(true, entries);
            try {
                loaded.recordRoomOutage(PLATFORM, UID, base + 100_000, base + 200_000, LiveGap.Reason.STREAM_LOSS);
                loaded.recordRoomOutage(PLATFORM, UID, base, base + 300_000, LiveGap.Reason.PARSE_DEGRADED);
                assertEquals(expected, loaded.roomOutageIntervals(PLATFORM, UID, base, base + 300_000),
                        "超限不能把重叠的断流改算成解析降级");
            } finally {
                loaded.onContextClosedEvent();
            }
            DefaultLiveDataService restarted = boot();
            try {
                assertEquals(expected, restarted.roomOutageIntervals(PLATFORM, UID, base, base + 300_000),
                        "落盘重启后也要保留原来的成因划分");
            } finally {
                restarted.onContextClosedEvent();
            }
        }

        private void retention(boolean room) throws Exception {
            long now = System.currentTimeMillis();
            JSONArray entries = new JSONArray();
            for (int days : new int[]{31, 399, 401}) {
                entries.add(entry(now - days * DAY));
            }
            DefaultLiveDataService service = boot(room, entries);
            try {
                record(service, room, now);
                assertAll(
                        () -> assertEquals(1, intervals(service, room, now - 31 * DAY).size(), "31天前的缺口不能丢"),
                        () -> assertEquals(1, intervals(service, room, now - 399 * DAY).size(), "399天前的缺口不能丢"),
                        () -> assertEquals(0, intervals(service, room, now - 401 * DAY).size(), "401天前的缺口应过期"));
                // 新写入的历史记录也必须遵守保留窗口。
                record(service, room, now - 401 * DAY);
                assertEquals(0, intervals(service, room, now - 401 * DAY).size());
            } finally {
                service.onContextClosedEvent();
            }
        }

        private void cap(boolean room) throws Exception {
            long now = System.currentTimeMillis();
            JSONArray entries = new JSONArray();
            // 倒序放入，验证删的是时间最早的，而非数组的第一项。
            IntStream.rangeClosed(1, 5000).forEach(i -> entries.add(entry(now - i * 10_000L)));
            DefaultLiveDataService service = boot(room, entries);
            try {
                record(service, room, now);
                assertAll(
                        () -> assertEquals(5000, all(service, room).size(), "每张表最多5000条"),
                        () -> assertEquals(0, intervals(service, room, now - 5000 * 10_000L).size(), "应删除时间最早的缺口"),
                        () -> assertEquals(1, intervals(service, room, now - 10_000L).size(), "较新的缺口必须保留"),
                        () -> assertEquals(1, intervals(service, room, now).size(), "本次缺口必须保留"));
                if (room) {
                    service.recordRoomOutage(PLATFORM, UID + 1, now, now + 1000, LiveGap.Reason.STREAM_LOSS);
                    assertEquals(5000, all(service, true).size(), "其他房间不得挤占本房间上限");
                    assertEquals(1, service.roomOutageIntervals(PLATFORM, UID + 1, 0, Long.MAX_VALUE).size());
                }
            } finally {
                service.onContextClosedEvent();
            }
            JSONObject saved = com.alibaba.fastjson2.JSON.parseObject(Files.readString(dir.resolve("data.json")));
            JSONArray kept = room ? saved.getJSONObject("RoomOutages:" + PLATFORM).getJSONArray(String.valueOf(UID))
                    : saved.getJSONArray("Downtimes");
            assertTrue(entries.subList(0, 4999).equals(kept.subList(0, 4999)),
                    "删掉最早的一条后，其余条目的落盘顺序不能改变");
        }

        private DefaultLiveDataService boot(boolean room, JSONArray entries) throws Exception {
            JSONObject data = new JSONObject();
            if (room) {
                JSONObject rooms = new JSONObject();
                rooms.put(String.valueOf(UID), entries);
                data.put("RoomOutages:" + PLATFORM, rooms);
            } else {
                data.put("Downtimes", entries);
            }
            Path path = dir.resolve("data.json");
            Files.writeString(path, data.toJSONString());
            return boot();
        }

        private DefaultLiveDataService boot() {
            NovaCoreProperties properties = new NovaCoreProperties();
            properties.getLive().setLiveDataPath(dir.resolve("data.json").toString());
            properties.getLive().setSaveLiveData(true);
            properties.getLive().setAutoSaveLiveDataInterval(3600);
            DefaultLiveDataService service = new DefaultLiveDataService(properties);
            service.onApplicationReadyEvent();
            return service;
        }

        private JSONObject entry(long from) {
            JSONObject entry = new JSONObject();
            entry.put("from", from);
            entry.put("to", from + 1000);
            return entry;
        }

        private void record(DefaultLiveDataService service, boolean room, long from) {
            if (room) {
                service.recordRoomOutage(PLATFORM, UID, from, from + 1000, LiveGap.Reason.STREAM_LOSS);
            } else {
                service.recordDowntime(from, from + 1000, LiveGap.Reason.RESTART);
            }
        }

        private List<LiveGap> intervals(DefaultLiveDataService service, boolean room, long from) {
            return room ? service.roomOutageIntervals(PLATFORM, UID, from, from + 1000)
                    : service.downtimeIntervals(from, from + 1000);
        }

        private List<LiveGap> all(DefaultLiveDataService service, boolean room) {
            return room ? service.roomOutageIntervals(PLATFORM, UID, 0, Long.MAX_VALUE)
                    : service.downtimeIntervals(0, Long.MAX_VALUE);
        }
    }
}
