package org.frostnova.nova.core.service.report;

import org.frostnova.nova.core.service.live.LiveSessionArchive;
import org.frostnova.nova.core.service.live.StreamerSnapshotArchive;
import org.frostnova.nova.core.service.push.PushTemplateDefaults;
import org.frostnova.nova.core.service.push.ReportPaletteSettings;
import org.frostnova.nova.core.service.state.NovaStateStore;
import org.frostnova.nova.core.service.state.RevenueVisibilityService;
import org.frostnova.nova.core.service.state.SessionQuietHoursService;
import org.frostnova.nova.core.service.streamer.StreamerDirectory;
import org.frostnova.nova.core.plugin.data.LiveDataService;
import org.frostnova.nova.core.plugin.push.ReportDeliveryListener;
import org.frostnova.nova.core.plugin.report.WeeklyReportLayout;
import org.frostnova.nova.core.plugin.report.WeeklyReportRenderer;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.plugin.report.LiveMetricCatalog;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.enums.LiveEndReason;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.handler.WeeklyReportPushHandler;
import org.frostnova.nova.core.model.*;
import org.frostnova.nova.core.sender.NovaMessageSender;
import org.frostnova.nova.core.sender.PushGate;
import org.frostnova.nova.core.service.report.WeeklyReportDeliveryStore.Status;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.scheduling.support.SimpleTriggerContext;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.frostnova.nova.core.plugin.datasource.DataSourceService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@DisplayName("运营周报订阅投递")
class WeeklyReportDeliveryServiceTest {
    @TempDir Path dir;
    final MutableClock clock = new MutableClock();
    AbstractDataSource source;
    NovaMessageSender sender;
    PushGate gate;
    NovaCoreProperties props;
    WeeklyReportContentService content;
    RevenueVisibilityService revenue;
    WeeklyReportDeliveryStore store;
    WeeklyReportDeliveryService service;
    List<PushUser> users;
    List<Message> sent;
    WeeklyReportRenderer renderer;
    LiveSessionArchive archive;
    boolean quiet;

    static class MutableClock extends Clock {
        Instant now = Instant.parse("2026-10-12T02:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        void at(String value) { now = ZonedDateTime.parse(value + "+08:00[Asia/Shanghai]").toInstant(); }
    }
    @BeforeEach @SuppressWarnings("unchecked") void setup() {
        props = new NovaCoreProperties();
        props.getLive().setLiveDataPath(dir.resolve("live.json").toString());
        props.getDatasource().setJsonPath(dir.resolve("datasource.json").toString());
        source = mock(AbstractDataSource.class);
        users = new ArrayList<>(List.of(user(1L, 1001L, true)));
        when(source.getAllUsers()).thenAnswer(i -> List.copyOf(users));
        sender = mock(NovaMessageSender.class);
        sent = new ArrayList<>();
        doAnswer(i -> {
            Message message = i.getArgument(0); sent.add(message);
            message.markDelivered("sample-message").forEach(Runnable::run); return null;
        }).when(sender).sendWeeklyReport(any());
        when(sender.sendNow(any())).thenReturn(new JSONObject().fluentPut("code", 0));
        gate = mock(PushGate.class);
        when(gate.blockedBy()).thenAnswer(i -> props.getPush().isEnabled() ? PushGate.Block.QUIET_HOURS : PushGate.Block.DISABLED);
        when(gate.allowedFor(any(PushTarget.class))).thenAnswer(i -> props.getPush().isEnabled() && !quiet);
        ObjectProvider<LiveMetricCatalog> catalogs = mock(ObjectProvider.class);
        LiveMetricCatalog catalog = mock(LiveMetricCatalog.class);
        when(catalog.platform()).thenReturn("sample");
        when(catalog.insights()).thenReturn(new LiveMetricCatalog.Insights(List.of("gift"), "messages", List.of("chat"), List.of("chat"), "fans"));
        when(catalogs.orderedStream()).thenAnswer(i -> Stream.of(catalog));
        ObjectProvider<WeeklyReportRenderer> renderers = mock(ObjectProvider.class);
        renderer = mock(WeeklyReportRenderer.class);
        when(renderer.platform()).thenReturn("sample");
        when(renderers.orderedStream()).thenAnswer(i -> Stream.of(renderer));
        archive = new LiveSessionArchive(props);
        Instant from = Instant.parse("2026-10-05T00:00:00Z");
        archive.append(new LiveSession("sample", 1L, "主播示例", 2L, from.toEpochMilli(), from.plusSeconds(600).toEpochMilli(),
                600, Map.of("gift", 1234.5, "messages", 8901d), Map.of(), LiveEndReason.NORMAL,
                List.of(), 0, Map.of("chat", List.of()), 0, Map.of(), Map.of()));
        content = new WeeklyReportContentService(source, new StreamerDirectory(props), archive,
                new StreamerSnapshotArchive(props), mock(LiveDataService.class), catalogs, renderers);
        revenue = new RevenueVisibilityService(mock(NovaStateStore.class));
        reopen();
    }
    void reopen() {
        store = new WeeklyReportDeliveryStore(dir.resolve("weekly-report-deliveries.json"));
        service = new WeeklyReportDeliveryService(source, content, revenue, sender, gate, store, clock);
    }
    static PushUser user(Long uid, Long num, boolean subscribed) {
        var user = new PushUser(); user.setPlatform("sample"); user.setUid(uid); user.setEnabled(true);
        var target = new PushTarget(); target.setPlatform("qq-onebot"); target.setType(PushTargetType.GROUP);
        target.setNum(num); target.setEnabled(true); target.setUser(user);
        var message = new PushMessage(); message.setHandler(WeeklyReportPushHandler.class.getName());
        message.setEnabled(subscribed); message.setTarget(target);
        target.setMessages(new ArrayList<>(List.of(message))); user.setTargets(new ArrayList<>(List.of(target)));
        return user;
    }
    PushTarget target() { return users.get(0).getTargets().get(0); }
    String key() { return WeeklyReportDeliveryService.key("sample", 1L, target()); }
    Status status() { return store.records().get(0).status(); }

    @Test @DisplayName("周报提供图片版式，定时与手动发送均传入通道的版式")
    void deliveryUsesChannelLayout() {
        assertTrue(new WeeklyReportPushHandler().reportLayout());
        assertFalse(new WeeklyReportPushHandler().options().isEmpty());
        target().getMessages().get(0).setParamsJsonObject(JSONObject.of("audience", false));
        service.check(false);
        service.trial("sample", 1L, target());
        var draws = mockingDetails(renderer).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("render")).toList();
        assertEquals(2, draws.size());
        for (var draw : draws) {
            assertEquals(4, draw.getArguments().length, "发送必须向绘图器传递版式");
            assertTrue(draw.getArgument(3).toString().contains("audience=false"));
        }
    }

    @Test @DisplayName("同主播两个通道版式不同，不共用周报图片")
    void differentLayoutsHaveSeparateImages() {
        var second = user(1L, 1002L, true).getTargets().get(0);
        second.setUser(users.get(0));
        second.getMessages().get(0).setParamsJsonObject(JSONObject.of("audience", false));
        users.get(0).getTargets().add(second);
        when(renderer.render(any(), any(), any(), any())).thenAnswer(i ->
                new byte[]{(byte) (((WeeklyReportLayout) i.getArgument(3)).enabled("audience") ? 1 : 2)});
        service.check(false);
        assertEquals(2, sent.size());
        assertNotEquals(sent.get(0).getContent(), sent.get(1).getContent(), "两个群应收到各自版式的图片");
        assertEquals(2, mockingDetails(renderer).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("render")).count(), "不同版式要分别出图");
    }

    @Test @DisplayName("甲的静音不能拦乙的周报，真实闸门只将甲留到静音结束")
    void quietUsesRealChannelGate() {
        var state = new NovaStateStore(props);
        gate = new PushGate(props, new SessionQuietHoursService(state));
        org.springframework.test.util.ReflectionTestUtils.setField(gate, "dataSource", source);
        var b = user(2L, target().getNum(), true); users.add(b);
        var quiet = new PushTarget.QuietHours(); quiet.setMode("custom");
        quiet.setStart(LocalTime.now().minusHours(1).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")));
        quiet.setEnd(LocalTime.now().plusHours(1).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")));
        var off = new PushTarget.QuietHours(); off.setMode("off");
        target().setQuietHours(quiet); b.getTargets().get(0).setQuietHours(off);
        reopen(); service.check(false);
        assertEquals(List.of(2L), sent.stream().map(m -> m.getChannel().getUser().getUid()).toList());
        assertEquals(Status.QUIET, store.records().stream().filter(r -> r.subscription().equals(key())).findFirst().orElseThrow().status());
        target().setQuietHours(off); service.check(false);
        assertEquals(List.of(2L, 1L), sent.stream().map(m -> m.getChannel().getUser().getUid()).toList());
    }

    @Test @DisplayName("同群甲隐藏乙显示，周报图片与文字都使用各主播的金额设置")
    void revenueUsesSavedChannels() {
        var b = user(2L, target().getNum(), true); users.add(b);
        var from = Instant.parse("2026-10-05T00:00:00Z");
        archive.append(new LiveSession("sample", 2L, "乙", 3L, from.toEpochMilli(), from.plusSeconds(600).toEpochMilli(),
                600, Map.of("gift", 5678d), Map.of(), LiveEndReason.NORMAL,
                List.of(), 0, Map.of(), 0, Map.of(), Map.of()));
        target().setRevenueVisible(false); b.getTargets().get(0).setRevenueVisible(true);
        gate = new PushGate(props, new SessionQuietHoursService(new NovaStateStore(props)));
        org.springframework.test.util.ReflectionTestUtils.setField(gate, "dataSource", source);
        reopen(); service.check(false);
        var data = org.mockito.ArgumentCaptor.forClass(org.frostnova.nova.core.plugin.report.WeeklyReport.Data.class);
        verify(renderer, times(2)).render(any(), data.capture(), any(), any());
        assertEquals(List.of(false, true), data.getAllValues().stream().map(d -> d.metrics().containsKey("revenue")).toList());
        assertEquals(2, sent.size());
        assertFalse(sent.get(0).getContent().contains("流水"));
        assertTrue(sent.get(1).getContent().contains("流水"));
    }

    /** 给第一位主播再加一个订了周报的群通道 */
    PushTarget addChannel(Long num, String palette) {
        var target = user(1L, num, true).getTargets().get(0);
        target.setUser(users.get(0)); target.setReportPalette(palette);
        users.get(0).getTargets().add(target);
        return target;
    }

    // 用户故障：通道里选了夜幕，周报推出来还是白底；升级后没选过的通道还是旧样子
    @Test @DisplayName("周报按各通道的配色画：选了夜幕的出夜幕，没选的出粉蓝；配色相同的几个通道只画一次")
    void weeklyUsesEachChannelsPaletteAndDrawsEachOnce() {
        target().setReportPalette("night");
        addChannel(1002L, "night");
        addChannel(1003L, null);
        service = new WeeklyReportDeliveryService(source, content, revenue, sender, gate, store, clock,
                new ReportPaletteSettings(new PushTemplateDefaults(props)));
        when(renderer.render(any(), any(), any(), any())).thenReturn(new byte[]{1});
        service.check(false);
        assertEquals(3, sent.size(), "三个通道各收到一份");
        var palettes = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(renderer, times(2)).render(any(), any(), palettes.capture(), any());
        System.out.println("WEEKLY_RENDERS " + palettes.getAllValues() + " for " + sent.size() + " channels");
        assertEquals(List.of("night", "pink-blue"), palettes.getAllValues());
        assertEquals(sent.get(0).getContent(), sent.get(1).getContent(), "夜幕的两个通道收到同一张");
    }

    // 用户故障：周报里同一套配色画了两次（通道存了不认识的 id，落回默认模板那一套，与另一个通道是同一张图）
    @Test @DisplayName("默认是夜幕、两个通道给的是夜幕与不认识的 id：解析出来是同一套，只画一次")
    void equivalentFallbackPaletteIsDrawnOnce() {
        var settings = new ReportPaletteSettings(new PushTemplateDefaults(props));
        assertTrue(settings.saveDefault("night").isEmpty());
        target().setReportPalette("night");
        addChannel(1002L, "sakura");
        // 与画图那一侧同一个答法：认不出的 id 按默认模板的那一套画
        when(renderer.paletteId(any())).thenAnswer(i -> {
            String id = i.getArgument(0);
            return Set.of("classic", "pink-blue", "warm", "night").contains(id) ? id : settings.defaultId();
        });
        when(renderer.render(any(), any(), any(), any())).thenReturn(new byte[]{1});
        service = new WeeklyReportDeliveryService(source, content, revenue, sender, gate, store, clock, settings);
        service.check(false);
        assertEquals(2, sent.size(), "两个通道各收到一份");
        var palettes = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(renderer, atLeastOnce()).render(any(), any(), palettes.capture(), any());
        System.out.println("WEEKLY_FALLBACK renders=" + palettes.getAllValues());
        assertEquals(1, palettes.getAllValues().size(), "出图次数");
        assertEquals("night", palettes.getValue());
        assertEquals(sent.get(0).getContent(), sent.get(1).getContent());
    }

    // 用户故障：改了默认模板，另选过的通道也被改掉
    @Test @DisplayName("默认模板改成经典：没选的通道周报出经典，另选了暖阳的仍出暖阳；预览与试发同样按通道")
    void weeklyFollowsDefaultTemplateOnlyForUnchosenChannels() {
        var settings = new ReportPaletteSettings(new PushTemplateDefaults(props));
        assertTrue(settings.saveDefault("classic").isEmpty());
        addChannel(1002L, "warm");
        service = new WeeklyReportDeliveryService(source, content, revenue, sender, gate, store, clock, settings);
        service.check(false);
        var palettes = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(renderer, times(2)).render(any(), any(), palettes.capture(), any());
        assertEquals(List.of("classic", "warm"), palettes.getAllValues());

        var identity = new PushTarget(); identity.setPlatform("qq-onebot");
        identity.setType(PushTargetType.GROUP); identity.setNum(1002L);
        clearInvocations(renderer);
        service.preview("sample", 1L, identity, null).orElseThrow();
        service.trial("sample", 1L, identity);
        verify(renderer, times(2)).render(any(), any(), eq("warm"), any());
    }

    @Test @DisplayName("周报预览只带通道身份时仍使用该主播保存的金额设置")
    void previewResolvesSavedChannelSettings() {
        target().setRevenueVisible(true);
        var identity = new PushTarget(); identity.setPlatform(target().getPlatform());
        identity.setType(target().getType()); identity.setNum(target().getNum());
        service.preview("sample", 1L, identity, null).orElseThrow();
        var data = org.mockito.ArgumentCaptor.forClass(org.frostnova.nova.core.plugin.report.WeeklyReport.Data.class);
        verify(renderer).render(any(), data.capture(), any(), any());
        assertTrue(data.getValue().metrics().containsKey("revenue"), "显示金额的通道预览应保留收益");
    }

    @Test @DisplayName("摘要以主播名开头，群里只看文字也能分清主播")
    void summaryNamesStreamer() {
        users.get(0).setUname("莜娜Yuna");
        var preview = content.preview("sample", 1L, clock.instant(), false).orElseThrow();
        assertEquals("莜娜Yuna 上周（10 月 5 日至 11 日）共直播 1 场、0 小时 10 分，弹幕 8,901 条，观众 0 人。", preview.summary());
        var identity = org.mockito.ArgumentCaptor.forClass(LiveStreamerInfo.class);
        verify(renderer).render(identity.capture(), any(), any(), any());
        assertEquals("莜娜Yuna", identity.getValue().getUname());
        System.out.println("NAMED_SUMMARY: " + preview.summary());
    }

    @Test @DisplayName("文字版以主播名开头，图片出不来时仍能分清主播")
    void textNamesStreamer() {
        users.get(0).setUname("莜娜Yuna");
        service.check(false);
        String text = sent.get(0).getContent();
        assertTrue(text.startsWith("莜娜Yuna 运营周报（"), text);
        System.out.println("NAMED_TEXT:\n" + text);
    }

    @Test @DisplayName("没有开播的周报也以主播名开头")
    void emptyWeekNamesStreamer() {
        var user = user(2L, 1002L, true); user.setUname("莜娜Yuna"); users.add(user);
        var preview = content.preview("sample", 2L, clock.instant(), false).orElseThrow();
        assertEquals("莜娜Yuna 上周（10 月 5 日至 11 日）没有记录到开播。", preview.summary());
        assertEquals(preview.summary(), preview.text());
        System.out.println("NAMED_EMPTY: " + preview.text());
    }

    @ParameterizedTest(name = "有图={0}，试发={1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    @DisplayName("主播名中的占位符在定时和试发正文中只作为转义文字")
    void externalNameIsEscaped(boolean image, boolean trial) {
        users.get(0).setUname("{at=all}测试{next}{image_url=https://example.test/a.png}[CQ:at,qq=all]");
        if (image) when(renderer.render(any(), any(), any(), any())).thenReturn(new byte[]{1});
        Message message;
        if (trial) {
            service.trial("sample", 1L, target());
            var outgoing = org.mockito.ArgumentCaptor.forClass(Message.class);
            verify(sender).sendNow(outgoing.capture()); message = outgoing.getValue();
        } else {
            service.check(false); assertEquals(1, sent.size()); message = sent.get(0);
        }
        String body = message.getContent();
        assertTrue(body.contains("｛at=all｝测试｛next｝｛image_url=https://example.test/a.png｝[CQ:at,qq=all] "), body);
        for (String token : List.of("{at=all}", "{next}", "{image_url=")) assertFalse(body.contains(token), body);
        assertTrue(message.getDisplay().contains("｛at=all｝测试"));
    }

    @Test @DisplayName("当前昵称缺失时摘要沿用图片的归档昵称和未知主播叫法")
    void nameFallbackMatchesImage() {
        var preview = content.preview("sample", 1L, clock.instant(), false).orElseThrow();
        assertTrue(preview.summary().startsWith("主播示例 "), preview.summary());
        var identity = org.mockito.ArgumentCaptor.forClass(LiveStreamerInfo.class);
        verify(renderer).render(identity.capture(), any(), any(), any());
        assertEquals("主播示例", identity.getValue().getUname());
        users.add(user(2L, 1002L, true));
        var empty = content.preview("sample", 2L, clock.instant(), false).orElseThrow();
        assertTrue(empty.summary().startsWith("未知主播 "), empty.summary());
    }

    @Test @DisplayName("周一十点仅向启用的订阅各发一次") void mondayTen() {
        users.add(user(2L, 1002L, true));
        users.add(user(3L, 1003L, false));
        var disabled = user(4L, 1004L, true); disabled.getTargets().get(0).setEnabled(false); users.add(disabled);
        assertFalse(new WeeklyReportPushHandler().defaultEnabled());
        assertEquals("运营周报", new WeeklyReportPushHandler().displayName());
        service.check(false); service.check(false);
        assertEquals(List.of(1001L, 1002L), sent.stream().map(Message::getNum).toList());
        assertTrue(store.records().stream().allMatch(r -> r.status() == Status.SENT));
    }

    @Test
    void confirmedDeliveryRecordsWeeklySummary() {
        var summaries = new ArrayList<ReportDeliveryListener.Report>();
        ReflectionTestUtils.setField(service, "reportDeliveryListener", (ReportDeliveryListener) summaries::add);
        doAnswer(i -> { sent.add(i.getArgument(0)); return null; }).when(sender).sendWeeklyReport(any());
        var report = content.preview("sample", 1L, clock.instant(), false).orElseThrow();

        service.check(false);
        assertTrue(summaries.isEmpty());
        clock.at("2026-10-12T10:05:00");
        sent.get(0).markDelivered("sample-message").forEach(Runnable::run);

        assertEquals(Status.SENT, status());
        assertEquals(List.of(new ReportDeliveryListener.Report(
                "qq-onebot", PushTargetType.GROUP, 1001L, "sample", 1L, ReportDeliveryListener.Kind.WEEKLY,
                clock.instant(), false, report.summary())), summaries);
    }

    @Test @DisplayName("八至十二点静音时周报待发，十二点五分发出") void quietDeferral() throws Exception {
        props.getPush().setQuietStart("08:00"); props.getPush().setQuietEnd("12:00"); quiet = true;
        service.check(false);
        assertEquals(Status.QUIET, status()); verify(sender, never()).sendWeeklyReport(any()); verify(sender, never()).send(any());
        assertTrue(Files.readString(dir.resolve("weekly-report-deliveries.json")).contains("QUIET"));
        clock.at("2026-10-12T12:05:00"); quiet = false; service.check(false);
        assertEquals(Status.SENT, status()); assertEquals(1, sent.size());
    }
    @Test @DisplayName("已发出后重启，同一周不再发") void restartDeduplication() {
        service.check(false); reopen(); clock.at("2026-10-12T10:30:00"); service.check(true);
        assertEquals(1, sent.size()); assertEquals(Status.SENT, status());
    }
    @Test @DisplayName("上周停机，周一十四点启动补发一次") void missedWhileStopped() {
        clock.at("2026-10-11T09:00:00"); service.check(false);
        clock.at("2026-10-12T14:00:00"); reopen(); service.check(true); service.check(false);
        assertEquals(1, sent.size()); assertEquals(Status.SENT, status());
    }
    @Test @DisplayName("周三新订阅不补上周周报") void wednesdaySubscription() {
        users.clear(); service.check(false);
        clock.at("2026-10-14T10:00:00"); users.add(user(1L, 1001L, true)); service.check(false);
        reopen(); service.check(true);
        assertEquals(0, sent.size()); assertTrue(store.records().isEmpty());
        clock.at("2026-10-19T10:00:00"); service.check(false); assertEquals(1, sent.size());
    }
    @Test @DisplayName("发送途中停止，重启记为送达不明且不再发") void interruptedSend() {
        doAnswer(i -> { sent.add(i.getArgument(0)); return null; }).when(sender).sendWeeklyReport(any());
        service.check(false); assertEquals(Status.SENDING, status());
        reopen(); clock.at("2026-10-12T10:30:00"); service.check(true);
        assertEquals(Status.UNCERTAIN, status()); assertEquals(1, sent.size());
    }
    @Test @DisplayName("隐藏金额的群收到的内容没有金额") void hiddenRevenue() {
        service.check(false);
        var body = sent.get(0).getContent();
        assertTrue(body.contains("运营周报"));
        for (String token : List.of("流水", "元", "revenue", "1234.5")) assertFalse(body.contains(token), token);
    }
    @Test @DisplayName("试发后周一十点照常发送") void trialIndependent() {
        clock.at("2026-10-12T09:00:00"); quiet = true;
        service.trial("sample", 1L, target()); verify(sender).sendNow(any());
        assertTrue(store.records().isEmpty());
        quiet = false; clock.at("2026-10-12T10:00:00"); service.check(false);
        assertEquals(1, sent.size()); assertEquals(Status.SENT, status());
    }
    @Test @DisplayName("总开关关闭时不发且写明原因") void globalDisabled() {
        props.getPush().setEnabled(false); service.check(false);
        assertEquals(0, sent.size()); assertEquals(Status.NOT_SENT, status());
        assertTrue(service.status(key()).contains("全局推送开关已关闭"));
        props.getPush().setEnabled(true); service.check(false); assertEquals(0, sent.size());
    }
    @Test @DisplayName("平台停用期间到期的周报不会在静音结束后补发")
    void platformPauseFinishesQuietReport() {
        var due = clock.instant();
        String platform = target().getPlatform();
        when(sender.platformBlock(platform, due)).thenReturn("通道已停用");
        quiet = true;
        service.check(false);
        assertEquals(Status.NOT_SENT, status());
        assertTrue(service.status(key()).contains("通道已停用"));
        verify(sender).recordPlatformPause(platform, target().getType(), target().getNum(), "运营周报", "通道已停用");
        when(sender.platformBlock(platform, due)).thenReturn(null);
        quiet = false;
        service.check(false);
        verify(sender, never()).sendWeeklyReport(any());
    }

    @Test @DisplayName("静音待发跨到下一期，上一期过期") void expiresNextMonday() {
        quiet = true; service.check(false);
        clock.at("2026-10-19T09:59:00"); service.check(false); assertEquals(Status.QUIET, status());
        clock.at("2026-10-19T10:00:00"); quiet = false; service.check(false);
        assertEquals(Status.EXPIRED, status()); assertEquals(1, sent.size());
        assertEquals(2, store.records().size()); assertEquals(Status.SENT, store.records().get(1).status());
    }
    @Test @DisplayName("失败与送达不明的回调均落盘且不重发") void terminalCallbacks() {
        doAnswer(i -> {
            Message m = i.getArgument(0); m.setFailureReason("示例失败"); m.markFailed().forEach(Runnable::run); return null;
        }).when(sender).sendWeeklyReport(any());
        service.check(false); assertEquals(Status.FAILED, status()); reopen(); service.check(true);
        verify(sender, times(1)).sendWeeklyReport(any());
        clock.at("2026-10-19T10:00:00");
        doAnswer(i -> {
            Message m = i.getArgument(0); m.markUncertain().forEach(Runnable::run); return null;
        }).when(sender).sendWeeklyReport(any());
        service.check(false); assertEquals(Status.UNCERTAIN, store.records().get(1).status());
        reopen(); service.check(true); verify(sender, times(2)).sendWeeklyReport(any());
    }
    @Test @DisplayName("待发期间停用目标或订阅不顺延") void canceledSubscription() {
        quiet = true; service.check(false); target().getMessages().get(0).setEnabled(false); service.check(false);
        assertEquals(Status.NOT_SENT, status()); assertTrue(service.status(key()).contains("订阅已停用"));
        quiet = false; service.check(false); assertEquals(0, sent.size());
    }
    @Test @DisplayName("初次安装在周三启动不当作停机补发") void firstStartup() {
        clock.at("2026-10-14T10:00:00"); service.check(true); service.check(false);
        assertEquals(0, sent.size());
    }
    @Test @DisplayName("东八区到点不随默认时区变化") void explicitTimezone() {
        var original = TimeZone.getDefault();
        try {
            for (String zone : List.of("UTC", "America/Los_Angeles")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                clock.at("2026-10-12T10:00:00");
                assertEquals(Instant.parse("2026-10-12T02:00:00Z"), WeeklyReportDeliveryService.latestDue(clock.instant()), zone);
                clock.at("2026-10-12T09:59:59");
                assertEquals(Instant.parse("2026-10-05T02:00:00Z"), WeeklyReportDeliveryService.latestDue(clock.instant()), zone);
            }
        } finally { TimeZone.setDefault(original); }
    }
    @Test @DisplayName("记录满一年清理，只补最近一期") void retentionAndLatestOnly() {
        clock.at("2025-10-06T10:00:00"); service.check(false); assertEquals(1, store.records().size());
        clock.at("2026-10-12T14:00:00"); reopen(); service.check(true);
        assertEquals(1, store.records().size()); assertEquals(2, sent.size());
        assertEquals(Instant.parse("2026-10-12T02:00:00Z").toEpochMilli(), store.records().get(0).dueAt());
    }
    @Test @DisplayName("发送入队前遇静音仍顺延") void gateChangesBeforeEnqueue() {
        doReturn(PushGate.Block.QUIET_HOURS).when(sender).sendWeeklyReport(any());
        service.check(false); assertEquals(Status.QUIET, status());
        reopen(); assertEquals(Status.QUIET, status());
    }
    @Test @DisplayName("启动即检查并安装东八区周一十点与五分钟复查")
    void schedulerInstalled() {
        var original = TimeZone.getDefault();
        try {
            for (String zone : List.of("UTC", "America/Los_Angeles")) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                clock.at("2026-10-12T10:00:00");
                try (var construction = mockConstruction(ThreadPoolTaskScheduler.class)) {
                    var scheduled = new WeeklyReportDeliveryService(source, content, revenue, sender, gate, store, clock);
                    try {
                        scheduled.start();
                        assertEquals(1, construction.constructed().size(), "必须安装调度器");
                        var scheduler = construction.constructed().get(0);
                        var initial = org.mockito.ArgumentCaptor.forClass(Runnable.class);
                        verify(scheduler).schedule(initial.capture(), eq(clock.instant()));
                        initial.getValue().run();
                        assertEquals(clock.instant().toEpochMilli(), store.lastSeen(), "启动检查");
                        var trigger = org.mockito.ArgumentCaptor.forClass(CronTrigger.class);
                        verify(scheduler).schedule(any(Runnable.class), trigger.capture());
                        var context = new SimpleTriggerContext(Clock.fixed(Instant.parse("2026-10-12T01:59:00Z"), ZoneOffset.UTC));
                        assertEquals(Instant.parse("2026-10-12T02:00:00Z"), trigger.getValue().nextExecution(context), zone);
                        verify(scheduler).scheduleWithFixedDelay(any(Runnable.class), eq(clock.instant().plusSeconds(300)), eq(Duration.ofMinutes(5)));
                    } finally { scheduled.stop(); }
                }
            }
        } finally { TimeZone.setDefault(original); }
    }

    @ParameterizedTest(name = "损坏记录：{0}")
    @ValueSource(strings = {"this is not json", "", "{\"lastSeen\":1}",
            "{\"lastSeen\":1,\"period\":1,\"subscriptions\":[],\"records\":{}}",
            "{\"lastSeen\":1,\"period\":1,\"subscriptions\":[],\"records\":[{\"subscription\":\"sample:1:qq-onebot:GROUP:1001\",\"dueAt\":1,\"status\":\"INVALID\",\"reason\":\"\",\"updatedAt\":1}]}"})
    @DisplayName("坏记录不阻止启动，原文件留底且不补发本期")
    void corruptRecords(String raw) throws Exception {
        Path file = dir.resolve("weekly-report-deliveries.json");
        Files.writeString(file, raw);
        assertDoesNotThrow(this::reopen);
        assertTrue(service.status(key()).contains("周报记录文件损坏"));
        try (var files = Files.list(dir)) {
            var backup = files.filter(p -> p.getFileName().toString().startsWith("weekly-report-deliveries.json.corrupt-")).findFirst().orElseThrow();
            assertEquals(raw, Files.readString(backup));
        }
        clock.at("2026-10-12T14:00:00"); service.check(true);
        assertTrue(store.records().isEmpty()); assertEquals(0, sent.size());
        clock.at("2026-10-19T10:00:00"); service.check(false);
        assertEquals(1, sent.size()); assertTrue(service.status(key()).contains("已发出"));
    }

    void blockWrites() throws Exception {
        Path file = dir.resolve("weekly-report-deliveries.json");
        Files.deleteIfExists(file); Files.createDirectory(file);
        Files.writeString(file.resolve("keep.txt"), "sample");
    }
    void restoreWrites() throws Exception {
        Path file = dir.resolve("weekly-report-deliveries.json");
        Files.delete(file.resolve("keep.txt")); Files.delete(file);
    }
    @Test @DisplayName("记录无法保存时不发，恢复保存后正常发送")
    void writeFailurePausesSending() throws Exception {
        blockWrites();
        assertDoesNotThrow(() -> service.check(false));
        assertEquals(0, sent.size());
        assertTrue(service.status(key()).contains("周报记录无法保存，自动发送已暂停："));
        restoreWrites(); service.check(false);
        assertEquals(1, sent.size()); assertEquals(Status.SENT, status());
        assertTrue(service.status(key()).contains("已发出")); reopen(); assertEquals(Status.SENT, status());
    }
    @Test @DisplayName("发送中状态保存失败时不入队，恢复后只发一次")
    void sendingIntentWriteFailure() throws Exception {
        try (var files = mockStatic(org.frostnova.nova.core.util.DurableFiles.class, CALLS_REAL_METHODS)) {
            var writes = new java.util.concurrent.atomic.AtomicInteger();
            files.when(() -> org.frostnova.nova.core.util.DurableFiles.replace(any(Path.class), anyString(), any()))
                    .thenAnswer(call -> {
                        if (writes.incrementAndGet() >= 2) throw new java.io.IOException("sample disk full");
                        return call.callRealMethod();
                    });
            assertDoesNotThrow(() -> service.check(false));
            verify(sender, never()).sendWeeklyReport(any());
            assertEquals(Status.READY, status());
            assertTrue(service.status(key()).contains("自动发送已暂停"));
        }
        service.check(false); reopen(); service.check(true);
        assertEquals(Status.SENT, status()); assertEquals(1, sent.size());
    }
    @Test @DisplayName("回调保存失败不向消息发送者抛异常，也不重新发送")
    void callbackWriteFailure() throws Exception {
        doAnswer(i -> { sent.add(i.getArgument(0)); return null; }).when(sender).sendWeeklyReport(any());
        service.check(false); blockWrites();
        assertDoesNotThrow(() -> sent.get(0).markDelivered("sample-message").forEach(Runnable::run));
        assertTrue(service.status(key()).contains("自动发送已暂停"));
        restoreWrites(); service.check(false); reopen(); service.check(true);
        assertEquals(Status.SENT, status()); assertEquals(1, sent.size());
    }
    @Test @DisplayName("发送中记录恢复时无法保存也不阻止启动，不再重发")
    void recoveryWriteFailure() throws Exception {
        doAnswer(i -> { sent.add(i.getArgument(0)); return null; }).when(sender).sendWeeklyReport(any());
        service.check(false);
        try (var files = mockStatic(org.frostnova.nova.core.util.DurableFiles.class)) {
            files.when(() -> org.frostnova.nova.core.util.DurableFiles.replace(any(Path.class), anyString(), any()))
                    .thenThrow(new java.io.IOException("sample disk full"));
            assertDoesNotThrow(this::reopen);
            assertEquals(Status.UNCERTAIN, status());
            assertTrue(service.status(key()).contains("自动发送已暂停"));
            assertDoesNotThrow(() -> service.check(true)); assertEquals(1, sent.size());
        }
        service.check(false); reopen(); assertEquals(Status.UNCERTAIN, status());
    }
    @ParameterizedTest(name = "启动时无法写入：{0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("停机补发因无法保存延后，恢复后不向运行中新订阅的目标补发")
    void startupWriteFailureKeepsSubscriptions(boolean denied) throws Exception {
        var previousTarget = user(1L, 1002L, true).getTargets().get(0);
        previousTarget.setUser(users.get(0)); users.get(0).getTargets().add(previousTarget);
        clock.at("2026-10-11T09:00:00");
        store.enroll(WeeklyReportDeliveryService.latestDue(clock.instant()).toEpochMilli(), List.of(key()), clock.instant());
        store.update(store.records().get(0), Status.SENDING, "", clock.instant());
        store.observe(List.of(key(), WeeklyReportDeliveryService.key("sample", 1L, previousTarget)), clock.instant());
        Path file = dir.resolve("weekly-report-deliveries.json");
        var writable = new java.util.concurrent.atomic.AtomicBoolean(!denied);
        clock.at("2026-10-12T14:00:00");
        var interrupted = JSONObject.parseObject(Files.readString(file));
        var sending = interrupted.getJSONArray("records").getJSONObject(0);
        sending.put("dueAt", WeeklyReportDeliveryService.latestDue(clock.instant()).toEpochMilli());
        sending.put("updatedAt", sending.getLongValue("dueAt"));
        Files.writeString(file, interrupted.toJSONString());
        String beforeStartup = Files.readString(file);
        try (var files = mockStatic(org.frostnova.nova.core.util.DurableFiles.class, CALLS_REAL_METHODS)) {
            files.when(() -> org.frostnova.nova.core.util.DurableFiles.replace(any(Path.class), anyString(), any()))
                    .thenAnswer(call -> {
                        if (!writable.get()) throw new AccessDeniedException(file.toString());
                        return call.callRealMethod();
                    });
            reopen(); service.check(true);
            assertEquals(Status.UNCERTAIN, status());
            if (denied) {
                verify(sender, never()).sendWeeklyReport(any());
                assertEquals(beforeStartup, Files.readString(file));
            }
            clock.at("2026-10-14T10:00:00");
            var newTarget = user(1L, 2001L, true).getTargets().get(0);
            newTarget.setUser(users.get(0)); users.get(0).getTargets().add(newTarget);
            users.add(user(2L, 2002L, true)); service.subscriptionsChanged();
            writable.set(true);
            users.add(user(3L, 3002L, true)); service.subscriptionsChanged(); service.check(false);
        }
        assertEquals(List.of(1002L), sent.stream().map(Message::getNum).toList(), "只补停机前已经订阅的目标");
        assertEquals(List.of(Status.UNCERTAIN, Status.SENT), store.records().stream().map(r -> r.status()).toList());
        reopen(); service.check(true);
        assertEquals(1, sent.size(), "恢复后再重启也不重复补发");
        sent.clear(); clock.at("2026-10-19T10:00:00"); service.check(false);
        assertEquals(List.of(1001L, 1002L, 2001L, 2002L, 3002L), sent.stream().map(Message::getNum).toList(),
                "运行中新增的订阅从下一期开始发送");
    }
    @Test @DisplayName("周报记录没有写入权限时，状态行说明原因并显示路径")
    void accessDeniedShowsReason() {
        Path file = dir.resolve("weekly-report-deliveries.json");
        try (var files = mockStatic(org.frostnova.nova.core.util.DurableFiles.class)) {
            files.when(() -> org.frostnova.nova.core.util.DurableFiles.replace(any(Path.class), anyString(), any()))
                    .thenThrow(new AccessDeniedException(file.toString()));
            assertDoesNotThrow(() -> service.check(false));
            String warning = service.status(key());
            assertTrue(warning.contains("没有写入权限"), warning);
            assertTrue(warning.contains(file.toString()), warning);
            verify(sender, never()).sendWeeklyReport(any());
        }
        service.check(false);
        assertEquals(Status.SENT, status());
        assertFalse(service.status(key()).contains("没有写入权限"));
    }
    @Test @DisplayName("周报保存失败不打断同次配置重载的后续主播与监听器")
    void reloadContinuesAfterWriteFailure() throws Exception {
        var registry = mock(DataSourceServiceRegistry.class);
        when(registry.getDataSourceService("sample")).thenReturn(Optional.of(mock(DataSourceService.class)));
        var listener = new ArrayList<Object>();
        var callback = new java.util.concurrent.atomic.AtomicReference<Runnable>(() -> {});
        ApplicationEventPublisher publisher = event -> { callback.get().run(); listener.add(event); };
        source = new AbstractDataSource(publisher, registry, null) { public void load() {} };
        source.add(List.of(user(1L, 1001L, true), user(2L, 1002L, true)));
        service = new WeeklyReportDeliveryService(source, content, revenue, sender, gate, store, clock);
        quiet = true; service.check(false); blockWrites(); listener.clear();
        callback.set(service::subscriptionsChanged);
        assertDoesNotThrow(() -> source.update(List.of(user(1L, 2001L, true), user(2L, 2002L, true))));
        assertEquals(List.of(2001L, 2002L), source.getAllUsers().stream().map(u -> u.getTargets().get(0).getNum()).toList());
        assertEquals(2, listener.size(), "后续监听器仍收到两位主播的更新");
        assertTrue(service.status(key()).contains("自动发送已暂停"));
    }

}
