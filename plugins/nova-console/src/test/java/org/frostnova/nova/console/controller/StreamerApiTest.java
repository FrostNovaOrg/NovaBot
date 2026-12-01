package org.frostnova.nova.console.controller;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.plugin.report.LiveDetail;
import org.frostnova.nova.core.plugin.report.LiveMetricCatalog;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.enums.LiveEndReason;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.model.LiveSession;
import org.frostnova.nova.core.model.PushMessage;
import org.frostnova.nova.core.model.PushTarget;
import org.frostnova.nova.core.model.PushUser;
import org.frostnova.nova.core.model.RoomInfoSnapshot;
import org.frostnova.nova.core.model.SeriesPeak;
import org.frostnova.nova.core.model.StreamerSnapshot;
import org.frostnova.nova.core.plugin.data.LiveDataService;
import org.frostnova.nova.core.service.live.LiveDetailArchive;
import org.frostnova.nova.core.plugin.report.LiveReportRedrawer;
import org.frostnova.nova.core.service.live.LiveSessionArchive;
import org.frostnova.nova.core.service.streamer.StreamerDirectory;
import org.frostnova.nova.core.service.live.StreamerSnapshotArchive;
import org.frostnova.nova.report.analytics.BilibiliLiveMetricCatalog;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 主播数据接口
 * <p>
 * 三位夹具主播分别落在三种状态上：在播、只采集不推送、已停用。<b>三种状态各得其一</b>
 * 是本组用例最要紧的一条——「已停用」这一档在内存里的数据源里根本不存在，
 * 名单要是问内存要的，它就永远是空的，而那时其余判据照样全绿。
 * <p>
 * 至于这些字段是不是真的从 HTTP 那一头下来（路由、三道闸、内容协商），
 * 只有真起一次产物才答得了；那一步另有安排，本组用例不假装自己答了。
 */
@DisplayName("主播数据接口")
class StreamerApiTest {
    private static final long DAY = 86_400_000L;

    @TempDir
    Path dir;

    private NovaCoreProperties properties;

    private AbstractDataSource dataSource;

    private LiveDataService liveDataService;

    private LiveSessionArchive archive;

    private StreamerSnapshotArchive snapshots;

    private LiveDetailArchive details;

    /** 有没有装重绘实现。没装时报告过期就是看不到了，装了才重画得出来 */
    private LiveReportRedrawer redrawer;

    /** 重画时拿到的那份明细，用来证明控制器喂给它的是这一场而不是另一场 */
    private final List<LiveDetail> redrawnFrom = new ArrayList<>();

    private StreamerController controller;

    /** 固定统计日的六点起点，夹具场次按「几天前」摆放 */
    private long todayStart;

    @BeforeEach
    void setUp() throws IOException {
        properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(dir.resolve("data.json").toString());
        properties.getDatasource().setJsonPath(dir.resolve("datasource.json").toString());

        todayStart = Instant.parse("2026-08-19T22:00:00Z").toEpochMilli();

        archive = new LiveSessionArchive(properties);
        snapshots = new StreamerSnapshotArchive(properties);
        details = new LiveDetailArchive(properties);
        redrawer = null;
        redrawnFrom.clear();

        liveDataService = mock(LiveDataService.class);
        when(liveDataService.getLiveStatus(any(), any())).thenReturn(Optional.of(false));
        when(liveDataService.getLiveStartTime(any(), any())).thenReturn(Optional.empty());

        dataSource = mock(AbstractDataSource.class);
        when(dataSource.getAllUsers()).thenReturn(List.of());

        writeDatasource();
        controller = controller();
    }

    /**
     * 三位主播：1001 在播（配了通道）、1002 只采集不推送（通道在但通知全关）、1003 已停用
     */
    private void writeDatasource() throws IOException {
        Files.writeString(Path.of(properties.getDatasource().getJsonPath()), """
                [
                  {"uid": 1001, "platform": "bilibili", "enabled": true,
                   "targets": [{"platform":"qq-onebot","type":1,"num":30003,
                                "messages":[{"handler":"LiveOn","enabled":true}]}]},
                  {"uid": 1002, "platform": "bilibili", "enabled": true,
                   "targets": [{"platform":"qq-onebot","type":1,"num":30003,
                                "messages":[{"handler":"LiveOn","enabled":false}]}]},
                  {"uid": 1003, "platform": "bilibili", "enabled": false, "targets": []}
                ]
                """, StandardCharsets.UTF_8);
    }

    private StreamerController controller() {
        return controller(Clock.fixed(Instant.parse("2026-08-20T04:00:00Z"), ZoneId.of("UTC")));
    }

    @SuppressWarnings("unchecked")
    private StreamerController controller(Clock clock) {
        ObjectProvider<LiveMetricCatalog> catalogs = mock(ObjectProvider.class);
        when(catalogs.orderedStream()).thenAnswer(invocation -> java.util.stream.Stream.of(catalog()));

        ObjectProvider<LiveReportRedrawer> redrawers = mock(ObjectProvider.class);
        when(redrawers.orderedStream()).thenAnswer(invocation ->
                redrawer == null ? java.util.stream.Stream.empty() : java.util.stream.Stream.of(redrawer));

        return new StreamerController(dataSource, new StreamerDirectory(properties), liveDataService,
                archive, snapshots, details, catalogs, redrawers, clock);
    }

    /**
     * 装了重绘实现的控制器：没装时点开过期场次只能是 404，装了才走得到重画那一支
     */
    private void installRedrawer(byte[] redrawn) {
        redrawer = new LiveReportRedrawer() {
            @Override
            public String platform() {
                return "bilibili";
            }

            @Override
            public Optional<byte[]> redraw(LiveDetail detail) {
                redrawnFrom.add(detail);
                return Optional.ofNullable(redrawn);
            }
        };
        controller = controller();
    }

    /**
     * 夹具目录：一项场次指标，加三项快照指标
     * <p>
     * 快照那三项的键写成字面量而不是引 {@code BilibiliStreamerMetric}——控制台模块只依赖核心，
     * 引不到哔哩哔哩插件。<b>它们与常量同不同值不由这一格保证</b>，那一格在
     * {@code BilibiliLiveMetricCatalogTest} 里，那边两侧都看得见。
     * 这里量的是另一件事：控制台把目录里的快照说明原样交给界面，一项不漏也不改名。
     */
    private LiveMetricCatalog catalog() {
        return new LiveMetricCatalog() {
            @Override
            public String platform() {
                return "bilibili";
            }

            @Override
            public List<Metric> metrics() {
                return List.of(Metric.count("danmu_count", "弹幕", "条"));
            }

            @Override
            public List<Metric> snapshotMetrics() {
                return List.of(Metric.count("fans", "粉丝", "人"),
                        Metric.count("fans_medal", "粉丝团", "人"),
                        Metric.count("guard", "大航海", "人"));
            }
        };
    }

    // ---------------------------------------------------------------- 列表

    @Test
    @DisplayName("有无历史场次都提供插件的本场中文名录，统计仍用可累加表")
    @SuppressWarnings("unchecked")
    void detailProvidesLiveCatalogWithoutChangingStatistics() throws IOException {
        var catalog = new BilibiliLiveMetricCatalog();
        ObjectProvider<LiveMetricCatalog> catalogs = mock(ObjectProvider.class);
        when(catalogs.orderedStream()).thenAnswer(i -> java.util.stream.Stream.of(catalog));
        ObjectProvider<LiveReportRedrawer> redrawers = mock(ObjectProvider.class);
        var controller = new StreamerController(dataSource, new StreamerDirectory(properties), liveDataService,
                archive, snapshots, details, catalogs, redrawers);
        when(liveDataService.getLiveStatus("bilibili", 1001L)).thenReturn(Optional.of(true));

        for (boolean archived : List.of(false, true)) {
            if (archived) {
                archive.append(new LiveSession("bilibili", 1001L, "sample", 2L, 1_760_000_000_000L,
                        1_760_003_600_000L, 3600, Map.of(), Map.of(), LiveEndReason.NORMAL, List.of()));
            }
            var detail = controller.streamer("bilibili", 1001L, "week", 1, 0).getBody();
            assertNotNull(detail);
            assertTrue(detail.getBooleanValue("living"));
            assertNotNull(detail.getJSONArray("liveMetrics"), "正在直播卡必须取得插件的本场指标名录");
            assertEquals(LiveAnalyticsJson.describe(catalog.liveMetrics()), detail.getJSONArray("liveMetrics"));
            var periodMetrics = LiveAnalyticsJson.describe(archived ? catalog.metrics() : List.of());
            assertEquals(periodMetrics, detail.getJSONObject("sessions").getJSONArray("metrics"));
            assertEquals(periodMetrics, detail.getJSONObject("trend").getJSONArray("metrics"));
        }
    }

    @Test
    @DisplayName("三位夹具主播的状态各得其一，字段是同一组闭集")
    void eachStreamerGetsItsOwnStatus() {
        // 1001 在播；1003 虽然直播状态也是 true，但他停用了，那是上次留下的陈值
        when(dataSource.getAllUsers()).thenReturn(List.of(user(1001L, "主播甲"), user(1002L, "主播乙")));
        when(liveDataService.getLiveStatus("bilibili", 1001L)).thenReturn(Optional.of(true));
        when(liveDataService.getLiveStatus("bilibili", 1003L)).thenReturn(Optional.of(true));
        when(liveDataService.getLiveStartTime("bilibili", 1001L)).thenReturn(Optional.of(todayStart));

        JSONArray items = controller.streamers().getJSONArray("streamers");

        assertEquals(3, items.size(), "停用的那位也要在名单里, 否则「停用」看起来就成了「删除」");
        assertEquals("LIVE", items.getJSONObject(0).getString("status"));
        assertEquals("在播", items.getJSONObject(0).getString("statusText"));
        assertEquals(todayStart, items.getJSONObject(0).getLongValue("since"));

        assertEquals("COLLECT_ONLY", items.getJSONObject(1).getString("status"));
        assertEquals("只采集不推送", items.getJSONObject(1).getString("statusText"));

        assertEquals("DISABLED", items.getJSONObject(2).getString("status"));
        assertFalse(items.getJSONObject(2).getBooleanValue("living"),
                "停用之后不再采集, 那个 true 是上次留下的陈值");
        assertNull(items.getJSONObject(2).get("since"));
    }

    @Test
    @DisplayName("算出状态的那三个事实一并给出，不只给结论")
    void statusCarriesTheFactsBehindIt() {
        when(dataSource.getAllUsers()).thenReturn(List.of(user(1001L, "主播甲")));
        when(liveDataService.getLiveStatus("bilibili", 1001L)).thenReturn(Optional.of(true));

        JSONObject first = controller.streamers().getJSONArray("streamers").getJSONObject(0);

        assertTrue(first.getBooleanValue("enabled"));
        assertTrue(first.getBooleanValue("pushing"));
        assertTrue(first.getBooleanValue("living"), "「没配通道」与「正在播」可以同时成立, 界面一行显示不下两个结论");
    }

    @Test
    @DisplayName("状态闭集随结果一起下发，界面不必自己抄一张会漏项的表")
    void exposesStatusCatalog() {
        JSONArray statuses = controller.streamers().getJSONArray("statuses");

        assertEquals(StreamerController.Status.values().length, statuses.size());
        assertEquals("LIVE", statuses.getJSONObject(0).getString("name"));
        assertEquals("在播", statuses.getJSONObject(0).getString("text"));
    }

    @Test
    @DisplayName("停用的主播不在内存里，昵称退回最近一场归档，不显示成一串 uid")
    void unameFallsBackToTheArchive() {
        archive.append(session(1003L, "夜航Yeh", todayStart - DAY, 3600));

        JSONObject disabled = controller.streamers().getJSONArray("streamers").getJSONObject(2);

        assertEquals("夜航Yeh", disabled.getString("uname"), "只显示一串 uid 的话, 使用者认不出那是谁");
        assertNull(disabled.getString("face"), "头像补全过的那份只在内存里, 没有就是没有, 不编一个");
    }

    @Test
    @DisplayName("凌晨列表把昨晚与凌晨场次合到今天，六点后今天换日且七天不漏场")
    void earlyMorningSeriesAndWindowUseStatisticsDay() {
        archive.append(session(1001L, "主播甲", Instant.parse("2026-08-09T15:00:00Z").toEpochMilli(), 1200));
        archive.append(session(1001L, "主播甲", Instant.parse("2026-08-09T17:00:00Z").toEpochMilli(), 1800));
        archive.append(session(1001L, "主播甲", Instant.parse("2026-08-03T12:00:00Z").toEpochMilli(), 600));
        JSONObject before = controller(Clock.fixed(Instant.parse("2026-08-09T21:00:00Z"), ZoneId.of("UTC")))
                .streamers().getJSONArray("streamers").getJSONObject(0);
        JSONObject after = controller(Clock.fixed(Instant.parse("2026-08-09T23:00:00Z"), ZoneId.of("UTC")))
                .streamers().getJSONArray("streamers").getJSONObject(0);
        assertAll(
                () -> assertEquals("2026-08-09", before.getJSONArray("series").getJSONObject(6).getString("date")),
                () -> assertEquals(2, before.getJSONArray("series").getJSONObject(6).getIntValue("sessions")),
                () -> assertEquals(3, before.getJSONObject("summary").getIntValue("sessions")),
                () -> assertEquals(3600, before.getJSONObject("summary").getLongValue("durationSeconds")),
                () -> assertEquals("2026-08-10", after.getJSONArray("series").getJSONObject(6).getString("date")),
                () -> assertEquals(0, after.getJSONArray("series").getJSONObject(6).getIntValue("sessions")),
                () -> assertEquals(2, after.getJSONArray("series").getJSONObject(5).getIntValue("sessions")),
                () -> assertEquals(2, after.getJSONObject("summary").getIntValue("sessions")));
    }

    @Test
    @DisplayName("七天折线恰好 7 点，没播的那天是 0 而不是跳过")
    void sevenDaySeriesFillsEmptyDays() {
        archive.append(session(1001L, "主播甲", todayStart + 3600_000L, 1800));
        archive.append(session(1001L, "主播甲", todayStart - 2 * DAY + 3600_000L, 600));

        JSONArray series = controller.streamers().getJSONArray("streamers").getJSONObject(0)
                .getJSONArray("series");

        assertEquals(7, series.size());
        LocalDate today = LocalDate.of(2026, 8, 20);
        assertEquals(today.minusDays(6).toString(), series.getJSONObject(0).getString("date"));
        assertEquals(today.toString(), series.getJSONObject(6).getString("date"));

        assertEquals(1, series.getJSONObject(6).getIntValue("sessions"));
        assertEquals(1800, series.getJSONObject(6).getLongValue("durationSeconds"));
        assertEquals(1, series.getJSONObject(4).getIntValue("sessions"));
        assertEquals(0, series.getJSONObject(5).getIntValue("sessions"),
                "跳过没播的那天会让折线看起来比实际连贯, 而「哪几天没播」正是要看的东西");
        assertEquals(0, series.getJSONObject(5).getLongValue("durationSeconds"));
    }

    @Test
    @DisplayName("七天汇总只数窗口内的，但「最近一场」不受窗口限制")
    void summaryCountsTheWindowButLastStartDoesNot() {
        archive.append(session(1001L, "主播甲", todayStart - 30 * DAY, 7200));
        archive.append(session(1001L, "主播甲", todayStart - DAY, 600));

        JSONObject summary = controller.streamers().getJSONArray("streamers").getJSONObject(0)
                .getJSONObject("summary");

        assertEquals(7, summary.getIntValue("days"));
        assertEquals(1, summary.getIntValue("sessions"));
        assertEquals(600, summary.getLongValue("durationSeconds"));
        assertEquals(todayStart - DAY, summary.getLongValue("lastStart"));
    }

    @Test
    @DisplayName("一场没播过的主播，七天折线仍是 7 个 0，最近一场为空")
    void neverPlayedStillGetsSevenPoints() {
        JSONObject first = controller.streamers().getJSONArray("streamers").getJSONObject(0);

        assertEquals(7, first.getJSONArray("series").size());
        assertEquals(0, first.getJSONObject("summary").getIntValue("sessions"));
        assertNull(first.getJSONObject("summary").get("lastStart"));
    }

    @Test
    @DisplayName("归档里有、配置里没有的主播点名报出来，不是报个数")
    void namesTheStreamersOutsideTheConfig() {
        archive.append(session(9009L, "已删掉的主播", todayStart - DAY, 100));

        JSONArray outside = controller.streamers().getJSONArray("notConfigured");

        assertEquals(1, outside.size(), "从配置里删掉之后, 他过去的场次仍在归档里, 运营分析那页照样列得出来");
        assertEquals(9009L, outside.getJSONObject(0).getLongValue("uid"));
        assertEquals("已删掉的主播", outside.getJSONObject(0).getString("uname"));
        assertEquals(1, outside.getJSONObject(0).getIntValue("sessions"));
        assertEquals(3, controller.streamers().getJSONArray("streamers").size(), "他不混进在册名单里");
    }

    @Test
    @DisplayName("配置文件读不到时，名单退回内存里加载着的那批，不是空表")
    void rosterFallsBackToTheLoadedUsers() throws IOException {
        // 换一种数据源实现（或配置文件被挪走）时，文件是空的，
        // 而机器人明明正监听着这几位——主播页一行都没有才是真的看不出问题
        Files.delete(Path.of(properties.getDatasource().getJsonPath()));
        PushUser pushing = user(2001L, "内存甲");
        pushing.getTargets().add(target(true));
        when(dataSource.getAllUsers()).thenReturn(List.of(pushing, user(2002L, "内存乙")));

        JSONArray items = controller.streamers().getJSONArray("streamers");

        assertEquals(2, items.size());
        assertEquals("OFFLINE", items.getJSONObject(0).getString("status"));
        assertEquals("COLLECT_ONLY", items.getJSONObject(1).getString("status"),
                "内存里那位没有任何一条推送消息, 同样是「只采集不推送」");
    }

    @Test
    @DisplayName("配置文件与内存都有同一位时只出现一次，以配置文件那一份为准")
    void rosterDoesNotDuplicate() {
        when(dataSource.getAllUsers()).thenReturn(List.of(user(1001L, "主播甲"), user(1002L, "主播乙")));

        JSONArray items = controller.streamers().getJSONArray("streamers");

        assertEquals(3, items.size(), "并两处名单不该把同一位数两遍");
    }

    // 当前直播的数据不能等下播后才看得到，也不能拿上一场的数冒充。
    private JSONObject live(Long uid, String series) throws Exception {
        var request = get("/config/api/streamers/bilibili/" + uid + "/live");
        if (series != null) request.param("series", series);
        var response = MockMvcBuilders.standaloneSetup(controller).build().perform(request)
                .andExpect(status().isOk()).andReturn().getResponse();
        return JSONObject.parseObject(response.getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("在播时概况能读到本场指标与开播时刻")
    void liveReturnsCurrentMetrics() throws Exception {
        when(liveDataService.getLiveStatus("bilibili", 1001L)).thenReturn(Optional.of(true));
        when(liveDataService.getLiveStartTime("bilibili", 1001L)).thenReturn(Optional.of(todayStart));
        when(liveDataService.getLiveMetrics("bilibili", 1001L)).thenReturn(Map.of("danmu_count", 123.0));
        when(liveDataService.getLiveSeriesMetrics("bilibili", 1001L)).thenReturn(Set.of());
        long before = System.currentTimeMillis();
        JSONObject result = live(1001L, null);
        assertTrue(result.getBooleanValue("living"));
        assertEquals(todayStart, result.getLongValue("since"));
        assertEquals(123.0, result.getJSONObject("metrics").getDoubleValue("danmu_count"));
        assertTrue(result.getLongValue("checkedAt") >= before);
        assertTrue(result.getLongValue("checkedAt") <= System.currentTimeMillis());
        assertNull(result.get("dataAt"));
        assertFalse(result.containsKey("series"));
    }

    @Test
    @DisplayName("未开播或停用时不拿上一场的指标和开播时刻冒充")
    void offlineDoesNotReturnPreviousSession() throws Exception {
        for (long uid : List.of(1001L, 1003L)) {
            when(liveDataService.getLiveStatus("bilibili", uid)).thenReturn(Optional.of(uid == 1003L));
            when(liveDataService.getLiveStartTime("bilibili", uid)).thenReturn(Optional.of(todayStart));
            when(liveDataService.getLiveMetrics("bilibili", uid)).thenReturn(Map.of("danmu_count", 999.0));
            when(liveDataService.getLiveSeriesMetrics("bilibili", uid)).thenReturn(Set.of("online_count"));
            when(liveDataService.getLiveSeries("bilibili", uid, "online_count"))
                    .thenReturn(Map.of(todayStart, 500.0));
            JSONObject result = live(uid, "online_count");
            assertFalse(result.getBooleanValue("living"));
            assertNull(result.get("since"));
            assertTrue(result.getJSONObject("metrics").isEmpty());
            assertNull(result.get("dataAt"));
            assertTrue(result.getJSONObject("series").isEmpty());
            verify(liveDataService, never()).getLiveMetrics("bilibili", uid);
            verify(liveDataService, never()).getLiveSeriesMetrics("bilibili", uid);
        }
    }

    @Test
    @DisplayName("分钟序列只给认得的名字并按时间排序，更新时间取全部序列的最新点")
    void liveSeriesFiltersNamesAndSeparatesDataTime() throws Exception {
        when(liveDataService.getLiveStatus("bilibili", 1002L)).thenReturn(Optional.of(true));
        when(liveDataService.getLiveMetrics("bilibili", 1002L)).thenReturn(Map.of());
        when(liveDataService.getLiveSeriesMetrics("bilibili", 1002L))
                .thenReturn(Set.of("online_count", "danmu_count", "empty"));
        when(liveDataService.getLiveSeries("bilibili", 1002L, "online_count"))
                .thenReturn(Map.of(todayStart + 60_000, 30.0, todayStart, 40.0));
        when(liveDataService.getLiveSeries("bilibili", 1002L, "danmu_count"))
                .thenReturn(Map.of(todayStart + 120_000, 7.0));
        when(liveDataService.getLiveSeries("bilibili", 1002L, "empty")).thenReturn(Map.of());
        JSONObject result = live(1002L, " online_count,unknown,empty,online_count ");
        assertTrue(result.getBooleanValue("living"), "只采集不推送的主播也能看本场");
        assertEquals(Set.of("online_count", "empty"), result.getJSONObject("series").keySet());
        assertEquals("[[" + todayStart + ",40.0],[" + (todayStart + 60_000) + ",30.0]]",
                result.getJSONObject("series").getJSONArray("online_count").toJSONString());
        assertTrue(result.getJSONObject("series").getJSONArray("empty").isEmpty());
        verify(liveDataService, never()).getLiveSeries("bilibili", 1002L, "unknown");
        assertEquals(todayStart + 120_000, result.getLongValue("dataAt"));
        assertEquals(todayStart + 120_000, live(1002L, null).getLongValue("dataAt"));
        assertFalse(live(1002L, null).containsKey("series"));
    }

    @Test
    @DisplayName("直播接口对不存在的主播与详情给同一句提示，归档里的主播仍能访问")
    void liveMissingStreamerMatchesDetail() throws Exception {
        var response = MockMvcBuilders.standaloneSetup(controller).build()
                .perform(get("/config/api/streamers/bilibili/9009/live"))
                .andExpect(status().isNotFound()).andReturn().getResponse();
        JSONObject missing = JSONObject.parseObject(response.getContentAsString(StandardCharsets.UTF_8));
        assertEquals(controller.streamer("bilibili", 9009L, "week", 1, 0).getBody(), missing);
        archive.append(session(9009L, "已删掉的主播", todayStart - DAY, 100));
        assertFalse(live(9009L, null).getBooleanValue("living"));
    }

    // ---------------------------------------------------------------- 详情

    /**
     * 同一批场次，运营分析页和主播详情页列出的指标或桶字段对不上
     */
    @Test
    @DisplayName("同一批场次，运营分析页和主播详情页列出的指标或桶字段对不上")
    @SuppressWarnings("unchecked")
    void analyticsAndStreamerDetailShareMetricDescriptionsAndBuckets() {
        LiveMetricCatalog catalog = new LiveMetricCatalog() {
            @Override
            public String platform() {
                return "bilibili";
            }

            @Override
            public List<Metric> metrics() {
                return List.of(Metric.count("danmu_count", "弹幕", "条"),
                        Metric.money("gift_value", "礼物"));
            }
        };
        ObjectProvider<LiveMetricCatalog> catalogs = mock(ObjectProvider.class);
        when(catalogs.orderedStream()).thenAnswer(invocation -> java.util.stream.Stream.of(catalog, catalog()));
        ObjectProvider<LiveReportRedrawer> redrawers = mock(ObjectProvider.class);
        when(redrawers.orderedStream()).thenAnswer(invocation -> java.util.stream.Stream.empty());
        AnalyticsController analytics = new AnalyticsController(archive, catalogs);
        StreamerController streamers = new StreamerController(dataSource, new StreamerDirectory(properties),
                liveDataService, archive, snapshots, details, catalogs, redrawers);

        for (int daysAgo : List.of(40, 1)) {
            long start = todayStart - daysAgo * DAY;
            archive.append(new LiveSession("bilibili", 1001L, "主播甲", 10010L,
                    start, start + 3600_000L, 3600,
                    Map.of("danmu_count", 106.0, "gift_value", 2.5), Map.of("danmu", 3)));
        }
        archive.append(session(1002L, "主播乙", todayStart - DAY, 1800));

        for (String period : List.of("week", "month")) {
            JSONObject analysis = analytics.analytics(period, 1001L, 0);
            ResponseEntity<JSONObject> response = streamers.streamer("bilibili", 1001L, period, 1, 0);
            assertEquals(200, response.getStatusCode().value());
            JSONObject detail = response.getBody();
            assertNotNull(detail);
            JSONObject trend = detail.getJSONObject("trend");
            JSONArray metrics = analysis.getJSONArray("metrics");
            assertEquals(2, metrics.size());
            assertEquals(Set.of("key", "name", "unit", "money"), metrics.getJSONObject(0).keySet());
            assertEquals(List.of("danmu_count", "gift_value"),
                    metrics.stream().map(one -> ((JSONObject) one).getString("key")).toList());
            assertTrue(metrics.getJSONObject(1).getBooleanValue("money"));
            assertEquals(metrics, trend.getJSONArray("metrics"), "两页的指标描述应逐项相同");
            assertEquals(metrics, detail.getJSONObject("sessions").getJSONArray("metrics"));
            assertEquals(analysis.getJSONArray("buckets"), trend.getJSONArray("buckets"),
                    "两页的桶应包含相同字段与数值");
            JSONArray buckets = trend.getJSONArray("buckets");
            assertTrue(buckets.size() >= 2);
            for (int i = 0; i < buckets.size(); i++) {
                assertEquals(Set.of("label", "start", "end", "sessions", "durationSeconds", "metrics", "userTimes"),
                        buckets.getJSONObject(i).keySet());
            }
            JSONObject latest = buckets.getJSONObject(buckets.size() - 1);
            assertEquals(1, latest.getIntValue("sessions"));
            assertEquals(3600, latest.getLongValue("durationSeconds"));
            assertEquals(2.5, latest.getJSONObject("metrics").getDoubleValue("gift_value"));
            assertEquals(3, latest.getJSONObject("userTimes").getLongValue("danmu"));
        }
    }

    @Test
    @DisplayName("详情三段都是实值：概况、场次、趋势")
    void detailHasAllThreeSections() {
        archive.append(session(1001L, "主播甲", todayStart - 8 * DAY, 3600));
        archive.append(session(1001L, "主播甲", todayStart - DAY, 1800));
        snapshots.append(new StreamerSnapshot("bilibili", 1001L, "主播甲", todayStart - 3600_000L,
                Map.of("fans", 12345.0)));

        JSONObject result = detail(1001L);

        JSONObject overview = result.getJSONObject("overview");
        assertEquals(2, overview.getIntValue("sessions"));
        assertEquals(5400, overview.getLongValue("durationSeconds"));
        assertEquals(2700, overview.getLongValue("averageDurationSeconds"));
        assertEquals(todayStart - 8 * DAY, overview.getLongValue("firstStart"));
        assertEquals(todayStart - DAY, overview.getLongValue("lastStart"));
        assertEquals(12345.0, overview.getJSONObject("snapshot").getJSONObject("metrics").getDoubleValue("fans"),
                "粉丝数原样在快照里, 核心不替各平台规定键名");
        assertEquals(todayStart - 3600_000L, overview.getJSONObject("snapshot").getLongValue("at"));

        JSONObject sessions = result.getJSONObject("sessions");
        assertEquals(2, sessions.getIntValue("total"));
        assertEquals(todayStart - DAY, sessions.getJSONArray("items").getJSONObject(0).getLongValue("startTime"),
                "最近的一场排在前面");

        JSONObject trend = result.getJSONObject("trend");
        assertEquals("week", trend.getString("period"));
        assertTrue(trend.getBooleanValue("metricsKnown"));
        assertTrue(trend.getJSONArray("buckets").size() >= 2, "两场分处两周, 中间的空周期也该出现");
    }

    @Test
    @DisplayName("一场都没有时概况给 null 而不是 0：「场均 0 分钟」读起来像每场都秒退")
    void emptyOverviewDoesNotSayZero() {
        JSONObject overview = detail(1001L).getJSONObject("overview");

        assertEquals(0, overview.getIntValue("sessions"));
        assertNull(overview.get("averageDurationSeconds"));
        assertNull(overview.get("snapshot"), "从来没采到过时给 null, 空对象在界面上会渲成「粉丝 0」");
    }

    @Test
    @DisplayName("快照指标的人话名随概况一起下发，界面不必自己抄一张会漏项的表")
    void overviewCarriesSnapshotMetricNames() {
        snapshots.append(new StreamerSnapshot("bilibili", 1001L, "主播甲", todayStart - 3600_000L,
                Map.of("fans", 12345.0)));

        JSONArray metrics = detail(1001L).getJSONObject("overview").getJSONArray("snapshotMetrics");

        assertEquals(3, metrics.size(), "目录里几项就给几项");
        assertEquals(List.of("fans", "fans_medal", "guard"),
                metrics.stream().map(one -> ((JSONObject) one).getString("key")).toList(),
                "顺序即界面展示顺序, 不许在路上被重排");
        assertEquals(List.of("粉丝", "粉丝团", "大航海"),
                metrics.stream().map(one -> ((JSONObject) one).getString("name")).toList());
        assertEquals("人", metrics.getJSONObject(0).getString("unit"));
        // 快照采到的键与目录里说得出名字的那几项是两码事：采到了目录没说的一项时，
        // 界面要原样把裸键显示出来。因此这一栏照目录给全, 不按本次采样过滤
        assertEquals(1, detail(1001L).getJSONObject("overview")
                .getJSONObject("snapshot").getJSONObject("metrics").size());
    }

    @Test
    @DisplayName("场次分页：页码越界夹回最后一页，每页条数有上限")
    void sessionPagingClampsOutOfRange() {
        for (int i = 0; i < 5; i++) {
            archive.append(session(1001L, "主播甲", todayStart - i * DAY, 60L * (i + 1)));
        }

        JSONObject page1 = detail(1001L, "week", 1, 2).getJSONObject("sessions");
        assertEquals(5, page1.getIntValue("total"));
        assertEquals(3, page1.getIntValue("pages"));
        assertEquals(2, page1.getJSONArray("items").size());

        JSONObject page3 = detail(1001L, "week", 3, 2).getJSONObject("sessions");
        assertEquals(1, page3.getJSONArray("items").size(), "最后一页只有一条");

        JSONObject beyond = detail(1001L, "week", 99, 2).getJSONObject("sessions");
        assertEquals(3, beyond.getIntValue("page"), "越界夹回最后一页, 回空表会与「这一页恰好没场次」分不开");
        assertEquals(1, beyond.getJSONArray("items").size());

        JSONObject zero = detail(1001L, "week", 0, 0).getJSONObject("sessions");
        assertEquals(1, zero.getIntValue("page"));
        assertEquals(20, zero.getIntValue("size"), "没传每页条数时用默认值");
    }

    @Test
    @DisplayName("场次行带着缺口两项与结束原因，且两项缺口分开给不相加")
    void sessionRowsCarryGapsSeparately() {
        archive.append(new LiveSession("bilibili", 1001L, "主播甲", 20002L,
                todayStart - DAY, todayStart - DAY + 3600_000L, 3600,
                Map.of("danmu_count", 106.0), Map.of(), LiveEndReason.ROOM_LOCK,
                List.of(new RoomInfoSnapshot(todayStart - DAY, "标题", "分区")), 120));

        JSONObject item = detail(1001L).getJSONObject("sessions").getJSONArray("items").getJSONObject(0);

        assertEquals(120, item.getLongValue("maintenanceGapSeconds"));
        assertEquals(0, item.getLongValue("roomOutageSeconds"));
        assertEquals("ROOM_LOCK", item.getString("endReason"));
        assertTrue(item.getBooleanValue("interrupted"));
        assertEquals(106.0, item.getJSONObject("metrics").getDoubleValue("danmu_count"));
        assertFalse(item.getBooleanValue("hasUserSets"), "老记录没有名单, 空不等于零观众");
    }

    @Test
    @DisplayName("趋势按月看时口径跟着换")
    void trendFollowsThePeriod() {
        archive.append(session(1001L, "主播甲", todayStart - 40 * DAY, 3600));
        archive.append(session(1001L, "主播甲", todayStart - DAY, 3600));

        assertEquals("month", detail(1001L, "month", 1, 0).getJSONObject("trend").getString("period"));
        assertEquals("week", detail(1001L, "什么周期", 1, 0).getJSONObject("trend").getString("period"),
                "认不出的周期名退回按周, 与运营分析同一条口径");
    }

    @Test
    @DisplayName("既不在配置里也没有归档过的主播回 404 加一句人话")
    void unknownStreamerIs404() {
        ResponseEntity<JSONObject> response = controller.streamer("bilibili", 8888L, "week", 1, 0);

        assertEquals(404, response.getStatusCode().value());
        assertFalse(response.getBody().getBooleanValue("success"));
        assertTrue(response.getBody().getString("message").contains("没有该主播的记录"),
                "回一份空壳会让「uid 打错一位」看起来像「这位主播还没播过」");
        assertFalse(response.getBody().getString("message").contains("他"),
                "回话不用「他」指主播: " + response.getBody().getString("message"));
    }

    @Test
    @DisplayName("从配置里删掉但有归档的主播，详情照样打得开，且标明不在册")
    void removedStreamerStillHasDetail() {
        archive.append(session(9009L, "已删掉的主播", todayStart - DAY, 100));

        JSONObject result = detail(9009L);

        assertTrue(result.getBooleanValue("success"));
        assertFalse(result.getBooleanValue("configured"), "历史数据不会因为不再监听就失去意义");
        assertEquals(1, result.getJSONObject("overview").getIntValue("sessions"));
    }

    // ---------------------------------------------------------------- 场次报告

    @Test
    @DisplayName("有明细即现画，回 200 与 PNG")
    void reportReturnsPng() {
        byte[] png = "一张报告图".getBytes(StandardCharsets.UTF_8);
        installRedrawer(png);
        details.store(detail(1001L, todayStart));

        ResponseEntity<?> response = controller.report("bilibili", 1001L, todayStart);

        assertEquals(200, response.getStatusCode().value());
        assertEquals(MediaType.IMAGE_PNG, response.getHeaders().getContentType());
        assertArrayEquals(png, (byte[]) response.getBody());
    }

    @Test
    @DisplayName("④ 既没缓存也没明细时回 404 加一句人话，不是 500 也不是一张空图")
    void reportMissingIs404() {
        ResponseEntity<?> response = controller.report("bilibili", 1001L, todayStart);

        assertEquals(404, response.getStatusCode().value());
        assertEquals(MediaType.APPLICATION_JSON, response.getHeaders().getContentType());
        String message = ((JSONObject) response.getBody()).getString("message");
        assertTrue(message.contains("没有报告图") && message.contains("明细"),
                "这一句要同时交代两件事：图没有, 而且重画不出来——只说图没有的话, "
                        + "使用者会以为等一会儿就好了");
    }

    @Test
    @DisplayName("③ 缓存过期了但明细还在：从明细重画，仍回 200 PNG")
    void reportIsRedrawnFromDetail() {
        byte[] redrawn = "重画出来的图".getBytes(StandardCharsets.UTF_8);
        installRedrawer(redrawn);
        details.store(detail(1001L, todayStart));

        ResponseEntity<?> response = controller.report("bilibili", 1001L, todayStart);

        assertEquals(200, response.getStatusCode().value());
        assertEquals(MediaType.IMAGE_PNG, response.getHeaders().getContentType());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertArrayEquals(redrawn, (byte[]) response.getBody());
        assertEquals(1, redrawnFrom.size());
        assertEquals(todayStart, redrawnFrom.get(0).startTime(),
                "喂给重画的必须是这一场的明细, 喂错一场的话画出来的图仍然像模像样");
    }

    @Test
    @DisplayName("④ 有明细但这台机器没装那个平台的插件：照样 404，不是半张图")
    void noRedrawerStillIs404() {
        details.store(detail(1001L, todayStart));

        ResponseEntity<?> response = controller.report("bilibili", 1001L, todayStart);

        assertEquals(404, response.getStatusCode().value());
    }

    // ---------------------------------------------------------------- 人气峰

    @Test
    @DisplayName("⑤ 场次表列出峰值实值；本版之前的场次是「不知道」而不是 0")
    void sessionRowCarriesPeaks() {
        archive.append(new LiveSession("bilibili", 1001L, "主播甲", 10010L,
                todayStart - DAY, todayStart - DAY + 3600_000, 3600,
                Map.of("danmu_count", 106.0), Map.of(),
                LiveEndReason.NORMAL, List.of(), 0, Map.of(), 0,
                Map.of("watched_count", new SeriesPeak(todayStart - DAY + 42 * 60_000L, 8642))));
        archive.append(session(1001L, "主播甲", todayStart - 2 * DAY, 3600));

        JSONArray items = detail(1001L).getJSONObject("sessions").getJSONArray("items");

        JSONObject withPeaks = items.getJSONObject(0);
        JSONObject old = items.getJSONObject(1);
        assertTrue(withPeaks.getBooleanValue("hasPeaks"));
        assertEquals(8642.0, withPeaks.getJSONObject("peaks").getJSONObject("watched_count").getDoubleValue("value"));
        assertEquals(todayStart - DAY + 42 * 60_000L,
                withPeaks.getJSONObject("peaks").getJSONObject("watched_count").getLongValue("at"),
                "峰值旁边要有它出现的时刻, 否则「最高 8642」答不出「什么时候」");
        assertFalse(old.getBooleanValue("hasPeaks"),
                "本版之前的场次序列早就没了——界面该显示「—」, 显示 0 是一句假话");
        assertTrue(old.getJSONObject("peaks").isEmpty());
    }

    @Test
    @DisplayName("无明细时回 404，不是 500 也不是一张空图")
    void reportWithoutDetailIs404() {
        installRedrawer("不该画出来".getBytes(StandardCharsets.UTF_8));

        ResponseEntity<?> response = controller.report("bilibili", 1001L, todayStart);

        assertEquals(404, response.getStatusCode().value());
        assertEquals(MediaType.APPLICATION_JSON, response.getHeaders().getContentType());
        assertTrue(redrawnFrom.isEmpty(), "没有明细就不该去画");
    }

    // ---------------------------------------------------------------- 夹具

    private JSONObject detail(long uid) {
        return detail(uid, "week", 1, 0);
    }

    private JSONObject detail(long uid, String period, int page, int size) {
        ResponseEntity<JSONObject> response = controller.streamer("bilibili", uid, period, page, size);
        assertNotNull(response.getBody());
        return response.getBody();
    }

    private PushUser user(long uid, String uname) {
        PushUser pushUser = new PushUser();
        pushUser.setUid(uid);
        pushUser.setUname(uname);
        pushUser.setRoomId(uid * 10);
        pushUser.setFace("https://example.invalid/" + uid + ".jpg");
        pushUser.setPlatform("bilibili");
        pushUser.setEnabled(true);
        return pushUser;
    }

    private PushTarget target(boolean withMessage) {
        PushTarget pushTarget = new PushTarget();
        pushTarget.setPlatform("qq-onebot");
        pushTarget.setType(PushTargetType.GROUP);
        pushTarget.setNum(30003L);
        if (withMessage) {
            PushMessage message = new PushMessage();
            message.setHandler("LiveOn");
            pushTarget.getMessages().add(message);
        }
        return pushTarget;
    }

    private LiveSession session(long uid, String uname, long startTime, long durationSeconds) {
        return new LiveSession("bilibili", uid, uname, uid * 10, startTime,
                startTime + durationSeconds * 1000, durationSeconds,
                Map.of("danmu_count", 106.0), Map.of());
    }

    /**
     * 一份够用的明细：本组用例只关心「这一场有没有明细」与「喂给重画的是不是它」
     */
    private LiveDetail detail(long uid, long startTime) {
        return new LiveDetail(LiveDetail.VERSION, "bilibili", uid, "主播甲", uid * 10,
                startTime, startTime + 3600_000, 3600,
                Map.of("danmu_count", 106.0), Map.of(),
                Map.of("danmu_count", Map.of(startTime, 6.0)),
                Map.of(), Map.of("好听", 3), List.of(), List.of(), List.of(), Map.of(), List.of());
    }
}
