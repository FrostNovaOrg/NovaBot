package org.frostnova.nova.bilibili.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.bilibili.BilibiliPlatform;
import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.bilibili.exception.ResponseCodeException;
import org.frostnova.nova.bilibili.health.BilibiliRiskMetrics;
import org.frostnova.nova.bilibili.health.BilibiliAutoFollowHealthProbe;
import org.frostnova.nova.core.plugin.health.HealthStatus;
import org.frostnova.nova.bilibili.model.Cookies;
import org.frostnova.nova.bilibili.util.BilibiliApiUtil;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.alert.AlertService;
import org.frostnova.nova.core.alert.HealthAlertMonitor;
import org.frostnova.nova.core.plugin.health.HealthProbe;
import org.frostnova.nova.core.model.PushUser;
import org.frostnova.nova.core.plugin.data.TimelineWriter;
import org.frostnova.nova.core.util.HttpUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.TaskScheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Collection;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 自动关注
 * <p>
 * 不发起网络请求：关注列表翻页与关注操作由假接口给出，分页按请求里的 ps／pn 切，
 * 对已关注的账号再发关注回 22014，与平台一致。数的是真正打出去的翻页请求与关注请求。
 * uid 一律是占位值。
 */
@DisplayName("自动关注")
class BilibiliAutoFollowTest {
    private static final long LOGIN_UID = 90001L;

    private static final long OTHER_LOGIN_UID = 90002L;

    /**
     * 平台上已关注 60 个账号：默认每页 50 个，要翻两页
     */
    private static final List<Long> SIXTY_FOLLOWED = LongStream.rangeClosed(1001, 1060).boxed().toList();

    /**
     * 排在第 1 页的已关注主播
     */
    private static final long ON_PAGE_ONE = 1003L;

    /**
     * 排在第 2 页的已关注主播
     */
    private static final long ON_PAGE_TWO = 1055L;

    /**
     * 还没关注的主播
     */
    private static final long NOT_FOLLOWED = 2001L;

    private FakeRelationApi api;

    private BilibiliAccountService account;

    private AbstractDataSource dataSource;

    private BilibiliDynamicService service;

    private Runnable followTask;

    private Logger apiLogger;

    private Logger serviceLogger;

    private ListAppender<ILoggingEvent> logs;

    @BeforeEach
    void setUp() {
        api = new FakeRelationApi();
        api.following.addAll(SIXTY_FOLLOWED);

        account = mock(BilibiliAccountService.class);
        when(account.isLoggedIn()).thenReturn(true);
        when(account.getLoginUid()).thenReturn(LOGIN_UID);

        dataSource = mock(AbstractDataSource.class);
        configure(ON_PAGE_ONE, ON_PAGE_TWO);

        // 自动关注保持默认开启：调度器上挂两个任务，先动态轮询、后自动关注
        NovaBilibiliProperties properties = new NovaBilibiliProperties();
        TaskScheduler scheduler = mock(TaskScheduler.class);
        service = new BilibiliDynamicService(api, account, properties, event -> {
        }, scheduler, mock(BilibiliDynamicArchive.class));
        service.start(dataSource);

        ArgumentCaptor<Runnable> tasks = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler, times(2)).scheduleAtFixedRate(tasks.capture(), any(Duration.class));
        followTask = tasks.getAllValues().get(1);

        logs = new ListAppender<>();
        logs.start();
        apiLogger = (Logger) LoggerFactory.getLogger(BilibiliApiUtil.class);
        serviceLogger = (Logger) LoggerFactory.getLogger(BilibiliDynamicService.class);
        apiLogger.addAppender(logs);
        serviceLogger.addAppender(logs);
    }

    @AfterEach
    void tearDown() {
        apiLogger.detachAppender(logs);
        serviceLogger.detachAppender(logs);
    }

    @Test
    @DisplayName("关注列表第 2 页取失败：本轮一个都不补关注，排在第 2 页的已关注主播不会被再关注一遍")
    void secondPageFailureFollowsNobody() {
        api.failingPages.add(2);

        followTask.run();

        assertEquals(List.of(), api.followRequests,
                "关注列表没取全时不该发关注请求，实际发了 " + api.followRequests.size() + " 次: " + api.followRequests
                        + "，其中平台回「已经关注」" + api.alreadyFollowingReplies + " 次");
        assertTrue(warnContaining("本轮不补关注") != null,
                "没取全要写一条 WARN 说明本轮不补关注，实际日志: " + messages());
    }

    @Test
    @DisplayName("关注列表第 2 页少了 list 字段：按取不全处理，本轮一个都不补关注")
    void secondPageMissingListFollowsNobody() {
        // 抓的用户故障：接口某一页少了 list 字段时当成了「翻到底了」，残表交给自动关注去比，
        // 排在没取到那几页里的已关注主播被当成没关注，又关注一遍
        api.listlessPages.add(2);

        followTask.run();

        assertEquals(List.of(), api.followRequests,
                "缺 list 那一页就是取不全，不该拿残表去比再发关注请求，实际发了 "
                        + api.followRequests.size() + " 次: " + api.followRequests
                        + "，其中平台回「已经关注」" + api.alreadyFollowingReplies + " 次");
        assertTrue(warnContaining("本轮不补关注") != null,
                "缺 list 要走「未能取得完整的关注列表, 本轮不补关注」那条路，实际日志: " + messages());
    }

    @Test
    @DisplayName("关注列表第 1 页就取失败：不当作一个都没关注，本轮不补关注")
    void firstPageFailureFollowsNobody() {
        api.failingPages.add(1);

        followTask.run();

        assertEquals(List.of(), api.followRequests,
                "第 1 页取失败时不该发关注请求，实际发了 " + api.followRequests.size() + " 次: " + api.followRequests
                        + "，其中平台回「已经关注」" + api.alreadyFollowingReplies + " 次");
    }

    @Test
    @DisplayName("登录账号 uid 暂时取不到：不拿空表去比，本轮不拉关注列表也不补关注")
    void unknownLoginUidFollowsNobody() {
        when(account.getLoginUid()).thenReturn(null);

        followTask.run();

        assertEquals(List.of(), api.followRequests,
                "取不到登录账号时不该发关注请求，实际发了 " + api.followRequests.size() + " 次: " + api.followRequests);
        assertEquals(List.of(), api.pageRequests, "取不到登录账号时不该翻关注列表，实际翻了: " + api.pageRequests);
    }

    @Test
    @DisplayName("登录凭据暂未确认：安静跳过且只记一行说明；uid 补上后下一轮照常取关注列表")
    void unconfirmedLoginPausesFollowQuietly() {
        // 抓的用户故障：重启撞上网络抖动、凭据按已登录保留时，自动关注每 30 秒记一条
        // 「未能取得完整的关注列表」，新配的主播也不关注——它只是还没拿到账号身份，
        // 该安静等确认，而不是逐轮报一遍取不到
        when(account.getLoginUid()).thenReturn(null);
        followTask.run();
        followTask.run();
        followTask.run();

        assertEquals(List.of(), api.pageRequests, "uid 未知时不该翻关注列表, 实际翻了: " + api.pageRequests);
        assertEquals(List.of(), api.followRequests, "uid 未知时不该发关注请求, 实际发了: " + api.followRequests);
        assertTrue(warnContaining("未能取得完整的关注列表") == null,
                "uid 未知不该逐轮记警告, 实际日志: " + messages());

        List<String> notices = messages().stream()
                .filter(message -> message.contains("暂未确认"))
                .toList();
        assertEquals(1, notices.size(), "只在进这个状态时记一行说明, 实际: " + messages());

        // uid 补上后（补问或复检拿到账号身份），下一轮照常取关注列表、照常补关注
        when(account.getLoginUid()).thenReturn(LOGIN_UID);
        followTask.run();

        assertEquals(List.of(1, 2), api.pageRequests, "uid 补上后下一轮应照常翻关注列表, 实际: " + api.pageRequests);
    }

    @Test
    @DisplayName("推送名单没变：下一轮不再拉关注列表")
    void unchangedRosterDoesNotRefetch() {
        followTask.run();
        followTask.run();

        assertEquals(List.of(1, 2), api.pageRequests,
                "名单没变时两轮合起来只该翻一遍关注列表（两页），实际翻页: " + api.pageRequests);
    }

    @Test
    @DisplayName("推送名单里新加了主播：下一轮就拉关注列表，只关注新加的这一位")
    void newStreamerIsFollowedNextRound() {
        configure(ON_PAGE_ONE);
        followTask.run();

        configure(ON_PAGE_ONE, NOT_FOLLOWED);
        followTask.run();

        assertEquals(List.of(1, 2, 1, 2), api.pageRequests, "新加主播后下一轮应重新翻关注列表，实际翻页: " + api.pageRequests);
        assertEquals(List.of(NOT_FOLLOWED), api.followRequests, "只该关注新加的主播，实际: " + api.followRequests);
    }

    @Test
    @DisplayName("推送名单里新加了主播：补拉过一遍之后名单没再变，再下一轮不再拉关注列表")
    void addedStreamerIsNotRefetchedAgain() {
        configure(ON_PAGE_ONE);
        followTask.run();

        configure(ON_PAGE_ONE, NOT_FOLLOWED);
        followTask.run();
        followTask.run();

        assertEquals(List.of(1, 2, 1, 2), api.pageRequests,
                "新加主播后只该补翻一遍关注列表，之后名单没变就不该再翻，实际翻页: " + api.pageRequests);
    }

    @Test
    @DisplayName("关注列表取失败后：下一轮照样再拉，取全了才补关注，已关注的不重复关注")
    void failedFetchRetriesNextRound() {
        configure(ON_PAGE_ONE, NOT_FOLLOWED);
        api.failingPages.add(1);
        followTask.run();

        api.failingPages.clear();
        followTask.run();

        assertEquals(List.of(NOT_FOLLOWED), api.followRequests,
                "取全之后只该关注没关注的那位，实际: " + api.followRequests
                        + "，其中平台回「已经关注」" + api.alreadyFollowingReplies + " 次");
    }

    @Test
    @DisplayName("换了登录账号：下一轮重新拉新账号的关注列表")
    void switchedAccountRefetches() {
        followTask.run();

        when(account.getLoginUid()).thenReturn(OTHER_LOGIN_UID);
        followTask.run();

        assertTrue(api.listedAccounts.contains(OTHER_LOGIN_UID),
                "换号后应翻新账号的关注列表，实际翻过的账号: " + api.listedAccounts);
    }

    @Test
    @DisplayName("换了登录账号：新账号的关注列表拉过一遍之后，再下一轮不再拉")
    void switchedAccountIsNotRefetchedAgain() {
        followTask.run();

        when(account.getLoginUid()).thenReturn(OTHER_LOGIN_UID);
        followTask.run();
        followTask.run();

        assertEquals(List.of(1, 2, 1, 2), api.pageRequests,
                "换号后只该把新账号的关注列表翻一遍，之后不该再翻，实际翻页: " + api.pageRequests);
    }

    @Test
    @DisplayName("名单不变时关注列表每小时复核一次：不满一小时不拉，满一小时拉，在平台上被取消的关注会补上")
    void rechecksHourly() {
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        service.followConfiguredUps(start);
        assertEquals(List.of(1, 2), api.pageRequests, "首轮应翻一遍关注列表，实际: " + api.pageRequests);

        api.following.remove(Long.valueOf(ON_PAGE_ONE));

        service.followConfiguredUps(start.plus(Duration.ofMinutes(59)).plusSeconds(59));
        assertEquals(List.of(1, 2), api.pageRequests, "不满一小时不该再翻，实际: " + api.pageRequests);
        assertEquals(List.of(), api.followRequests, "不满一小时不该补关注，实际: " + api.followRequests);

        service.followConfiguredUps(start.plus(Duration.ofHours(1)));
        assertEquals(List.of(1, 2, 1, 2), api.pageRequests, "满一小时应复核一遍，实际: " + api.pageRequests);
        assertEquals(List.of(ON_PAGE_ONE), api.followRequests, "复核发现被取消的关注应补上，实际: " + api.followRequests);
    }

    @Test
    @DisplayName("每小时复核时关注列表取失败：不等下一个小时，下一轮照样再拉")
    void failedRecheckRetriesNextRound() {
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        service.followConfiguredUps(start);

        api.failingPages.add(1);
        Instant recheck = start.plus(Duration.ofHours(1));
        service.followConfiguredUps(recheck);

        api.failingPages.clear();
        service.followConfiguredUps(recheck.plusSeconds(30));

        assertEquals(List.of(1, 2, 1, 1, 2), api.pageRequests,
                "复核取失败后下一轮应重新翻关注列表，不该等满下一个小时，实际翻页: " + api.pageRequests);
    }

    @Test
    @DisplayName("删掉再加回的主播，账号已不关注他：不满一小时这一轮就补关注，不等复核")
    void removedThenReaddedIsFollowedWithinTheHour() {
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        configure(ON_PAGE_ONE, ON_PAGE_TWO);
        service.followConfiguredUps(start);

        configure(ON_PAGE_ONE);
        service.followConfiguredUps(start.plusSeconds(30));

        api.following.remove(Long.valueOf(ON_PAGE_TWO));

        configure(ON_PAGE_ONE, ON_PAGE_TWO);
        service.followConfiguredUps(start.plusSeconds(60));

        assertAll(
                () -> assertEquals(List.of(1, 2, 1, 2), api.pageRequests,
                        "删掉再加回后这一轮应重新翻关注列表，实际翻页: " + api.pageRequests),
                () -> assertEquals(List.of(ON_PAGE_TWO), api.followRequests,
                        "加回的这位账号已不关注，这一轮应补关注，实际: " + api.followRequests));
    }

    @Test
    @DisplayName("推送名单全部删光再加回，账号已不关注他：不满一小时这一轮就补关注")
    void emptiedThenReaddedIsFollowedWithinTheHour() {
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        configure(ON_PAGE_ONE, ON_PAGE_TWO);
        service.followConfiguredUps(start);

        configure();
        service.followConfiguredUps(start.plusSeconds(30));

        api.following.remove(Long.valueOf(ON_PAGE_TWO));

        configure(ON_PAGE_ONE, ON_PAGE_TWO);
        service.followConfiguredUps(start.plusSeconds(60));

        assertAll(
                () -> assertEquals(List.of(1, 2, 1, 2), api.pageRequests,
                        "全部删光再加回后这一轮应重新翻关注列表，实际翻页: " + api.pageRequests),
                () -> assertEquals(List.of(ON_PAGE_TWO), api.followRequests,
                        "加回的这位账号已不关注，这一轮应补关注，实际: " + api.followRequests));
    }

    @Test
    @DisplayName("关注时平台回「已经关注」：记为已关注，不记错误")
    void alreadyFollowingIsNotAnError() {
        configure(NOT_FOLLOWED);
        // 关注列表还没刷出这一位，平台上其实已经关注了
        api.hiddenFromList.add(NOT_FOLLOWED);

        followTask.run();

        assertEquals(List.of(NOT_FOLLOWED), api.followRequests, "应发一次关注请求，实际: " + api.followRequests);
        List<String> errors = logs.list.stream()
                .filter(event -> event.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
        assertEquals(List.of(), errors, "平台回「已经关注」不该记 ERROR，实际: " + errors);
        assertTrue(messages().stream().anyMatch(message -> message.contains("已在关注")),
                "应写明这一位已在关注中，实际日志: " + messages());
    }

    @Test
    @DisplayName("主播用自己的账号登录：自动关注跳过自己，健康栏正常，换号后也只说明一次")
    void loginAccountIsNeverFollowed() {
        // 抓的用户故障：主播拿自己的号登录时，自动关注每小时去关注自己、健康栏误报关注不了。
        configure(LOGIN_UID, NOT_FOLLOWED);
        BilibiliAutoFollowHealthProbe probe = new BilibiliAutoFollowHealthProbe(service);
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        when(account.getLoginUid()).thenReturn(null);
        service.followConfiguredUps(start);
        when(account.getLoginUid()).thenReturn(LOGIN_UID);
        api.failingPages.add(1);
        service.followConfiguredUps(start.plusSeconds(30));
        service.followConfiguredUps(start.plusSeconds(60));
        assertEquals(1, messages().stream().filter(m -> m.equals(
                "INFO 推送用户里有登录账号自己，自动关注跳过")).count(), "关注列表暂时取不到时也不能重复说明");
        api.failingPages.clear();
        service.followConfiguredUps(start.plusSeconds(90));
        for (int hour = 1; hour <= 24; hour++) {
            service.followConfiguredUps(start.plusSeconds(90).plus(Duration.ofHours(hour)));
        }
        assertEquals(List.of(NOT_FOLLOWED), api.followRequests, "只能关注另一位主播，不能请求关注登录账号自己");
        assertEquals(HealthStatus.ok("正常"), probe.check(), "健康栏不能误报登录账号自己关注不了");
        assertTrue(service.getFollowRejections().isEmpty(), "不能记下登录账号自己的关注失败");
        assertEquals(1, messages().stream().filter(m -> m.equals(
                "INFO 推送用户里有登录账号自己，自动关注跳过")).count(), "每小时复核不能重复说明跳过自己");

        configure(OTHER_LOGIN_UID, NOT_FOLLOWED);
        api.selfUid = OTHER_LOGIN_UID;
        api.following.remove(NOT_FOLLOWED);
        when(account.getLoginUid()).thenReturn(OTHER_LOGIN_UID);
        Instant switchedAt = start.plus(Duration.ofHours(24)).plusSeconds(120);
        service.followConfiguredUps(switchedAt);
        service.followConfiguredUps(switchedAt.plus(Duration.ofHours(1)));
        assertEquals(List.of(NOT_FOLLOWED, NOT_FOLLOWED), api.followRequests, "换号后仍只关注另一位主播");
        assertEquals(HealthStatus.ok("正常"), probe.check(), "换号后健康栏也不能误报自己");
        assertEquals(2, messages().stream().filter(m -> m.equals(
                "INFO 推送用户里有登录账号自己，自动关注跳过")).count(), "换号后也只能说明一次");

        // 只有自己且关注列表暂时不可用时，也应跳过，不刷说明或健康告警。
        configure(OTHER_LOGIN_UID);
        api.failingPages.add(1);
        service.followConfiguredUps(switchedAt.plus(Duration.ofHours(2)));
        service.followConfiguredUps(switchedAt.plus(Duration.ofHours(3)));
        assertEquals(List.of(NOT_FOLLOWED, NOT_FOLLOWED), api.followRequests);
        assertEquals(HealthStatus.ok("正常"), probe.check());
        assertEquals(2, messages().stream().filter(m -> m.contains("自动关注跳过")).count());
    }

    @Test
    @DisplayName("B 站明确拒绝：每小时跳过，满 24 小时只再试一次，重复拒绝不再报错误")
    void businessRejectionRetriesDaily() {
        // 抓的用户故障：隐私设置禁止关注时，每小时发注定失败的请求并报 ERROR。
        configure(NOT_FOLLOWED);
        api.followFailure = new ResponseCodeException(22002, "因对方隐私设置，你还不能关注");
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        service.followConfiguredUps(start);
        for (int hour = 1; hour < 24; hour++) {
            service.followConfiguredUps(start.plus(Duration.ofHours(hour)));
        }
        assertEquals(List.of(NOT_FOLLOWED), api.followRequests, "明确拒绝后 24 小时内不能再发关注");
        service.followConfiguredUps(start.plus(Duration.ofHours(24)));
        service.followConfiguredUps(start.plus(Duration.ofHours(24)).plusSeconds(30));
        assertEquals(List.of(NOT_FOLLOWED, NOT_FOLLOWED), api.followRequests, "满 24 小时只应再试一次");
        assertEquals(0, logs.list.stream().filter(e -> e.getLevel() == Level.ERROR).count(), "明确拒绝不应报 ERROR");
        assertEquals(1, logs.list.stream().filter(e -> e.getLevel() == Level.WARN).count(), "相同原话只在首次 WARN");
        assertTrue(messages().stream().anyMatch(m -> m.startsWith("INFO") && m.contains("还不能关注")),
                "每日重试的相同拒绝应记 INFO");
        String warning = warnContaining("还不能关注");
        assertTrue(warning.contains("主播2001") && warning.contains("动态因此推不出来")
                && warning.contains("直播推送不受影响") && warning.contains("24 小时"), "首次 WARN 应说清影响和重试时间");
        for (int hour = 25; hour < 48; hour++) {
            service.followConfiguredUps(start.plus(Duration.ofHours(hour)));
        }
        assertEquals(List.of(NOT_FOLLOWED, NOT_FOLLOWED), api.followRequests, "再次被拒后仍须再等 24 小时");
        api.followFailure = new ResponseCodeException(22002, "对方暂不允许关注");
        service.followConfiguredUps(start.plus(Duration.ofHours(48)));
        assertEquals(2, logs.list.stream().filter(e -> e.getLevel() == Level.WARN).count(), "B 站原话变化应再 WARN");
    }

    @Test
    @DisplayName("网络失败：下一小时补关注，不等待一天")
    void networkFailureRetriesHourly() {
        // 抓的用户故障：暂时断网也被当成明确拒绝，让新主播等一天才补关注。
        configure(NOT_FOLLOWED);
        api.followFailure = new IllegalStateException("请求超时");
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        service.followConfiguredUps(start);
        api.followFailure = null;
        service.followConfiguredUps(start.plus(Duration.ofMinutes(59)));
        assertEquals(List.of(NOT_FOLLOWED), api.followRequests, "网络失败仍按每小时复核");
        service.followConfiguredUps(start.plus(Duration.ofHours(1)));
        assertEquals(List.of(NOT_FOLLOWED, NOT_FOLLOWED), api.followRequests, "网络恢复后下一小时就应补关注");
        assertTrue(api.following.contains(NOT_FOLLOWED), "下一小时应成功关注");
    }

    @Test
    @DisplayName("换登录账号：立即补关注，不沿用旧账号的拒绝记录")
    void switchedAccountClearsRejection() {
        // 抓的用户故障：换成能关注的账号后，仍被旧账号的每日重试限制跳过。
        configure(NOT_FOLLOWED);
        api.followFailure = new ResponseCodeException(22002, "因对方隐私设置，你还不能关注");
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        service.followConfiguredUps(start);
        api.followFailure = null;
        when(account.getLoginUid()).thenReturn(OTHER_LOGIN_UID);
        service.followConfiguredUps(start.plusSeconds(30));
        assertEquals(List.of(NOT_FOLLOWED, NOT_FOLLOWED), api.followRequests, "换号后立即补关注，不能沿用拒绝记录");
        assertTrue(api.following.contains(NOT_FOLLOWED), "新账号应关注成功");
    }

    @Test
    @DisplayName("健康栏：点名关注不了的主播并写 B 站原话，成功或已关注后恢复正常")
    void rejectionHealthNamesStreamerAndRecovers() {
        // 抓的用户故障：动态一直推不出来，健康栏却正常，或关注成功后仍报降级。
        configure(NOT_FOLLOWED);
        api.followFailure = new ResponseCodeException(22002, "因对方隐私设置，你还不能关注");
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        service.followConfiguredUps(start);
        BilibiliAutoFollowHealthProbe probe = new BilibiliAutoFollowHealthProbe(service);
        int requestCount = api.followRequests.size() + api.pageRequests.size();
        HealthStatus status = probe.check();
        assertEquals(HealthStatus.Level.DEGRADED, status.level(), "关注不了时健康栏必须降级");
        assertEquals(Map.of("2001", "主播2001：因对方隐私设置，你还不能关注"), status.members(), "健康栏须点名并保留 B 站原话");
        assertEquals("账号关注不了这几位，他们的动态推不出来，直播推送不受影响", status.memberCondition());
        assertEquals("常见原因是主播把这个账号拉黑或移出了粉丝，或者改了隐私设置；NovaBot 每天会自动再试；"
                + "能做的只有换一个能关注他的账号登录，或者请主播调整设置。", status.advice(),
                "建议须说明常见原因和可做的事，不能断言账号已被拉黑");
        System.out.println("summary=" + status.summary());
        System.out.println("advice=" + status.advice());
        System.out.println("memberCondition=" + status.memberCondition());
        System.out.println("members=" + status.members());
        assertEquals(requestCount, api.followRequests.size() + api.pageRequests.size(), "健康探针不能打网络");
        BilibiliDynamicService.FollowRejection rejection = service.getFollowRejections().get(NOT_FOLLOWED);
        assertEquals(22002, rejection.code());
        assertEquals(start, rejection.failedAt());

        api.followFailure = null;
        service.followConfiguredUps(start.plus(Duration.ofHours(24)));
        assertEquals(HealthStatus.ok("正常"), probe.check(), "关注成功后应恢复正常");

        api.following.remove(NOT_FOLLOWED);
        api.followFailure = new ResponseCodeException(22002, "因对方隐私设置，你还不能关注");
        service.followConfiguredUps(start.plus(Duration.ofHours(25)));
        api.followFailure = null;
        api.hiddenFromList.add(NOT_FOLLOWED);
        service.followConfiguredUps(start.plus(Duration.ofHours(49)));
        assertEquals(HealthStatus.ok("正常"), probe.check(), "已在关注中也应清掉拒绝记录");

        api.hiddenFromList.clear();
        api.followFailure = new ResponseCodeException(22002, "因对方隐私设置，你还不能关注");
        service.followConfiguredUps(start.plus(Duration.ofHours(50)));
        api.followFailure = null;
        api.following.add(NOT_FOLLOWED);
        service.followConfiguredUps(start.plus(Duration.ofHours(51)));
        assertEquals(HealthStatus.ok("正常"), probe.check(), "关注列表确认已关注时也应清掉记录");
    }

    @Test
    @DisplayName("补关注被拒：告警点名、不逐小时重发，新增被拒主播单独告警，关注成功后通知恢复")
    @SuppressWarnings("unchecked")
    void rejectedRefollowAlertsOnceAndRecovers() {
        // 抓的用户故障：主播把账号拉黑（补关注被拒）后没有告警，或者每小时重发一条。
        configure(ON_PAGE_ONE);
        BilibiliAutoFollowHealthProbe probe = new BilibiliAutoFollowHealthProbe(service);
        ObjectProvider<HealthProbe> probes = mock(ObjectProvider.class);
        when(probes.orderedStream()).thenAnswer(invocation -> List.<HealthProbe>of(probe).stream());
        List<String> alerts = new ArrayList<>();
        AlertService alertService = mock(AlertService.class, invocation -> {
            if (invocation.getMethod().getName().equals("alert")) {
                alerts.add(invocation.<String>getArgument(1) + "\n" + invocation.<String>getArgument(2));
            } else if (invocation.getMethod().getName().equals("alertMembers")) {
                Map<String, String> members = invocation.getArgument(0);
                Function<Collection<String>, String> content = invocation.getArgument(2);
                alerts.add(invocation.<String>getArgument(1) + "\n" + content.apply(members.values()));
            }
            return null;
        });
        HealthAlertMonitor monitor = new HealthAlertMonitor(probes, alertService, TimelineWriter.NONE);
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        service.followConfiguredUps(start);
        monitor.check();
        assertEquals(List.of(), alerts, "已经关注时不能误报告警");

        // 模拟平台取消已有关注，随后补关注被拒；拒绝原因本身不能证明被拉黑。
        api.following.remove(Long.valueOf(ON_PAGE_ONE));
        String reason = "因对方隐私设置，你还不能关注";
        api.followFailure = new ResponseCodeException(22002, reason);
        service.followConfiguredUps(start.plus(Duration.ofHours(1)));
        monitor.check();
        assertEquals(1, alerts.size(), "补关注被拒后必须发出且只发出一条告警");
        assertTrue(alerts.get(0).contains("NovaBot 异常告警：哔哩哔哩自动关注"));
        assertTrue(alerts.get(0).contains("主播1003：" + reason), "告警必须点名并保留 B 站原话");
        assertTrue(alerts.get(0).contains(probe.check().advice()), "告警须附上探针的处理建议");
        for (int hour = 2; hour <= 4; hour++) {
            service.followConfiguredUps(start.plus(Duration.ofHours(hour)));
            monitor.check();
        }
        assertEquals(1, alerts.size(), "未变化的拒绝不能每小时重发告警");

        configure(ON_PAGE_ONE, NOT_FOLLOWED);
        service.followConfiguredUps(start.plus(Duration.ofHours(4)).plusSeconds(30));
        monitor.check();
        assertEquals(2, alerts.size(), "第一位未恢复时，新增被拒主播应再发一条告警");
        assertTrue(alerts.get(1).contains("新增异常成员：主播2001：" + reason));
        assertFalse(alerts.get(1).contains("主播1003"), "新增成员告警只点名第二位主播");
        assertTrue(alerts.get(1).contains(probe.check().memberCondition()));
        assertTrue(alerts.get(1).contains(probe.check().advice()));
        System.out.println("additionalMemberAlert=" + alerts.get(1));
        monitor.check();
        assertEquals(2, alerts.size(), "新增成员的拒绝也不能重复告警");

        api.followFailure = null;
        service.followConfiguredUps(start.plus(Duration.ofHours(29)));
        assertEquals(HealthStatus.ok("正常"), probe.check(), "关注成功后探针恢复正常");
        monitor.check();
        assertEquals(3, alerts.size(), "关注成功后必须再发一条恢复通知");
        assertEquals("NovaBot 状态恢复：哔哩哔哩自动关注\n正常", alerts.get(2));
        monitor.check();
        assertEquals(3, alerts.size(), "恢复通知也只发一次");
    }

    @Test
    @DisplayName("删掉或停用主播：健康栏清掉记录，加回后立即补关注，无名主播显示 uid")
    void removedOrDisabledStreamerClearsRejection() {
        // 抓的用户故障：删掉、停用后健康栏还点名，加回时又被旧记录跳过。
        BilibiliAutoFollowHealthProbe probe = new BilibiliAutoFollowHealthProbe(service);
        Instant start = Instant.parse("2026-01-01T00:00:00Z");
        for (boolean disabled : List.of(false, true)) {
            configure(NOT_FOLLOWED);
            dataSource.getUsers(BilibiliPlatform.BILIBILI.id()).get(0).setUname(null);
            api.followFailure = new ResponseCodeException(22002, "因对方隐私设置，你还不能关注");
            service.followConfiguredUps(start);
            assertEquals(Map.of("2001", "uid 2001：因对方隐私设置，你还不能关注"), probe.check().members(), "无名主播应显示 uid");
            if (disabled) {
                dataSource.getUsers(BilibiliPlatform.BILIBILI.id()).get(0).setEnabled(false);
            } else {
                configure();
            }
            when(account.isLoggedIn()).thenReturn(false);
            service.followConfiguredUps(start.plusSeconds(30));
            assertEquals(HealthStatus.ok("正常"), probe.check(), "删掉或停用后健康栏应清掉记录");
            when(account.isLoggedIn()).thenReturn(true);
            int attempts = api.followRequests.size();
            configure(NOT_FOLLOWED);
            service.followConfiguredUps(start.plusSeconds(60));
            assertEquals(attempts + 1, api.followRequests.size(), "加回后立即补关注");
            configure();
            service.followConfiguredUps(start.plusSeconds(90));
            start = start.plus(Duration.ofHours(1));
        }
    }

    @Test
    @DisplayName("关注接口：结果区分成功、已关注、业务拒绝和其他失败，公开旧方法仍不抛且失败报 ERROR")
    void followResultAndLegacyContract() {
        // 抓的用户故障：自动关注认不出明确拒绝，或原有插件调用失败时意外抛异常。
        assertEquals(BilibiliApiUtil.FollowOutcome.SUCCESS, api.followUpWithResult(NOT_FOLLOWED).outcome());
        assertEquals(BilibiliApiUtil.FollowOutcome.ALREADY_FOLLOWING, api.followUpWithResult(NOT_FOLLOWED).outcome());
        api.followFailure = new ResponseCodeException(22002, "因对方隐私设置，你还不能关注");
        BilibiliApiUtil.FollowResult result = api.followUpWithResult(NOT_FOLLOWED);
        assertEquals(BilibiliApiUtil.FollowOutcome.BUSINESS_ERROR, result.outcome(), "业务拒绝必须可识别");
        assertEquals(22002, result.code());
        assertEquals("因对方隐私设置，你还不能关注", result.message(), "必须保留 B 站原话");
        api.followUp(NOT_FOLLOWED);
        assertTrue(messages().contains("ERROR 关注 uid 2001 失败: 接口返回错误代码 22002: 因对方隐私设置，你还不能关注"), "旧方法仍须 ERROR 且不抛");
        api.followFailure = new IllegalStateException("请求超时");
        assertEquals(BilibiliApiUtil.FollowOutcome.FAILURE, api.followUpWithResult(NOT_FOLLOWED).outcome());
        api.followUp(NOT_FOLLOWED);
        assertTrue(messages().contains("ERROR 关注 uid 2001 失败: 请求超时"));
        api.setCookies(new Cookies());
        api.followUp(NOT_FOLLOWED);
        assertTrue(messages().contains("ERROR 未登录, 无法关注 uid 2001"));
        int requests = api.followRequests.size();
        api.followUp(null);
        assertEquals(requests, api.followRequests.size(), "null uid 不应发请求");
        assertEquals(BilibiliApiUtil.FollowOutcome.FAILURE, api.followUpWithResult(null).outcome());
        assertEquals(BilibiliApiUtil.FollowOutcome.FAILURE, api.followUpWithResult(NOT_FOLLOWED).outcome());
    }

    private void configure(long... uids) {
        List<PushUser> users = new ArrayList<>();
        for (long uid : uids) {
            PushUser user = new PushUser();
            user.setUid(uid);
            user.setUname("主播" + uid);
            user.setPlatform(BilibiliPlatform.BILIBILI.id());
            users.add(user);
        }
        when(dataSource.getUsers(anyString())).thenReturn(users);
    }

    private String warnContaining(String keyword) {
        return logs.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains(keyword))
                .findFirst()
                .orElse(null);
    }

    private List<String> messages() {
        return logs.list.stream().map(event -> event.getLevel() + " " + event.getFormattedMessage()).toList();
    }

    /**
     * 假接口：只认关注列表翻页与关注操作两路，别的请求一律判错
     */
    private static final class FakeRelationApi extends BilibiliApiUtil {
        private static final Pattern VMID = Pattern.compile("[?&]vmid=(\\d+)");

        private static final Pattern PAGE_SIZE = Pattern.compile("[?&]ps=(\\d+)");

        private static final Pattern PAGE = Pattern.compile("[?&]pn=(\\d+)");

        /**
         * 平台上已关注、且关注列表里查得到的账号，按列表先后排
         */
        final List<Long> following = new ArrayList<>();

        /**
         * 平台上已关注、但关注列表还没刷出来的账号
         */
        final Set<Long> hiddenFromList = new HashSet<>();

        /**
         * 取这些页时回 -503
         */
        final Set<Integer> failingPages = new HashSet<>();

        /**
         * 取这些页时应答里不带 list 字段
         */
        final Set<Integer> listlessPages = new HashSet<>();

        /**
         * 打出去的翻页请求，记页码
         */
        final List<Integer> pageRequests = new ArrayList<>();

        /**
         * 翻页请求所查的账号
         */
        final List<Long> listedAccounts = new ArrayList<>();

        /**
         * 打出去的关注请求，记对象 uid
         */
        final List<Long> followRequests = new ArrayList<>();

        /**
         * 平台回「已经关注」的次数
         */
        int alreadyFollowingReplies;

        RuntimeException followFailure;

        Long selfUid = LOGIN_UID;

        FakeRelationApi() {
            super(mock(HttpUtil.class), new NovaBilibiliProperties(), mock(BilibiliRiskMetrics.class));
            setCookies(new Cookies("placeholder-sess", "placeholder-jct", "placeholder-buvid"));
        }

        @Override
        public JSONObject requestBilibiliApi(String url, String method, Map<String, String> headers,
                                             Map<String, Object> params) {
            if (url.contains("/x/relation/followings")) {
                return listPage(url);
            }
            if (url.contains("/x/relation/modify")) {
                return follow(params);
            }
            throw new AssertionError("自动关注不该请求别的接口: " + url);
        }

        private JSONObject listPage(String url) {
            listedAccounts.add(number(VMID, url));
            int size = (int) number(PAGE_SIZE, url);
            int page = (int) number(PAGE, url);
            pageRequests.add(page);
            if (failingPages.contains(page)) {
                throw new ResponseCodeException(-503, "服务暂不可用");
            }

            JSONArray list = new JSONArray();
            int from = (page - 1) * size;
            for (int i = from; i < Math.min(following.size(), from + size); i++) {
                JSONObject item = new JSONObject();
                item.put("mid", following.get(i));
                item.put("uname", "主播" + following.get(i));
                list.add(item);
            }
            JSONObject data = new JSONObject();
            if (listlessPages.contains(page)) {
                // 应答里整个 list 字段都不给，与 list 是空数组是两回事
                return data;
            }
            data.put("list", list);
            return data;
        }

        private JSONObject follow(Map<String, Object> params) {
            long uid = ((Number) params.get("fid")).longValue();
            followRequests.add(uid);
            if (selfUid.equals(uid)) {
                throw new ResponseCodeException(22001, "不能关注自己");
            }
            if (followFailure != null) {
                throw followFailure;
            }
            if (following.contains(uid) || hiddenFromList.contains(uid)) {
                alreadyFollowingReplies++;
                throw new ResponseCodeException(22014, "已经关注用户，无法重复关注");
            }
            following.add(0, uid);
            return new JSONObject();
        }

        private static long number(Pattern pattern, String url) {
            Matcher matcher = pattern.matcher(url);
            assertTrue(matcher.find(), "请求地址里缺 " + pattern.pattern() + ": " + url);
            return Long.parseLong(matcher.group(1));
        }
    }
}
