package org.frostnova.nova.bilibili.service;

import org.frostnova.nova.bilibili.event.live.BilibiliCaptainEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliCommanderEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliEmojiEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliGovernorEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliDanmuEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliEnterRoomEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliFollowEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliLikeEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliLikeUpdateEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliPaidGiftEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliOnlineRankCountUpdateEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliPkBattleEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliRandomGiftEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliWatchedUpdateEvent;
import org.frostnova.nova.bilibili.event.live.BilibiliSuperChatEvent;
import org.frostnova.nova.bilibili.enums.GuardOperateType;
import org.frostnova.nova.bilibili.model.BilibiliLiveMetric;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.model.GiftInfo;
import org.frostnova.nova.core.model.LiveStreamerInfo;
import org.frostnova.nova.core.model.UserScore;
import org.frostnova.nova.core.model.UserInfo;
import org.frostnova.nova.core.model.DanmuRecord;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.event.live.common.LiveOffEvent;
import org.frostnova.nova.core.listener.NovaDefaultLiveOffEventListener;
import org.frostnova.nova.core.model.LiveSession;
import org.frostnova.nova.core.service.live.LiveInterventionTracker;
import org.frostnova.nova.core.service.live.LiveRoomInfoHistory;
import org.frostnova.nova.core.service.live.LiveSessionArchive;
import org.frostnova.nova.core.service.live.LiveSessionDetailArchiver;
import org.frostnova.nova.core.service.live.LiveSessionRecovery;
import org.frostnova.nova.core.service.state.NovaStateStore;
import org.frostnova.nova.core.service.live.DefaultLiveDataService;
import org.frostnova.nova.core.service.live.LiveDetailArchive;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/**
 * 本场直播数据聚合器测试
 * <p>
 * 直接对接真实的数据服务实现（不落盘），逐类事件验证累计口径。
 */
@DisplayName("直播数据聚合器")
class BilibiliLiveStatsAggregatorTest {
    private static final String PLATFORM = "bilibili";

    private static final LiveStreamerInfo STREAMER = new LiveStreamerInfo(10001L, "主播甲", 20002L);

    /**
     * 按人计分的十张表，对着聚合器里每一处计分逐一列出
     * <p>
     * 弹幕表（弹幕、表情）、礼物表（付费礼物、盲盒）、盲盒表与盲盒盈亏表（盲盒）、醒目留言表
     * 与醒目留言条数表、流水表（礼物、盲盒、醒目留言、大航海）、大航海表（舰长、提督、总督）、
     * 进房表、点赞表
     */
    private static final List<String> USER_TABLES = List.of(
            BilibiliLiveMetric.DANMU_USERS,
            BilibiliLiveMetric.GIFT_USERS,
            BilibiliLiveMetric.BOX_USERS,
            BilibiliLiveMetric.BOX_PROFIT_USERS,
            BilibiliLiveMetric.SUPER_CHAT_USERS,
            BilibiliLiveMetric.SUPER_CHAT_USERS_COUNT,
            BilibiliLiveMetric.REVENUE_USERS,
            BilibiliLiveMetric.GUARD_USERS,
            BilibiliLiveMetric.ENTER_USERS,
            BilibiliLiveMetric.LIKE_USERS);

    /**
     * 弹幕原文要落盘，给它一个临时目录
     * <p>
     * 🔴 不给的话，{@code liveDataPath} 的默认值 {@code data.json} 没有父目录，
     * 明细会落到<b>进程的当前目录</b>——跑一次测试就在仓库里长出一个 {@code details/}。
     */
    @TempDir
    Path dir;

    private NovaCoreProperties properties;

    private DefaultLiveDataService liveDataService;

    private LiveDetailArchive details;

    private BilibiliLiveStatsAggregator aggregator;

    @BeforeEach
    void setUp() {
        properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(dir.resolve("data.json").toString());

        liveDataService = new DefaultLiveDataService(properties);
        details = new LiveDetailArchive(properties);
        aggregator = new BilibiliLiveStatsAggregator(liveDataService, details);
    }

    @Test
    @DisplayName("弹幕应累计条数与独立人数")
    void danmuCountsMessagesAndUsers() {
        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, user(1L), "你好", "你好"));
        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, user(2L), "晚上好", "晚上好"));
        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, user(1L), "又来了", "又来了"));

        assertEquals(3.0, metric(BilibiliLiveMetric.DANMU_COUNT));
        assertEquals(2, users(BilibiliLiveMetric.DANMU_USERS));
    }

    @Test
    @DisplayName("付费礼物应累计价值与送礼人数")
    void paidGiftCountsValueAndUsers() {
        aggregator.onPaidGift(new BilibiliPaidGiftEvent(STREAMER, user(1L), gift(5.2, 1), 5.2));
        aggregator.onPaidGift(new BilibiliPaidGiftEvent(STREAMER, user(2L), gift(2.4, 2), 4.8));

        assertEquals(10.0, metric(BilibiliLiveMetric.GIFT_VALUE));
        assertEquals(2, users(BilibiliLiveMetric.GIFT_USERS));
    }

    @Test
    @DisplayName("礼物计分表应记价值而非次数，供排行榜按金额排序")
    void giftScoreIsValueNotCount() {
        // 用户 1 送两次共 3 元，用户 2 送一次 10 元：按次数排是用户 1 在前，按价值排应是用户 2
        aggregator.onPaidGift(new BilibiliPaidGiftEvent(STREAMER, user(1L), gift(1.5, 1), 1.5));
        aggregator.onPaidGift(new BilibiliPaidGiftEvent(STREAMER, user(1L), gift(1.5, 1), 1.5));
        aggregator.onPaidGift(new BilibiliPaidGiftEvent(STREAMER, user(2L), gift(10.0, 1), 10.0));

        List<UserScore> ranking = liveDataService.getLiveUserRanking(PLATFORM, STREAMER.getUid(), BilibiliLiveMetric.GIFT_USERS, 10);

        assertEquals(2L, ranking.get(0).userUid(), "金额高者应排在前");
        assertEquals(10.0, ranking.get(0).score());
        assertEquals(3.0, ranking.get(1).score());
    }

    @Test
    @DisplayName("醒目留言应按用户计分，供 SC 排行榜使用")
    void superChatScoresUsers() {
        aggregator.onSuperChat(new BilibiliSuperChatEvent(STREAMER, user(1L), "加油", 30.0));
        aggregator.onSuperChat(new BilibiliSuperChatEvent(STREAMER, user(1L), "再来", 20.0));
        aggregator.onSuperChat(new BilibiliSuperChatEvent(STREAMER, user(2L), "好耶", 100.0));

        List<UserScore> ranking = liveDataService.getLiveUserRanking(PLATFORM, STREAMER.getUid(), BilibiliLiveMetric.SUPER_CHAT_USERS, 10);

        assertEquals(2, ranking.size());
        assertEquals(100.0, ranking.get(0).score());
        assertEquals(50.0, ranking.get(1).score());
    }

    @Test
    @DisplayName("盲盒应同时按个数与盈亏两个维度计分")
    void randomGiftScoresCountAndProfit() {
        // 亏 3.3
        aggregator.onRandomGift(new BilibiliRandomGiftEvent(STREAMER, user(1L), gift(9.9, 1), gift(6.6, 1), 9.9, 6.6));
        // 赚 5.0
        aggregator.onRandomGift(new BilibiliRandomGiftEvent(STREAMER, user(2L), gift(5.0, 1), gift(10.0, 1), 5.0, 10.0));

        assertEquals(1.0, liveDataService.getLiveUserMetric(PLATFORM, STREAMER.getUid(), BilibiliLiveMetric.BOX_USERS, 1L));
        assertEquals(-3.3, liveDataService.getLiveUserMetric(PLATFORM, STREAMER.getUid(), BilibiliLiveMetric.BOX_PROFIT_USERS, 1L), 0.0001);
        assertEquals(5.0, liveDataService.getLiveUserMetric(PLATFORM, STREAMER.getUid(), BilibiliLiveMetric.BOX_PROFIT_USERS, 2L), 0.0001);

        // 盈亏排行榜：赚的排在亏的前面
        List<UserScore> ranking = liveDataService.getLiveUserRanking(PLATFORM, STREAMER.getUid(), BilibiliLiveMetric.BOX_PROFIT_USERS, 10);
        assertEquals(2L, ranking.get(0).userUid());
    }

    @Test
    @DisplayName("三种大航海应汇入同一份用户计分表")
    void guardLevelsShareOneScoreTable() {
        aggregator.onCaptain(new BilibiliCaptainEvent(STREAMER, user(1L), 138.0, 1, "月"));
        aggregator.onCommander(new BilibiliCommanderEvent(STREAMER, user(1L), 1998.0, 1, "月"));
        aggregator.onGovernor(new BilibiliGovernorEvent(STREAMER, user(2L), 19998.0, 1, "月"));

        assertEquals(2.0, liveDataService.getLiveUserMetric(PLATFORM, STREAMER.getUid(), BilibiliLiveMetric.GUARD_USERS, 1L));
        assertEquals(2, users(BilibiliLiveMetric.GUARD_USERS));
    }

    @Test
    @DisplayName("弹幕计分表的得分即该用户的弹幕条数")
    void danmuScoreIsMessageCount() {
        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, user(1L), "一", "一"));
        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, user(1L), "二", "二"));
        aggregator.onEmoji(new BilibiliEmojiEvent(STREAMER, user(1L), null));

        assertEquals(3.0, liveDataService.getLiveUserMetric(PLATFORM, STREAMER.getUid(), BilibiliLiveMetric.DANMU_USERS, 1L));
    }

    @Test
    @DisplayName("盲盒应分别累计个数、盈亏与开出礼物的价值")
    void randomGiftCountsBoxAndProfit() {
        // 花 9.9 买盲盒，开出价值 6.6 的礼物：亏 3.3
        aggregator.onRandomGift(new BilibiliRandomGiftEvent(STREAMER, user(1L), gift(9.9, 1), gift(6.6, 1), 9.9, 6.6));

        assertEquals(1.0, metric(BilibiliLiveMetric.BOX_COUNT));
        assertEquals(-3.3, metric(BilibiliLiveMetric.BOX_PROFIT), 0.0001);
        assertEquals(6.6, metric(BilibiliLiveMetric.GIFT_VALUE));
        assertEquals(1, users(BilibiliLiveMetric.GIFT_USERS));
    }

    @Test
    @DisplayName("⚠️ 背包礼物必须上礼物榜：它实扣为零，但主播确实收到了")
    void bagGiftIsOnTheRankingNotOnlyInTheTotal() {
        // 2026-08-10 的实况：观众送出一份 80 元的背包礼物（抢红包白得的，实扣 0），
        // 礼物榜显示 ¥1.1、礼物总额 ¥86.6——同一份报告里同一件事两个数。
        // 这里把那一份礼物单独喂进去，榜与总额必须都是 80
        BilibiliPaidGiftEvent bagGift = new BilibiliPaidGiftEvent(STREAMER, user(1L), gift(80.0, 1), 80.0);
        bagGift.setCharged(0.0);

        aggregator.onPaidGift(bagGift);

        List<UserScore> ranking = liveDataService.getLiveUserRanking(PLATFORM, STREAMER.getUid(), BilibiliLiveMetric.GIFT_USERS, 10);

        // 旧口径下这个人并不是从计分表里消失（记 0 也会建条目，所以「N 人送出」一直是对的），
        // 而是得分为 0、排到榜尾——于是在只出前几名的榜上看不见，看见的也是 ¥0.00
        assertEquals(1, ranking.size());
        assertEquals(80.0, ranking.get(0).score(), 0.0001, "榜上记的是主播到手价值，不是 0");
        assertEquals(80.0, metric(BilibiliLiveMetric.GIFT_VALUE), 0.0001);
        assertEquals(0.0, metric(BilibiliLiveMetric.GIFT_PAID), 0.0001, "实扣仍然如实记 0，只是不再拿它排榜");
    }

    @Test
    @DisplayName("⚠️ 礼物榜逐行相加应当等于礼物总额")
    void giftRankingSumsToTheTotal() {
        // 一份普通礼物、一份背包礼物、一次盲盒：三种口径会打架的形状凑在一场里
        aggregator.onPaidGift(new BilibiliPaidGiftEvent(STREAMER, user(1L), gift(5.2, 1), 5.2));

        BilibiliPaidGiftEvent bagGift = new BilibiliPaidGiftEvent(STREAMER, user(2L), gift(80.0, 1), 80.0);
        bagGift.setCharged(0.0);
        aggregator.onPaidGift(bagGift);

        aggregator.onRandomGift(new BilibiliRandomGiftEvent(STREAMER, user(3L), gift(9.9, 1), gift(6.6, 1), 9.9, 6.6));

        List<UserScore> ranking = liveDataService.getLiveUserRanking(PLATFORM, STREAMER.getUid(), BilibiliLiveMetric.GIFT_USERS, 10);
        double sum = ranking.stream().mapToDouble(UserScore::score).sum();

        // 卡片与榜单能相加对上，是主播读得懂报告的前提；对不上的话，
        // 差额既可能是「有人没上榜」也可能是「榜只取了前几名」，读的人无从分辨
        assertEquals(metric(BilibiliLiveMetric.GIFT_VALUE), sum, 0.0001, "榜与总额必须同口径");
        assertEquals(91.8, sum, 0.0001);
    }

    @Test
    @DisplayName("盲盒「按运气排名」的顾虑由盲盒盈亏榜表达，不靠改礼物榜")
    void luckIsExpressedByTheBoxProfitRankingInstead() {
        // 甲花 100 元开盲盒，只开出价值 1 元的东西
        aggregator.onRandomGift(new BilibiliRandomGiftEvent(STREAMER, user(1L), gift(100.0, 1), gift(1.0, 1), 100.0, 1.0));
        // 乙花 10 元开盲盒，运气好开出 500 元
        aggregator.onRandomGift(new BilibiliRandomGiftEvent(STREAMER, user(2L), gift(10.0, 1), gift(500.0, 1), 10.0, 500.0));

        List<UserScore> gifts = liveDataService.getLiveUserRanking(PLATFORM, STREAMER.getUid(), BilibiliLiveMetric.GIFT_USERS, 10);
        assertEquals(2L, gifts.get(0).userUid(), "礼物榜按到手价值排，开出 500 的在前");
        assertEquals(500.0, gifts.get(0).score(), 0.0001);
        assertEquals(1.0, gifts.get(1).score(), 0.0001);

        // 「谁真的掏了钱」这件事没有丢，它在盲盒盈亏榜上：甲亏 99，乙赚 490
        List<UserScore> profit = liveDataService.getLiveUserRanking(PLATFORM, STREAMER.getUid(), BilibiliLiveMetric.BOX_PROFIT_USERS, 10);
        assertEquals(2L, profit.get(0).userUid());
        assertEquals(490.0, profit.get(0).score(), 0.0001);
        assertEquals(-99.0, profit.get(1).score(), 0.0001, "花 100 只开出 1 的那位，亏在这张榜上一眼可见");
    }

    @Test
    @DisplayName("盲盒的实扣与到手价值应各归各的口径")
    void randomGiftSplitsPaidAndValue() {
        // 花 9.9 买盲盒，开出价值 6.6 的礼物
        aggregator.onRandomGift(new BilibiliRandomGiftEvent(STREAMER, user(1L), gift(9.9, 1), gift(6.6, 1), 9.9, 6.6));

        assertEquals(6.6, metric(BilibiliLiveMetric.GIFT_VALUE), 0.0001, "到手价值是开出物的价值");
        assertEquals(9.9, metric(BilibiliLiveMetric.GIFT_PAID), 0.0001, "实扣是盲盒本身的价");
    }

    @Test
    @DisplayName("普通礼物的实扣与到手价值相等")
    void paidGiftHasSamePaidAndValue() {
        aggregator.onPaidGift(new BilibiliPaidGiftEvent(STREAMER, user(1L), gift(0.1, 1), 0.1));

        assertEquals(0.1, metric(BilibiliLiveMetric.GIFT_VALUE), 0.0001);
        assertEquals(0.1, metric(BilibiliLiveMetric.GIFT_PAID), 0.0001);
    }

    @Test
    @DisplayName("实扣取不到时应回退到到手价值，而不是当作没花钱")
    void missingPaidFallsBackToValue() {
        BilibiliPaidGiftEvent event = new BilibiliPaidGiftEvent(STREAMER, user(1L), gift(5.0, 1), 5.0);
        event.setCharged(null);

        aggregator.onPaidGift(event);

        assertEquals(5.0, metric(BilibiliLiveMetric.GIFT_PAID), 0.0001, "记成 0 会让营收凭空少一截");
    }

    @Test
    @DisplayName("事件带了实扣时以实扣为准——背包礼物正是靠这条区分开的")
    void explicitPaidWins() {
        // 背包礼物：主播收到 5 元的价值，而观众一分钱没花
        BilibiliPaidGiftEvent event = new BilibiliPaidGiftEvent(STREAMER, user(1L), gift(5.0, 1), 5.0);
        event.setCharged(0.0);

        aggregator.onPaidGift(event);

        assertEquals(5.0, metric(BilibiliLiveMetric.GIFT_VALUE), 0.0001, "主播确实收到了");
        assertEquals(0.0, metric(BilibiliLiveMetric.GIFT_PAID), 0.0001, "但观众没花钱");
    }

    @Test
    @DisplayName("看过人数是瞬时读数，重复下发只取最大而不是累加")
    void watchedCountTakesMaxNotSum() {
        // 平台每分钟要下发好几次，每次给的都是「当前累计是多少」。
        // 累加的话，8000 这个真实值下发三次就成了 24000——而这个数看起来完全合理
        aggregator.onWatchedUpdate(new BilibiliWatchedUpdateEvent(STREAMER, 8000, "8000人看过"));
        aggregator.onWatchedUpdate(new BilibiliWatchedUpdateEvent(STREAMER, 8000, "8000人看过"));
        aggregator.onWatchedUpdate(new BilibiliWatchedUpdateEvent(STREAMER, 8376, "8376人看过"));

        assertEquals(8376.0, metric(BilibiliLiveMetric.WATCHED_COUNT), 0.0001);
    }

    @Test
    @DisplayName("高能用户数会涨落，取本场峰值")
    void onlineRankCountTakesPeak() {
        aggregator.onOnlineRankCountUpdate(new BilibiliOnlineRankCountUpdateEvent(STREAMER, 1305, 1305, "1305"));
        aggregator.onOnlineRankCountUpdate(new BilibiliOnlineRankCountUpdateEvent(STREAMER, 3831, 3831, "3831"));
        // 高能榜人数会掉下去，峰值不该跟着掉
        aggregator.onOnlineRankCountUpdate(new BilibiliOnlineRankCountUpdateEvent(STREAMER, 2100, 2100, "2100"));

        assertEquals(3831.0, metric(BilibiliLiveMetric.ONLINE_RANK_COUNT), 0.0001);
    }

    @Test
    @DisplayName("有 online_count 时按该字段记在线人数，不以 count 取大")
    void onlineCountFieldIsRecordedNotMaxedWithCount() {
        aggregator.onOnlineRankCountUpdate(new BilibiliOnlineRankCountUpdateEvent(STREAMER, 5000, 11921, "1万+"));

        assertEquals(11921.0, metric(BilibiliLiveMetric.ONLINE_COUNT), 0.0001);
        assertEquals(5000.0, metric(BilibiliLiveMetric.ONLINE_RANK_COUNT), 0.0001,
                "count 仍记高能用户数，不与 online_count 取大");

        Map<Long, Double> series = liveDataService.getLiveSeries(PLATFORM, STREAMER.getUid(),
                BilibiliLiveMetric.ONLINE_COUNT);
        assertEquals(1, series.size());
        assertEquals(11921.0, series.values().iterator().next(), 0.0001);
    }

    @Test
    @DisplayName("消息缺 online_count 时回落到 count")
    void missingOnlineCountFallsBackToCount() {
        aggregator.onOnlineRankCountUpdate(new BilibiliOnlineRankCountUpdateEvent(STREAMER, 23, null, null));

        assertEquals(23.0, metric(BilibiliLiveMetric.ONLINE_COUNT), 0.0001);

        Map<Long, Double> series = liveDataService.getLiveSeries(PLATFORM, STREAMER.getUid(),
                BilibiliLiveMetric.ONLINE_COUNT);
        assertEquals(1, series.size());
        assertEquals(23.0, series.values().iterator().next(), 0.0001);
    }

    @Test
    @DisplayName("计数缺失时不应写入，免得把没有的数据记成 0")
    void missingCountIsIgnored() {
        aggregator.onWatchedUpdate(new BilibiliWatchedUpdateEvent(STREAMER, 8376, "8376人看过"));
        aggregator.onWatchedUpdate(new BilibiliWatchedUpdateEvent(STREAMER, null, null));

        assertEquals(8376.0, metric(BilibiliLiveMetric.WATCHED_COUNT), 0.0001);
    }

    @Test
    @DisplayName("醒目留言应累计条数与价值")
    void superChatCountsAndValue() {
        aggregator.onSuperChat(new BilibiliSuperChatEvent(STREAMER, user(1L), "加油", 30.0));
        aggregator.onSuperChat(new BilibiliSuperChatEvent(STREAMER, user(2L), "好耶", 50.0));

        assertEquals(2.0, metric(BilibiliLiveMetric.SUPER_CHAT_COUNT));
        assertEquals(80.0, metric(BilibiliLiveMetric.SUPER_CHAT_VALUE));
    }

    @Test
    @DisplayName("舰长应累计人次与价值（价格乘以月数）")
    void captainCountsAndValue() {
        aggregator.onCaptain(new BilibiliCaptainEvent(STREAMER, user(1L), 138.0, 3, "月"));

        assertEquals(1.0, metric(BilibiliLiveMetric.CAPTAIN_COUNT));
        assertEquals(414.0, metric(BilibiliLiveMetric.GUARD_VALUE));
    }

    @Test
    @DisplayName("点赞总数应取服务端下发的最大值")
    void likeTotalKeepsMax() {
        aggregator.onLikeUpdate(new BilibiliLikeUpdateEvent(STREAMER, 100));
        aggregator.onLikeUpdate(new BilibiliLikeUpdateEvent(STREAMER, 300));
        aggregator.onLikeUpdate(new BilibiliLikeUpdateEvent(STREAMER, 200));

        assertEquals(300.0, metric(BilibiliLiveMetric.LIKE_TOTAL));
    }

    @Test
    @DisplayName("⚠️ 点赞累计数按分钟记曲线：同一分钟取该分钟见到的最大值，整场总数照旧取最大")
    void likeTotalKeepsPerMinuteSeries() {
        List<String> red = new ArrayList<>();
        // 分钟对齐的开播时刻，时序那几问的格键才是 start、start+60s 与 start+120s
        long start = 1_700_000_040_000L;
        liveDataService.setLiveStartTime(PLATFORM, STREAMER.getUid(), start);

        // 同一分钟里先后见到点赞累计 10、25、12，下一分钟另有读数，再下一分钟重复见到同一累计值
        aggregator.onLikeUpdate(new BilibiliLikeUpdateEvent(STREAMER, 10, Instant.ofEpochMilli(start)));
        aggregator.onLikeUpdate(new BilibiliLikeUpdateEvent(STREAMER, 25, Instant.ofEpochMilli(start + 20_000L)));
        aggregator.onLikeUpdate(new BilibiliLikeUpdateEvent(STREAMER, 12, Instant.ofEpochMilli(start + 50_000L)));
        aggregator.onLikeUpdate(new BilibiliLikeUpdateEvent(STREAMER, 30, Instant.ofEpochMilli(start + 60_000L)));
        aggregator.onLikeUpdate(new BilibiliLikeUpdateEvent(STREAMER, 30, Instant.ofEpochMilli(start + 120_000L)));

        try {
            Map<Long, Double> series = liveDataService.getLiveSeries(PLATFORM, STREAMER.getUid(),
                    BilibiliLiveMetric.LIKE_TOTAL);
            assertEquals(3, series.size(), "① 按分钟分格");
            assertEquals(25.0, series.get(start), 0.0001, "① 第 1 分钟取该分钟见到的最大 25："
                    + "先后见到 10、25、12，相加是 47、后到的覆盖是 12，都不对。"
                    + "同一分钟里平台会下发好几次累计值，曲线记错就画不出一场里的点赞走势，而这种数据过了就补不回");
            assertEquals(30.0, series.get(start + 60_000L), 0.0001, "① 第 2 分钟 30（下一分钟另起一格）");
            assertEquals(30.0, series.get(start + 120_000L), 0.0001,
                    "① 第 3 分钟 30（重复见到同一累计值，格子仍要留）");
        } catch (Throwable t) {
            red.add("① " + t.getMessage());
        }
        try {
            assertEquals(30.0, metric(BilibiliLiveMetric.LIKE_TOTAL), 0.0001,
                    "② 整场 like_total 仍取最大：10、25、12、30、30 若累加就成了 107");
        } catch (Throwable t) {
            red.add("② " + t.getMessage());
        }
        try {
            // 下播归档按 getLiveSeriesMetrics 逐条取全部时序（NovaDefaultLiveOffEventListener），
            // 新时序进了这份名单，归档才收得下、读得回来
            assertTrue(liveDataService.getLiveSeriesMetrics(PLATFORM, STREAMER.getUid())
                            .contains(BilibiliLiveMetric.LIKE_TOTAL),
                    "③ 新时序要在归档遍历的那份名单里");
        } catch (Throwable t) {
            red.add("③ " + t.getMessage());
        }
        if (!red.isEmpty()) {
            fail(red.size() + " 问红：" + String.join("；", red));
        }
    }

    @Test
    @DisplayName("⚠️ 点赞曲线要真进明细档：下播归档读回的 detail.json 里有 like_total 那条，逐点和记的一致")
    void likeSeriesGoesIntoTheDetailArchive() throws Exception {
        // 分钟对齐的开播时刻，格键才是 start 与 start+60s
        long start = 1_700_000_040_000L;
        liveDataService.setLiveStartTime(PLATFORM, STREAMER.getUid(), start);
        liveDataService.setLiveStatus(PLATFORM, STREAMER.getUid(), true);
        aggregator = new BilibiliLiveStatsAggregator(liveDataService, details);

        aggregator.onLikeUpdate(new BilibiliLikeUpdateEvent(STREAMER, 10, Instant.ofEpochMilli(start)));
        aggregator.onLikeUpdate(new BilibiliLikeUpdateEvent(STREAMER, 25, Instant.ofEpochMilli(start + 20_000L)));
        aggregator.onLikeUpdate(new BilibiliLikeUpdateEvent(STREAMER, 30, Instant.ofEpochMilli(start + 60_000L)));

        Map<Long, Double> recorded = liveDataService.getLiveSeries(PLATFORM, STREAMER.getUid(),
                BilibiliLiveMetric.LIKE_TOTAL);

        // 下播归档整场走一遍：LiveSessionDetailArchiver.allSeries 按 getLiveSeriesMetrics 逐条取全部时序
        LiveSessionArchive archive = new LiveSessionArchive(properties);
        LiveRoomInfoHistory history = new LiveRoomInfoHistory(new NovaStateStore(properties));
        LiveSessionDetailArchiver archiver = new LiveSessionDetailArchiver(liveDataService, history, details);
        new NovaDefaultLiveOffEventListener(liveDataService, archive, new LiveInterventionTracker(), history, archiver)
                .onLiveOffEvent(new LiveOffEvent(PLATFORM, STREAMER, Instant.ofEpochMilli(start + 3_600_000)));

        Map<Long, Double> read = details.read(PLATFORM, STREAMER.getUid(), start)
                .orElseThrow()
                .series(BilibiliLiveMetric.LIKE_TOTAL);

        assertEquals(Map.of(start, 25.0, start + 60_000L, 30.0), read,
                "下播后读回的 detail.json 里要有 like_total 那条，逐点和记的一致（第 1 分钟 25、第 2 分钟 30）。"
                        + "记了曲线却没进明细档，历史照样没留下，以后画走势还是没数据");
        assertEquals(recorded, read, "读回的与下播那一刻记着的逐点一致");
    }

    @Test
    @DisplayName("进房与关注应分别累计独立人数与人次")
    void enterAndFollow() {
        aggregator.onEnterRoom(new BilibiliEnterRoomEvent(STREAMER, user(1L)));
        aggregator.onEnterRoom(new BilibiliEnterRoomEvent(STREAMER, user(1L)));
        aggregator.onEnterRoom(new BilibiliEnterRoomEvent(STREAMER, user(2L)));
        aggregator.onFollow(new BilibiliFollowEvent(STREAMER, user(3L)));

        assertEquals(2, users(BilibiliLiveMetric.ENTER_USERS));
        assertEquals(1.0, metric(BilibiliLiveMetric.FOLLOW_COUNT));
    }

    @Test
    @DisplayName("⚠️ 进房每次计数并按分钟记时序：匿名进房也算一次，人数照旧不计匿名")
    void enterCountsEveryVisitWithPerMinuteSeries() {
        List<String> red = new ArrayList<>();
        // 分钟对齐的开播时刻，时序那两问的格键才是 start 与 start+60s
        long start = 1_700_000_040_000L;
        liveDataService.setLiveStartTime(PLATFORM, STREAMER.getUid(), start);

        aggregator.onEnterRoom(new BilibiliEnterRoomEvent(STREAMER, user(1L), Instant.ofEpochMilli(start)));
        aggregator.onEnterRoom(new BilibiliEnterRoomEvent(STREAMER, user(1L), Instant.ofEpochMilli(start + 30_000L)));
        aggregator.onEnterRoom(new BilibiliEnterRoomEvent(STREAMER,
                new UserInfo(0L, "匿***", null), Instant.ofEpochMilli(start + 90_000L)));

        try {
            assertEquals(3.0, metric(BilibiliLiveMetric.ENTER_COUNT), 0.0001,
                    "① 一场进 3 次记 3：匿名也是真实的一次进房，只是认不出是谁。"
                            + "答不出总数，以后的分析连这一场的规模都说不清");
        } catch (Throwable t) {
            red.add("① " + t.getMessage());
        }
        try {
            Map<Long, Double> series = liveDataService.getLiveSeries(PLATFORM, STREAMER.getUid(),
                    BilibiliLiveMetric.ENTER_COUNT);
            assertEquals(2, series.size(), "② 按分钟分格");
            assertEquals(2.0, series.get(start), 0.0001, "② 第 1 分钟 2 次（同一人两次）");
            assertEquals(1.0, series.get(start + 60_000L), 0.0001, "② 第 2 分钟 1 次（含匿名那次）。"
                    + "没有时序，以后答不出「什么时候来人多」");
        } catch (Throwable t) {
            red.add("② " + t.getMessage());
        }
        try {
            assertEquals(1, users(BilibiliLiveMetric.ENTER_USERS), "③ 人数照旧只算认得出的那一位");
        } catch (Throwable t) {
            red.add("③ " + t.getMessage());
        }
        try {
            // 下播归档按 getLiveSeriesMetrics 逐条取全部时序（NovaDefaultLiveOffEventListener），
            // 新时序进了这份名单，归档才收得下、读得回来
            assertTrue(liveDataService.getLiveSeriesMetrics(PLATFORM, STREAMER.getUid())
                            .contains(BilibiliLiveMetric.ENTER_COUNT),
                    "④ 新时序要在归档遍历的那份名单里");
        } catch (Throwable t) {
            red.add("④ " + t.getMessage());
        }
        if (!red.isEmpty()) {
            fail(red.size() + " 问红：" + String.join("；", red));
        }
    }

    @Test
    @DisplayName("⚠️ 大航海关行记下是开通还是续费：稳定码落盘，不含中文显示字")
    void guardRowsRecordOpenOrRenewByCode() {
        List<String> red = new ArrayList<>();
        long start = 1_700_000_040_000L;
        startSession(start);

        BilibiliCaptainEvent renewal = new BilibiliCaptainEvent(STREAMER, user(11L), 138.0, 1, "月", Instant.ofEpochMilli(start));
        renewal.setOperateType(GuardOperateType.RENEWAL);
        aggregator.onCaptain(renewal);

        BilibiliCaptainEvent activation = new BilibiliCaptainEvent(STREAMER, user(12L), 138.0, 1, "月", Instant.ofEpochMilli(start));
        activation.setOperateType(GuardOperateType.ACTIVATION);
        aggregator.onCaptain(activation);

        // 解析不出 op_type 的播报：事件默认未知，照落一行
        aggregator.onCaptain(new BilibiliCaptainEvent(STREAMER, user(13L), 138.0, 1, "月", Instant.ofEpochMilli(start)));

        try {
            assertEquals(2, guardField(start, 11L, "ot"), "① 续费按码落盘。档里读不出是续费，"
                    + "以后就答不出「新上舰几个、续费几个」");
        } catch (Throwable t) {
            red.add("① " + t.getMessage());
        }
        try {
            assertEquals(1, guardField(start, 12L, "ot"), "② 开通按码落盘，与续费分得开");
        } catch (Throwable t) {
            red.add("② " + t.getMessage());
        }
        try {
            assertEquals(-1, guardField(start, 13L, "ot"), "③ 解析不出时记未知码，与旧档没有这一字段的行同一个读法");
        } catch (Throwable t) {
            red.add("③ " + t.getMessage());
        }
        if (!red.isEmpty()) {
            fail(red.size() + " 问红：" + String.join("；", red));
        }
    }

    @Test
    @DisplayName("发送者缺失时应跳过独立人数统计而不抛异常")
    void toleratesMissingSender() {
        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, null, "路人弹幕", "路人弹幕"));

        assertEquals(1.0, metric(BilibiliLiveMetric.DANMU_COUNT));
        assertEquals(0, users(BilibiliLiveMetric.DANMU_USERS));
    }

    @Test
    @DisplayName("⚠️ 未登录连接上发送者 uid 被抹成 0：弹幕条数照记，但不算人数、不上榜、不记昵称头像")
    void maskedZeroUidIsNotCountedAsAViewer() {
        liveDataService = spy(liveDataService);
        aggregator = new BilibiliLiveStatsAggregator(liveDataService, details);
        List<String> red = new ArrayList<>();
        long start = 1_700_000_000_000L;
        startSession(start);
        // 平台只留昵称首字，头像却是真的；这是两位不同的观众，uid 却都是 0
        UserInfo maskedA = new UserInfo(0L, "甲***", "https://face.example.invalid/a.jpg");
        UserInfo maskedB = new UserInfo(0L, "乙***", "https://face.example.invalid/b.jpg");

        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, maskedA, "你好", "你好"));
        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, maskedB, "晚上好", "晚上好"));
        aggregator.onEmoji(new BilibiliEmojiEvent(STREAMER, maskedA,
                new org.frostnova.nova.core.model.EmojiInfo("1", "笑哭", "https://pic.example.invalid/e.png")));

        try {
            assertEquals(3.0, metric(BilibiliLiveMetric.DANMU_COUNT), "① 弹幕条数照记");
        } catch (Throwable t) {
            red.add("① " + t.getMessage());
        }
        try {
            assertEquals(0, users(BilibiliLiveMetric.DANMU_USERS), "② 两位匿名观众不能并成一个人：认不出是谁就不计人数");
        } catch (Throwable t) {
            red.add("② " + t.getMessage());
        }
        try {
            assertEquals(List.of(), liveDataService.getLiveUserRanking(PLATFORM, STREAMER.getUid(),
                    BilibiliLiveMetric.DANMU_USERS, 10), "③ 弹幕榜不出现 uid 0");
        } catch (Throwable t) {
            red.add("③ " + t.getMessage());
        }
        try {
            verify(liveDataService, never()).recordLiveUserName(any(), any(), any(), any());
            verify(liveDataService, never()).recordLiveUserFace(any(), any(), any(), any());
        } catch (Throwable t) {
            red.add("④ " + t.getMessage());
        }
        try {
            aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, new UserInfo(-1L, "丙", null), "负数", "负数"));
            assertEquals(0, users(BilibiliLiveMetric.DANMU_USERS), "⑤ 负数也认不出是谁");
        } catch (Throwable t) {
            red.add("⑤ " + t.getMessage());
        }
        try {
            aggregator.onPaidGift(new BilibiliPaidGiftEvent(STREAMER, maskedA, gift(5.2, 1), 5.2));
            aggregator.onEnterRoom(new BilibiliEnterRoomEvent(STREAMER, maskedB));
            assertEquals(5.2, metric(BilibiliLiveMetric.GIFT_VALUE), 0.0001, "⑥ 礼物金额照记");
            assertEquals(0, users(BilibiliLiveMetric.GIFT_USERS), "⑥ 送礼人数");
            assertEquals(0, users(BilibiliLiveMetric.ENTER_USERS), "⑥ 进房人数");
        } catch (Throwable t) {
            red.add("⑥ " + t.getMessage());
        }
        try {
            aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, user(1L), "认得出", "认得出"));
            assertEquals(1, users(BilibiliLiveMetric.DANMU_USERS), "⑦ 认得出的观众照常计");
            assertEquals(1.0, liveDataService.getLiveUserMetric(PLATFORM, STREAMER.getUid(),
                    BilibiliLiveMetric.DANMU_USERS, 1L), "⑦ 认得出的观众记 1 分");
        } catch (Throwable t) {
            red.add("⑦ " + t.getMessage());
        }
        try {
            List<DanmuRecord> records = details.readDanmu(PLATFORM, STREAMER.getUid(), start);
            assertEquals(List.of("你好", "晚上好", "笑哭", "负数", "认得出"),
                    records.stream().map(DanmuRecord::text).toList(), "⑧ 原文照留，一条不少");
            assertEquals("甲***", records.get(0).uname(), "⑧ 打码昵称原样留");
        } catch (Throwable t) {
            red.add("⑧ " + t.getMessage());
        }
        if (!red.isEmpty()) {
            fail(red.size() + " 问红：" + String.join("；", red));
        }
    }

    @Test
    @DisplayName("⚠️ uid 为 0 的发送者走遍十路计分事件：条数金额照记，但十张表都不算人数、不上榜，昵称头像哪一路都不记")
    void maskedZeroUidIsNotScoredOnAnyUserTable() {
        liveDataService = spy(liveDataService);
        aggregator = new BilibiliLiveStatsAggregator(liveDataService, details);
        List<String> red = new ArrayList<>();
        // 有开播时刻，原文与事件留档那几段也一并走到
        startSession(1_700_000_000_000L);

        try {
            // 每一路的发送者昵称头像各不相同：哪一路漏过了守卫，昵称表、头像表里留下的就是哪一路的名字
            List<String> thrown = feedEveryScoredEvent(
                    key -> new UserInfo(0L, key + "***", "https://face.example.invalid/" + key + ".jpg"));
            assertEquals(List.of(), thrown, "① 十路事件都照常处理，不抛异常");
        } catch (Throwable t) {
            red.add("① " + t.getMessage());
        }
        try {
            assertEquals(Map.of(), tablesWithViewers(), "② 十张表都不算人数");
        } catch (Throwable t) {
            red.add("② " + t.getMessage());
        }
        try {
            assertEquals(Map.of(), tablesWithRanking(), "③ 八张榜上都没有 uid 0");
        } catch (Throwable t) {
            red.add("③ " + t.getMessage());
        }
        try {
            // 十路都喂完再查：哪一路在守卫之前记下了昵称头像，都逃不过这一问
            verify(liveDataService, never()).recordLiveUserName(any(), any(), any(), any());
            verify(liveDataService, never()).recordLiveUserFace(any(), any(), any(), any());
        } catch (Throwable t) {
            red.add("④ " + t.getMessage());
        }
        try {
            assertEquals(2.0, metric(BilibiliLiveMetric.DANMU_COUNT), 0.0001, "⑤ 弹幕条数照记（弹幕、表情各一条）");
            assertEquals(11.8, metric(BilibiliLiveMetric.GIFT_VALUE), 0.0001, "⑤ 礼物金额照记（付费礼物 5.2，盲盒开出 6.6）");
            assertEquals(1.0, metric(BilibiliLiveMetric.BOX_COUNT), 0.0001, "⑤ 盲盒个数照记");
            assertEquals(-3.3, metric(BilibiliLiveMetric.BOX_PROFIT), 0.0001, "⑤ 盲盒盈亏照记");
            assertEquals(1.0, metric(BilibiliLiveMetric.SUPER_CHAT_COUNT), 0.0001, "⑤ 醒目留言条数照记");
            assertEquals(30.0, metric(BilibiliLiveMetric.SUPER_CHAT_VALUE), 0.0001, "⑤ 醒目留言金额照记");
            assertEquals(3.0, metric(BilibiliLiveMetric.CAPTAIN_COUNT) + metric(BilibiliLiveMetric.COMMANDER_COUNT)
                    + metric(BilibiliLiveMetric.GOVERNOR_COUNT), 0.0001, "⑤ 舰长、提督、总督人次照记");
            assertEquals(22134.0, metric(BilibiliLiveMetric.GUARD_VALUE), 0.0001, "⑤ 大航海金额照记");
        } catch (Throwable t) {
            red.add("⑤ " + t.getMessage());
        }
        try {
            // 同样十路换成认得出的观众，十张表都要计上——否则上面几问的绿，可能只是某一路根本没走到表
            assertEquals(List.of(), feedEveryScoredEvent(key -> user(1L)), "⑥ 认得出的观众十路都不抛异常");
            Map<String, Integer> counted = tablesWithViewers();
            assertEquals(List.of(), USER_TABLES.stream().filter(table -> !counted.containsKey(table)).toList(),
                    "⑥ 认得出的观众十张表都照常计，这里列的是没计上的表");
        } catch (Throwable t) {
            red.add("⑥ " + t.getMessage());
        }
        if (!red.isEmpty()) {
            fail(red.size() + " 问红：" + String.join("；", red));
        }
    }

    @Test
    @DisplayName("⚠️ 发送者在、uid 却是空的（protobuf 格式的消息不带零值）：十路计分事件都不抛异常，十张表都不算人数、不上榜")
    void senderWithNullUidIsSkippedWithoutThrowing() {
        List<String> red = new ArrayList<>();
        // 有开播时刻，原文与事件留档那几段也一并走到
        startSession(1_700_000_000_000L);

        try {
            // uid 是包装类型，拿空值比大小会在拆箱时抛空指针，而事件是在直播间消息线程上同步分发的
            List<String> thrown = feedEveryScoredEvent(
                    key -> new UserInfo(null, key + "***", "https://face.example.invalid/" + key + ".jpg"));
            assertEquals(List.of(), thrown, "① 十路事件都照常处理，不抛异常");
        } catch (Throwable t) {
            red.add("① " + t.getMessage());
        }
        try {
            assertEquals(Map.of(), tablesWithViewers(), "② 十张表都不算人数");
            assertEquals(Map.of(), tablesWithRanking(), "② 八张榜上都没有人");
        } catch (Throwable t) {
            red.add("② " + t.getMessage());
        }
        if (!red.isEmpty()) {
            fail(red.size() + " 问红：" + String.join("；", red));
        }
    }

    // 防止未登录连接的名单缺项消失，导致以后把这份名单当成完整名单。
    @ParameterizedTest(name = "uid={0}：十张名单的匿名缺项次数留下，名单和指标不变")
    @NullSource
    @ValueSource(longs = {0, -1})
    @DisplayName("uid为0、空、负数各计一次匿名缺项，十张名单和原有指标不变")
    void unidentifiedUsersLeaveCountsForEveryTable(Long uid) throws Exception {
        assertEquals(List.of(), feedEveryScoredEvent(key -> user(uid)));
        liveDataService.onContextClosedEvent();
        assertEquals(expectedAnonymousCounts(1), savedAnonymousCounts(),
                "每张名单都要留下认不出是谁的次数，uid=" + uid);
        assertEquals(Map.of(), liveDataService.getLiveMetricUserSets(PLATFORM, STREAMER.getUid()));
        assertEquals(Map.of(), tablesWithViewers());
        assertEquals(Map.of(), tablesWithRanking());
        assertEquals(2.0, metric(BilibiliLiveMetric.DANMU_COUNT));
        assertEquals(11.8, metric(BilibiliLiveMetric.GIFT_VALUE), 0.0001);
    }

    @Test
    @DisplayName("匿名次数重启后继续累加，正常下播归档带上次数，新场清零")
    void anonymousCountsSurviveRestartAndNormalLiveOff() throws Exception {
        archiveAnonymousCounts(false);
    }

    @Test
    @DisplayName("匿名次数重启后继续累加，未闭合恢复归档带上次数，新场清零")
    void anonymousCountsSurviveRestartAndRecovery() throws Exception {
        archiveAnonymousCounts(true);
    }

    private void archiveAnonymousCounts(boolean recover) throws Exception {
        long start = 1_700_000_000_000L;
        properties.getLive().setSaveLiveData(true);
        properties.getLive().setAutoSaveLiveDataInterval(3600);
        liveDataService.setLiveStartTime(PLATFORM, STREAMER.getUid(), start);
        liveDataService.setLiveStatus(PLATFORM, STREAMER.getUid(), true);
        aggregator = new BilibiliLiveStatsAggregator(liveDataService, details);
        assertEquals(List.of(), feedEveryScoredEvent(key -> user(0L)));
        liveDataService.onContextClosedEvent();

        liveDataService = new DefaultLiveDataService(properties);
        liveDataService.onApplicationReadyEvent();
        try {
            aggregator = new BilibiliLiveStatsAggregator(liveDataService, details);
            assertEquals(List.of(), feedEveryScoredEvent(key -> user(null)));
            assertEquals(List.of(), feedEveryScoredEvent(key -> user(-1L)));
            assertEquals(List.of(), feedEveryScoredEvent(key -> user(1L)));
            LiveSessionArchive archive = new LiveSessionArchive(properties);
            LiveRoomInfoHistory history = new LiveRoomInfoHistory(new NovaStateStore(properties));
            LiveSessionDetailArchiver archiver = new LiveSessionDetailArchiver(liveDataService, history, details);
            if (recover) {
                assertTrue(new LiveSessionRecovery(liveDataService, archive, history, archiver)
                        .archiveUnclosedIfAny(PLATFORM, STREAMER, start + 3_600_000));
            } else {
                new NovaDefaultLiveOffEventListener(liveDataService, archive, new LiveInterventionTracker(), history, archiver)
                        .onLiveOffEvent(new LiveOffEvent(PLATFORM, STREAMER, Instant.ofEpochMilli(start + 3_600_000)));
            }
            List<LiveSession> found = archive.find(0, Long.MAX_VALUE);
            assertEquals(1, found.size());
            JSONObject session = JSON.parseObject(JSON.toJSONString(found.get(0)));
            assertEquals(expectedAnonymousCounts(3), session.getJSONObject("anonymousCounts"),
                    "归档必须留下名单缺项次数，含重启前那一份");
            assertEquals(List.of(1L), found.get(0).userSet(BilibiliLiveMetric.DANMU_USERS));
            assertEquals(1, found.get(0).userCount(BilibiliLiveMetric.DANMU_USERS));
            assertEquals(8.0, found.get(0).metric(BilibiliLiveMetric.DANMU_COUNT));
            liveDataService.resetLiveData(PLATFORM, STREAMER.getUid());
            liveDataService.onContextClosedEvent();
            assertTrue(savedAnonymousCounts() == null || savedAnonymousCounts().isEmpty(), "新场不得带入上一场缺项次数");
            liveDataService = new DefaultLiveDataService(properties);
            liveDataService.onApplicationReadyEvent();
            aggregator = new BilibiliLiveStatsAggregator(liveDataService, details);
            aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, user(0L), "新场", "新场"));
            liveDataService.onContextClosedEvent();
            assertEquals(Map.of(BilibiliLiveMetric.DANMU_USERS, 1), savedAnonymousCounts());
        } finally {
            liveDataService.onContextClosedEvent();
        }
    }

    private Map<String, Integer> expectedAnonymousCounts(int rounds) {
        Map<String, Integer> expected = new LinkedHashMap<>();
        for (String table : USER_TABLES) {
            int perRound = table.equals(BilibiliLiveMetric.REVENUE_USERS) ? 6
                    : table.equals(BilibiliLiveMetric.GUARD_USERS) ? 3
                    : table.equals(BilibiliLiveMetric.DANMU_USERS) || table.equals(BilibiliLiveMetric.GIFT_USERS) ? 2 : 1;
            expected.put(table, perRound * rounds);
        }
        return expected;
    }

    private JSONObject savedAnonymousCounts() throws Exception {
        JSONObject data = JSON.parseObject(Files.readString(dir.resolve("data.json")));
        JSONObject rooms = data.getJSONObject("LiveAnonymousCounts:" + PLATFORM);
        return rooms == null ? null : rooms.getJSONObject(String.valueOf(STREAMER.getUid()));
    }

    // ---------------------------------------------------------------- 弹幕原文留档

    @ParameterizedTest(name = "recovered={0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("实时与补录的醒目留言都能逐条查到付款金额，且与本场金额增量一致")
    void superChatArchiveKeepsEachPayment(boolean recovered) throws Exception {
        // 用户故障：事后只能看见总收入，查不到实时或补录的某条醒目留言付了多少。
        long start = 1_700_000_000_000L;
        liveDataService.setLiveStartTime(PLATFORM, STREAMER.getUid(), start);
        liveDataService.setLiveStatus(PLATFORM, STREAMER.getUid(), true);
        for (int i = 0; i < 2; i++) {
            BilibiliSuperChatEvent event = new BilibiliSuperChatEvent(STREAMER,
                    user(19338207415562L), "合成付费留言" + i, i == 0 ? 30.0 : 50.0,
                    Instant.ofEpochMilli(start + (i + 1) * 1_000L));
            event.setMessageId(100L + i);
            double before = metric(BilibiliLiveMetric.SUPER_CHAT_VALUE);
            if (recovered) {
                assertTrue(aggregator.recoverSuperChat(event, start));
            } else {
                aggregator.onSuperChat(event);
            }
            List<String> lines = Files.readAllLines(dir.resolve("details")
                    .resolve(PLATFORM + "-" + STREAMER.getUid() + "-" + start).resolve("danmu.jsonl"));
            assertEquals(i + 1, lines.size());
            JSONObject row = JSON.parseObject(lines.get(i));
            assertEquals(event.getValue(), row.getDouble("val"), "单条金额必须可查");
            assertEquals(metric(BilibiliLiveMetric.SUPER_CHAT_VALUE) - before, row.getDouble("val"),
                    "归档金额与本场醒目留言金额使用相同单位和口径");
            assertEquals(event.getTimestamp(), row.getLongValue("at"));
            assertEquals(event.getSender().getUid(), row.getLong("uid"));
            assertEquals(event.getSender().getUname(), row.getString("uname"));
            assertEquals(event.getContent(), row.getString("text"));
            assertEquals("SUPER_CHAT", row.getString("type"));
            assertEquals(recovered, row.getBooleanValue("recovered"));
            assertEquals(event.getValue(), details.readDanmu(PLATFORM, STREAMER.getUid(), start).get(i).value());
        }
    }

    @Test
    @DisplayName("弹幕原文逐条留下：文字、表情、付费留言各标各的类型")
    void keepsRawDanmuByType() {
        long start = 1_700_000_000_000L;
        startSession(start);

        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, user(1L), "好听", "好听"));
        aggregator.onEmoji(new BilibiliEmojiEvent(STREAMER, user(2L),
                new org.frostnova.nova.core.model.EmojiInfo("1", "笑哭", "https://pic.example.invalid/e.png")));
        aggregator.onSuperChat(new BilibiliSuperChatEvent(STREAMER, user(3L), "谢谢主播", 30.0));

        List<DanmuRecord> records = details.readDanmu(PLATFORM, STREAMER.getUid(), start);

        assertEquals(3, records.size());
        assertEquals(List.of("好听", "笑哭", "谢谢主播"), records.stream().map(DanmuRecord::text).toList());
        assertEquals(List.of(DanmuRecord.Type.DANMU, DanmuRecord.Type.EMOJI, DanmuRecord.Type.SUPER_CHAT),
                records.stream().map(DanmuRecord::type).toList());
        assertEquals("用户1", records.get(0).uname(), "昵称要记当时的值——昵称会改, 事后再查是另一个名字");
    }

    @Test
    @DisplayName("按原文数出来的弹幕密度，与弹幕条数同口径")
    void rawDanmuMatchesTheDanmuCount() {
        long start = 1_700_000_000_000L;
        startSession(start);

        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, user(1L), "一", "一"));
        aggregator.onEmoji(new BilibiliEmojiEvent(STREAMER, user(2L),
                new org.frostnova.nova.core.model.EmojiInfo("1", "笑哭", "https://pic.example.invalid/e.png")));
        aggregator.onSuperChat(new BilibiliSuperChatEvent(STREAMER, user(3L), "谢谢主播", 30.0));

        long counted = details.readDanmu(PLATFORM, STREAMER.getUid(), start).stream()
                .filter(DanmuRecord::countsAsDanmu).count();

        assertEquals((long) metric(BilibiliLiveMetric.DANMU_COUNT), counted,
                "表情包计入弹幕条数, 付费留言不计——原文这一侧漏了表情, "
                        + "按原文算出来的高能时刻就会比曲线上的峰低一截");
    }

    @Test
    @DisplayName("没记到开播时刻就不留原文——留下的原文没有一场直播认领得了")
    void noStartTimeNoRawDanmu() {
        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, user(1L), "开播前", "开播前"));

        assertTrue(details.list().isEmpty());
    }

    @Test
    @DisplayName("空弹幕不占一行：一条没有内容的记录答不出任何问题")
    void blankTextIsNotArchived() {
        long start = 1_700_000_000_000L;
        startSession(start);

        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, user(1L), "", ""));
        aggregator.onEmoji(new BilibiliEmojiEvent(STREAMER, user(2L), null));

        assertTrue(details.readDanmu(PLATFORM, STREAMER.getUid(), start).isEmpty());
    }

    @Test
    @DisplayName("礼物、盲盒、上舰、关注逐条落入 events.jsonl；进场与点赞不落；未开播不落")
    void recordsGiftBoxGuardFollowAndIgnoresEnterLikeWithoutStart() {
        List<String> red = new ArrayList<>();
        long start = 1_700_000_000_000L;

        try {
            startSession(start);
            BilibiliPaidGiftEvent paid = new BilibiliPaidGiftEvent(STREAMER, user(1L),
                    new GiftInfo(31036L, "小花花", 5.2, 1, null), 5.2);
            paid.setCharged(3.0);
            aggregator.onPaidGift(paid);
            aggregator.onRandomGift(new BilibiliRandomGiftEvent(STREAMER, user(2L),
                    new GiftInfo(2L, "心动盲盒", 9.9, 1, null),
                    new GiftInfo(3L, "嘉年华", 6.6, 1, null), 9.9, 6.6));
            aggregator.onCaptain(new BilibiliCaptainEvent(STREAMER, user(3L), 138.0, 1, "月"));
            aggregator.onFollow(new BilibiliFollowEvent(STREAMER, user(4L)));
            List<Map<String, Object>> events = details.readEvents(PLATFORM, STREAMER.getUid(), start);
            assertEquals(4, events.size(), "① 条数");
            assertEquals(List.of("gift", "box", "guard", "follow"),
                    events.stream().map(e -> e.get("t")).toList());
            assertEquals("小花花", events.get(0).get("gn"));
            assertEquals(-3.3, ((Number) events.get(1).get("pft")).doubleValue(), 0.0001);
            assertEquals(3, ((Number) events.get(2).get("lv")).intValue());
            assertEquals("用户4", events.get(3).get("un"));
        } catch (Throwable t) {
            red.add("① " + t.getMessage());
        }
        try {
            aggregator.onEnterRoom(new BilibiliEnterRoomEvent(STREAMER, user(5L)));
            aggregator.onLike(new BilibiliLikeEvent(STREAMER, user(6L)));
            assertEquals(4, details.readEvents(PLATFORM, STREAMER.getUid(), start).size(), "② 仍 4 条");
        } catch (Throwable t) {
            red.add("② " + t.getMessage());
        }
        try {
            LiveStreamerInfo other = new LiveStreamerInfo(10002L, "主播乙", 20003L);
            aggregator.onPaidGift(new BilibiliPaidGiftEvent(other, user(1L), gift(1.0, 1), 1.0));
            assertEquals(0, details.readEvents(PLATFORM, other.getUid(), start).size(), "③ 未开播 0 条");
        } catch (Throwable t) {
            red.add("③ " + t.getMessage());
        }
        try {
            List<Map<String, Object>> events = details.readEvents(PLATFORM, STREAMER.getUid(), start);
            assertEquals(5.2, ((Number) events.get(0).get("val")).doubleValue(), 0.0001, "④ val");
            assertEquals(3.0, ((Number) events.get(0).get("pay")).doubleValue(), 0.0001, "④ pay");
        } catch (Throwable t) {
            red.add("④ " + t.getMessage());
        }
        try {
            List<Map<String, Object>> events = details.readEvents(PLATFORM, STREAMER.getUid(), start);
            assertEquals("心动盲盒", events.get(1).get("bn"), "⑤ bn");
            assertEquals("嘉年华", events.get(1).get("gn"), "⑤ gn");
            assertNotEquals(events.get(1).get("bn"), events.get(1).get("gn"), "⑤ bn≠gn");
        } catch (Throwable t) {
            red.add("⑤ " + t.getMessage());
        }
        try {
            aggregator.onCommander(new BilibiliCommanderEvent(STREAMER, user(13L), 1998.0, 1, "月"));
            aggregator.onGovernor(new BilibiliGovernorEvent(STREAMER, user(14L), 19998.0, 1, "月"));
            List<Integer> levels = details.readEvents(PLATFORM, STREAMER.getUid(), start).stream()
                    .filter(e -> "guard".equals(e.get("t")))
                    .map(e -> ((Number) e.get("lv")).intValue())
                    .toList();
            assertEquals(1, levels.stream().filter(lv -> lv == 2).count(), "⑥ 提督 lv=2");
            assertEquals(1, levels.stream().filter(lv -> lv == 1).count(), "⑥ 总督 lv=1");
            BilibiliCaptainEvent noCharged = new BilibiliCaptainEvent(STREAMER, user(16L), 138.0, 1, "月");
            aggregator.onCaptain(noCharged);
            Map<String, Object> row = details.readEvents(PLATFORM, STREAMER.getUid(), start).stream()
                    .filter(e -> "guard".equals(e.get("t")) && ((Number) e.get("uid")).longValue() == 16L)
                    .findFirst()
                    .orElseThrow();
            assertEquals(((Number) row.get("val")).doubleValue(),
                    ((Number) row.get("pay")).doubleValue(), 0.0001, "⑥ pay=val");
        } catch (Throwable t) {
            red.add("⑥ " + t.getMessage());
        }
        try {
            Path isolatedDir = dir.resolve("nostart");
            NovaCoreProperties isolatedProps = new NovaCoreProperties();
            isolatedProps.getLive().setLiveDataPath(isolatedDir.resolve("data.json").toString());
            DefaultLiveDataService isolatedLive = new DefaultLiveDataService(isolatedProps);
            LiveDetailArchive isolatedDetails = new LiveDetailArchive(isolatedProps);
            BilibiliLiveStatsAggregator isolatedAgg =
                    new BilibiliLiveStatsAggregator(isolatedLive, isolatedDetails);
            isolatedAgg.onPaidGift(new BilibiliPaidGiftEvent(STREAMER, user(1L),
                    new GiftInfo(31036L, "小花花", 5.2, 1, null), 5.2));
            isolatedAgg.onRandomGift(new BilibiliRandomGiftEvent(STREAMER, user(2L),
                    new GiftInfo(2L, "心动盲盒", 9.9, 1, null),
                    new GiftInfo(3L, "嘉年华", 6.6, 1, null), 9.9, 6.6));
            isolatedAgg.onCaptain(new BilibiliCaptainEvent(STREAMER, user(3L), 138.0, 1, "月"));
            isolatedAgg.onFollow(new BilibiliFollowEvent(STREAMER, user(4L)));
            Path detailsRoot = isolatedDir.resolve("details");
            Files.createDirectories(detailsRoot);
            try (Stream<Path> walk = Files.walk(detailsRoot)) {
                assertEquals(0, walk.filter(p -> "events.jsonl".equals(p.getFileName().toString())).count(),
                        "⑦ 无开播不落");
            }
        } catch (Throwable t) {
            red.add("⑦ " + t.getMessage());
        }
        if (!red.isEmpty()) {
            fail(red.size() + " 问红：" + String.join("；", red));
        }
    }

    @Test
    void guardRenewalBetweenSessionsKeepsTheSameFields() throws Exception {
        Instant at = Instant.parse("2026-08-10T12:00:00Z");
        long start = at.minusSeconds(60).toEpochMilli();
        long uid = STREAMER.getUid();
        startSession(start);
        assertFalse(Files.exists(dir.resolve("details")));
        aggregator.onCaptain(renewal(at));
        Path session = dir.resolve("details/" + PLATFORM + "-" + uid + "-" + start + "/events.jsonl");
        byte[] before = Files.readAllBytes(session);
        String guard = Files.readAllLines(session).get(0);
        JSONObject fields = JSON.parseObject(guard);
        assertEquals(91, fields.getIntValue("days"));
        assertEquals(3, fields.getIntValue("n"));
        assertEquals("月", fields.getString("u"));
        assertEquals(2, fields.getIntValue("ot"));
        assertFalse(Files.exists(dir.resolve("offair")));

        var history = new LiveRoomInfoHistory(new NovaStateStore(properties));
        new LiveSessionDetailArchiver(liveDataService, history, details)
                .store(PLATFORM, STREAMER, start, at.toEpochMilli(), 60, Map.of(), Map.of(), Long.MAX_VALUE);
        liveDataService.setLiveStatus(PLATFORM, uid, false);
        Instant after = at.plusSeconds(30);
        aggregator.onCaptain(renewal(after));
        aggregator.onFollow(new BilibiliFollowEvent(STREAMER, user(2L), at));
        assertArrayEquals(before, Files.readAllBytes(session));
        Path day = dir.resolve("offair/" + PLATFORM + "-" + uid + "/2026-08-10.jsonl");
        assertTrue(Files.isRegularFile(day), "封存后的续费应留在当天文件");
        String laterGuard = guard.replace(Long.toString(at.toEpochMilli()), Long.toString(after.toEpochMilli()));
        assertEquals(List.of(laterGuard), Files.readAllLines(day));

        liveDataService.setLiveStatus(PLATFORM, uid, true);
        details.reopen(PLATFORM, uid, start);
        aggregator.onCaptain(renewal(after));
        assertEquals(List.of(guard, laterGuard), Files.readAllLines(session));
        assertEquals(List.of(laterGuard), Files.readAllLines(day));
    }

    private void startSession(long start) {
        liveDataService.setLiveStartTime(PLATFORM, STREAMER.getUid(), start);
        liveDataService.setLiveStatus(PLATFORM, STREAMER.getUid(), true);
    }

    private Path offairFile(Instant at) {
        return dir.resolve("offair/" + PLATFORM + "-" + STREAMER.getUid())
                .resolve(at.atZone(ZoneOffset.UTC).toLocalDate() + ".jsonl");
    }

    private void sendGiftAndBox(Instant at) {
        var paid = new BilibiliPaidGiftEvent(STREAMER, user(2L), gift(5.0, 1), 5.0, at);
        paid.setCharged(3.0);
        aggregator.onPaidGift(paid);
        aggregator.onRandomGift(new BilibiliRandomGiftEvent(STREAMER, user(3L),
                gift(9.0, 1), gift(6.0, 1), 9.0, 6.0, at));
    }

    private Path finishAndPurgeOldSession(Instant now) {
        properties.getLive().setDetailRetentionDays(1);
        Instant end = now.minus(Duration.ofDays(5));
        long start = end.minusSeconds(3600).toEpochMilli();
        startSession(start);
        var history = new LiveRoomInfoHistory(new NovaStateStore(properties));
        var archiver = new LiveSessionDetailArchiver(liveDataService, history, details);
        new NovaDefaultLiveOffEventListener(liveDataService, new LiveSessionArchive(properties),
                new LiveInterventionTracker(), history, archiver)
                .onLiveOffEvent(new LiveOffEvent(PLATFORM, STREAMER, end));
        Path old = dir.resolve("details/" + PLATFORM + "-" + STREAMER.getUid() + "-" + start);
        assertTrue(Files.isRegularFile(old.resolve("detail.json")));
        assertFalse(liveDataService.getLiveStatus(PLATFORM, STREAMER.getUid()).orElseThrow());
        assertEquals(start, liveDataService.getLiveStartTime(PLATFORM, STREAMER.getUid()).orElseThrow());
        details = new LiveDetailArchive(properties);
        details.start();
        assertFalse(Files.exists(old));
        return old;
    }

    @Test
    void offairPurchasesSurviveAnotherStartupAfterSessionExpiry() throws Exception {
        Instant at = Instant.now();
        Path old = finishAndPurgeOldSession(at);
        long savedStart = liveDataService.getLiveStartTime(PLATFORM, STREAMER.getUid()).orElseThrow();
        properties.getLive().setSaveLiveData(true);
        liveDataService.onContextClosedEvent();
        liveDataService = new DefaultLiveDataService(properties);
        liveDataService.onApplicationReadyEvent();
        try {
            aggregator = new BilibiliLiveStatsAggregator(liveDataService, details);
            assertEquals(savedStart, liveDataService.getLiveStartTime(PLATFORM, STREAMER.getUid()).orElseThrow());
            assertFalse(liveDataService.getLiveStatus(PLATFORM, STREAMER.getUid()).orElseThrow());
            aggregator.onCaptain(renewal(at));
            sendGiftAndBox(at);
            Path day = offairFile(at);
            assertTrue(Files.isRegularFile(day), "旧场清理后的三笔付费流水应写入当天的场外文件");
            assertFalse(Files.exists(old));
            var lines = Files.readAllLines(day);
            assertEquals(List.of("guard", "gift", "box"), lines.stream()
                    .map(line -> JSON.parseObject(line).getString("t")).toList());
            new LiveDetailArchive(properties).start();
            assertEquals(lines, Files.readAllLines(day));
        } finally {
            liveDataService.onContextClosedEvent();
        }
    }

    @Test
    void offlineChatAndFollowCannotRecreateExpiredSession() throws Exception {
        Instant at = Instant.now();
        Path old = finishAndPurgeOldSession(at);
        aggregator = new BilibiliLiveStatsAggregator(liveDataService, details);
        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, user(2L), "晚上好", "晚上好"));
        aggregator.onFollow(new BilibiliFollowEvent(STREAMER, user(2L), at));
        aggregator.onSuperChat(new BilibiliSuperChatEvent(STREAMER, user(3L), "感谢", 30.0));
        assertFalse(Files.exists(old), "场外弹幕、关注和醒目留言不应重建旧场目录");
        assertFalse(Files.exists(dir.resolve("offair")));
        aggregator.onCaptain(renewal(at));
        assertEquals(List.of("guard"), Files.readAllLines(offairFile(at)).stream()
                .map(line -> JSON.parseObject(line).getString("t")).toList());
        assertFalse(Files.exists(old));
    }

    @Test
    void unsealedSessionStillAcceptsRowsAfterLiveOff() {
        Instant at = Instant.now();
        long start = at.minusSeconds(3600).toEpochMilli();
        startSession(start);
        aggregator.onCaptain(renewal(at));
        liveDataService.setLiveStatus(PLATFORM, STREAMER.getUid(), false);
        aggregator.onFollow(new BilibiliFollowEvent(STREAMER, user(2L), at));
        aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, user(2L), "再见", "再见"));
        sendGiftAndBox(at);
        assertEquals(List.of("guard", "follow", "gift", "box"), details.readEvents(PLATFORM, STREAMER.getUid(), start)
                .stream().map(row -> row.get("t")).toList());
        assertEquals(List.of("再见"), details.readDanmu(PLATFORM, STREAMER.getUid(), start)
                .stream().map(DanmuRecord::text).toList());
        assertFalse(Files.exists(dir.resolve("offair")));
    }

    @Test
    void giftsAndBoxesUseTheSameRowsAcrossSealAndReopen() throws Exception {
        Instant at = Instant.parse("2026-08-10T12:00:00Z");
        long uid = STREAMER.getUid();
        long start = at.minusSeconds(60).toEpochMilli();
        startSession(start);
        sendGiftAndBox(at);
        Path session = dir.resolve("details/" + PLATFORM + "-" + uid + "-" + start + "/events.jsonl");
        var liveRows = Files.readAllLines(session);
        assertEquals(List.of("gift", "box"), liveRows.stream().map(line -> JSON.parseObject(line).getString("t")).toList());
        assertEquals(3.0, JSON.parseObject(liveRows.get(0)).getDouble("pay"));
        assertEquals(-3.0, JSON.parseObject(liveRows.get(1)).getDouble("pft"));
        assertFalse(Files.exists(dir.resolve("offair")));

        liveDataService.setLiveStatus(PLATFORM, uid, false);
        var history = new LiveRoomInfoHistory(new NovaStateStore(properties));
        new LiveSessionDetailArchiver(liveDataService, history, details)
                .store(PLATFORM, STREAMER, start, at.toEpochMilli(), 60, Map.of(), Map.of(), Long.MAX_VALUE);
        sendGiftAndBox(at);
        for (var stage : BilibiliPkBattleEvent.Stage.values()) {
            aggregator.onPkBattle(new BilibiliPkBattleEvent(STREAMER, 42L, 6, stage, 2,
                    10L, 20L, false, 20L, 0L, 1, 2, List.of(), at));
        }
        assertEquals(liveRows, Files.readAllLines(offairFile(at)));
        assertEquals(liveRows, Files.readAllLines(session));

        liveDataService.setLiveStatus(PLATFORM, uid, true);
        details.reopen(PLATFORM, uid, start);
        sendGiftAndBox(at);
        assertEquals(Stream.concat(liveRows.stream(), liveRows.stream()).toList(), Files.readAllLines(session));
        assertEquals(liveRows, Files.readAllLines(offairFile(at)));
    }

    private BilibiliCaptainEvent renewal(Instant at) {
        var renewal = new BilibiliCaptainEvent(STREAMER, user(1L), 138.0, 3, "月", at);
        renewal.setOperateType(GuardOperateType.RENEWAL);
        renewal.setCompanionDays(91);
        renewal.setCharged(388.0);
        return renewal;
    }

    @Test
    void purchasesWithoutStartOrAfterCutoffUseTheirUtcDates() throws Exception {
        Instant midnight = Instant.parse("2026-08-11T00:00:00Z");
        long uid = STREAMER.getUid();
        Path streamer = dir.resolve("offair/" + PLATFORM + "-" + uid);
        var paid = new BilibiliPaidGiftEvent(STREAMER, user(1L), gift(5.2, 2), 10.4, midnight.minusMillis(1));
        aggregator.onCaptain(renewal(midnight.minusMillis(1)));
        aggregator.onRandomGift(new BilibiliRandomGiftEvent(STREAMER, user(1L),
                gift(9.0, 1), gift(6.0, 1), 9.0, 6.0, midnight.minusMillis(1)));
        aggregator.onPaidGift(paid);
        aggregator.onFollow(new BilibiliFollowEvent(STREAMER, user(2L), midnight.minusMillis(1)));
        assertFalse(Files.exists(dir.resolve("details")));
        assertEquals(List.of("guard", "box", "gift"), Files.readAllLines(streamer.resolve("2026-08-10.jsonl")).stream()
                .map(line -> JSON.parseObject(line).getString("t")).toList());

        long start = midnight.minusSeconds(60).toEpochMilli();
        startSession(start);
        liveDataService.setLiveCollectionCutoff(PLATFORM, uid, midnight.minusMillis(1).toEpochMilli());
        aggregator.onRandomGift(new BilibiliRandomGiftEvent(STREAMER, user(1L),
                gift(9.9, 1), gift(6.6, 1), 9.9, 6.6, midnight));
        aggregator.onPaidGift(new BilibiliPaidGiftEvent(STREAMER, user(1L), gift(2.0, 1), 2.0, midnight));
        aggregator.onGovernor(new BilibiliGovernorEvent(STREAMER, user(2L), 19998.0, 1, "月", midnight));
        aggregator.onFollow(new BilibiliFollowEvent(STREAMER, user(2L), midnight));
        var rows = Files.readAllLines(streamer.resolve("2026-08-11.jsonl")).stream()
                .map(JSON::parseObject).toList();
        assertEquals(List.of("box", "gift", "guard"), rows.stream().map(row -> row.getString("t")).toList());
        assertEquals(midnight.toEpochMilli(), rows.get(0).getLongValue("at"));
        assertEquals(1, rows.get(2).getIntValue("lv"));
        assertTrue(details.readEvents(PLATFORM, uid, start).isEmpty());
        assertEquals(16.4, metric(BilibiliLiveMetric.GIFT_VALUE));
        assertEquals(1.0, metric(BilibiliLiveMetric.BOX_COUNT));
        assertEquals(414.0, metric(BilibiliLiveMetric.GUARD_VALUE));
    }

    @Test
    void invalidPlatformCannotCreateOffairArchive() {
        BilibiliCaptainEvent event = renewal(Instant.parse("2026-08-10T12:00:00Z"));
        event.setPlatform("invalid.platform");
        aggregator.onCaptain(event);
        assertFalse(Files.exists(dir.resolve("offair")));
    }

    private double metric(String name) {
        return liveDataService.getLiveMetric(PLATFORM, STREAMER.getUid(), name);
    }

    private int users(String name) {
        return liveDataService.getLiveMetricUserCount(PLATFORM, STREAMER.getUid(), name);
    }

    private UserInfo user(Long uid) {
        return new UserInfo(uid, "用户" + uid, null);
    }

    /**
     * 某位观众那条 guard 行里的一个数值字段；这一行或这个字段不存在时为 null
     */
    private Integer guardField(long startTime, long uid, String key) {
        return details.readEvents(PLATFORM, STREAMER.getUid(), startTime).stream()
                .filter(e -> "guard".equals(e.get("t")) && ((Number) e.get("uid")).longValue() == uid)
                .findFirst()
                .map(e -> e.get(key) == null ? null : ((Number) e.get(key)).intValue())
                .orElse(null);
    }

    private GiftInfo gift(double price, int count) {
        return new GiftInfo(1L, "礼物", price, count, null);
    }

    /**
     * 把要计分的十路事件各喂一遍，十张按人计分的表都走到
     * <p>
     * 发送者由 {@code sender} 按这一路的英文名造。某一路抛了异常不拦着后面几路，
     * 记下「哪一路：异常类名」交回，由调用方断言
     */
    private List<String> feedEveryScoredEvent(Function<String, UserInfo> sender) {
        Map<String, Runnable> feeds = new LinkedHashMap<>();
        feeds.put("弹幕", () -> aggregator.onDanmu(new BilibiliDanmuEvent(STREAMER, sender.apply("danmu"), "你好", "你好")));
        feeds.put("表情", () -> aggregator.onEmoji(new BilibiliEmojiEvent(STREAMER, sender.apply("emoji"),
                new org.frostnova.nova.core.model.EmojiInfo("1", "笑哭", "https://pic.example.invalid/e.png"))));
        feeds.put("付费礼物", () -> aggregator.onPaidGift(new BilibiliPaidGiftEvent(STREAMER, sender.apply("gift"), gift(5.2, 1), 5.2)));
        feeds.put("盲盒", () -> aggregator.onRandomGift(new BilibiliRandomGiftEvent(STREAMER, sender.apply("box"),
                gift(9.9, 1), gift(6.6, 1), 9.9, 6.6)));
        feeds.put("醒目留言", () -> aggregator.onSuperChat(new BilibiliSuperChatEvent(STREAMER, sender.apply("superchat"), "加油", 30.0)));
        feeds.put("舰长", () -> aggregator.onCaptain(new BilibiliCaptainEvent(STREAMER, sender.apply("captain"), 138.0, 1, "月")));
        feeds.put("提督", () -> aggregator.onCommander(new BilibiliCommanderEvent(STREAMER, sender.apply("commander"), 1998.0, 1, "月")));
        feeds.put("总督", () -> aggregator.onGovernor(new BilibiliGovernorEvent(STREAMER, sender.apply("governor"), 19998.0, 1, "月")));
        feeds.put("进房", () -> aggregator.onEnterRoom(new BilibiliEnterRoomEvent(STREAMER, sender.apply("enter"))));
        feeds.put("点赞", () -> aggregator.onLike(new BilibiliLikeEvent(STREAMER, sender.apply("like"))));

        List<String> thrown = new ArrayList<>();
        feeds.forEach((name, feed) -> {
            try {
                feed.run();
            } catch (RuntimeException e) {
                thrown.add(name + "：" + e.getClass().getSimpleName());
            }
        });
        return thrown;
    }

    /**
     * 有人被算进去的表：表名 → 人数
     */
    private Map<String, Integer> tablesWithViewers() {
        Map<String, Integer> counted = new LinkedHashMap<>();
        for (String table : USER_TABLES) {
            int viewers = users(table);
            if (viewers > 0) {
                counted.put(table, viewers);
            }
        }
        return counted;
    }

    /**
     * 榜上有人的表：表名 → 榜上各位的 uid
     */
    private Map<String, List<Long>> tablesWithRanking() {
        Map<String, List<Long>> ranked = new LinkedHashMap<>();
        for (String table : USER_TABLES) {
            List<Long> uids = liveDataService.getLiveUserRanking(PLATFORM, STREAMER.getUid(), table, 10).stream()
                    .map(UserScore::userUid)
                    .toList();
            if (!uids.isEmpty()) {
                ranked.put(table, uids);
            }
        }
        return ranked;
    }
}
