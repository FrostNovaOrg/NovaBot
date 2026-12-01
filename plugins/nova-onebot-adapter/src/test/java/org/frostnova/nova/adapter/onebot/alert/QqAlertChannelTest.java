package org.frostnova.nova.adapter.onebot.alert;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.adapter.onebot.config.OneBotAdapterPluginProperties;
import org.frostnova.nova.adapter.onebot.health.OneBotConnectionState;
import org.frostnova.nova.adapter.onebot.model.OneBotSender;
import org.frostnova.nova.core.plugin.health.AlertChannel;
import org.frostnova.nova.core.plugin.health.AlertRecipientField;
import org.frostnova.nova.core.alert.AlertService;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.health.PushActivityRecorder;
import org.frostnova.nova.core.model.Message;
import org.frostnova.nova.core.model.Sender;
import org.frostnova.nova.core.plugin.push.AtAllPermissionResolver;
import org.frostnova.nova.core.sender.FirstPushTipService;
import org.frostnova.nova.core.sender.NovaMessageSender;
import org.frostnova.nova.core.sender.PushGate;
import org.frostnova.nova.core.service.push.AtAllQuotaService;
import org.frostnova.nova.core.service.push.NovaSenderService;
import org.frostnova.nova.core.service.state.NovaStateStore;
import org.frostnova.nova.core.plugin.data.TimelineEvent;
import org.frostnova.nova.core.plugin.data.TimelineEventType;
import org.frostnova.nova.core.plugin.data.TimelineWriter;
import org.frostnova.nova.core.util.HttpUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.lang.reflect.Field;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * QQ 告警通道测试
 * <p>
 * 重点在推送目标类型的取值。该字段与 datasource.json 中推送目标的 type 是同一套编码
 * （{@link PushTargetType}：GROUP 为 1、FRIEND 为 0），一旦填成别的数字，
 * 消息会在发送阶段被解析为「未知类型」直接丢弃，而告警恰恰是出问题时唯一的提示，
 * 它自己静默失效是最糟的情况。
 */
@DisplayName("QQ 告警通道")
class QqAlertChannelTest {
    @Test
    @DisplayName("告警标题与正文中的占位符只显示文字，不提醒、发图或拆条")
    void alertPlaceholdersStayText() {
        NovaMessageSender sender = mock(NovaMessageSender.class);
        NovaSenderService senders = mock(NovaSenderService.class);
        when(senders.getSender("qq-onebot")).thenReturn(Optional.of(new Sender()));
        OneBotConnectionState connections = new OneBotConnectionState();
        markOnline(connections);
        new QqAlertChannel(properties(PushTargetType.GROUP.getCode(), 12345L), sender, senders, connections)
                .send("{at=all}{next}", "{image_path=/opt/a.png}{at=123}");
        ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);
        verify(sender).sendAlert(captor.capture());
        String content = captor.getValue().getContent();
        var segments = new org.frostnova.nova.adapter.onebot.converter.OneBotMessageConverter().convert(content);
        assertFalse(segments.isEmpty());
        for (int i = 0; i < segments.size(); i++) {
            assertEquals("text", segments.getJSONObject(i).getString("type"), "外来文字只能显示为文字: " + content);
        }
        assertEquals("｛at=all｝｛next｝\n｛image_path=/opt/a.png｝｛at=123｝", content);
    }

    @Test
    @DisplayName("告警投递时切换收件人，消息落进无人取件的外发会话")
    void changingTheRecipientCannotSendAnExcludedAlertToTheOutbox() {
        var properties = properties(PushTargetType.GROUP.getCode(), 12345L);
        var sender = mock(NovaMessageSender.class);
        var senders = mock(NovaSenderService.class);
        when(senders.getSender("qq-onebot")).thenAnswer(invocation -> {
            properties.getAlert().setPlatform("outbox");
            return Optional.of(new Sender());
        });
        var connections = new OneBotConnectionState();
        markOnline(connections);
        var channel = new QqAlertChannel(properties, sender, senders, connections);
        var results = new ArrayList<AlertChannel.SendResult>();

        assertFalse(channel.routesTo("outbox"));
        channel.sendReporting("外发箱取件告警", "待发通知等待过久", "outbox", results::add);
        var captured = ArgumentCaptor.forClass(Message.class);
        verify(sender).sendAlert(captured.capture());
        assertEquals("qq-onebot", captured.getValue().getPlatform());

        assertTrue(channel.routesTo("outbox"));
        channel.sendReporting("外发箱取件告警", "取件已恢复", "outbox", results::add);
        assertEquals(1, results.size());
        assertEquals(AlertChannel.SendResult.Status.BLOCKED, results.get(0).status());
        verify(senders, never()).getSender("outbox");
        verifyNoMoreInteractions(sender);
    }

    @Test
    @DisplayName("配置完整且类型合法时应判定为可用")
    void shouldBeAvailableWithValidConfiguration() {
        OneBotAdapterPluginProperties properties = properties(PushTargetType.FRIEND.getCode(), 10000L);

        assertTrue(bare(properties, mock(NovaMessageSender.class)).isAvailable());
    }

    @Test
    @DisplayName("群聊与私聊两种合法取值都应被接受")
    void shouldAcceptBothValidTypes() {
        NovaMessageSender sender = mock(NovaMessageSender.class);

        assertTrue(bare(properties(PushTargetType.GROUP.getCode(), 10000L), sender).isAvailable(),
                "群聊（1）应可用");
        assertTrue(bare(properties(PushTargetType.FRIEND.getCode(), 10000L), sender).isAvailable(),
                "私聊（0）应可用");
    }

    @Test
    @DisplayName("类型取值非法时应判定为不可用, 而不是发出一条注定被丢弃的告警")
    void shouldBeUnavailableWithInvalidType() {
        // 2 是曾经写在文档与默认值里的错误取值，它会被解析为 UNKNOWN
        OneBotAdapterPluginProperties properties = properties(2, 10000L);

        assertEquals(PushTargetType.UNKNOWN, PushTargetType.of(2), "前置条件: 2 不是合法取值");
        assertFalse(bare(properties, mock(NovaMessageSender.class)).isAvailable());
    }

    @Test
    @DisplayName("未配置平台或号码时应判定为不可用")
    void shouldBeUnavailableWithoutTarget() {
        NovaMessageSender sender = mock(NovaMessageSender.class);

        assertFalse(bare(properties(PushTargetType.FRIEND.getCode(), null), sender).isAvailable(),
                "未填号码时不可用");

        OneBotAdapterPluginProperties noPlatform = properties(PushTargetType.FRIEND.getCode(), 10000L);
        noPlatform.getAlert().setPlatform("");
        assertFalse(bare(noPlatform, sender).isAvailable(), "未填平台名时不可用");
    }

    @Test
    @DisplayName("收件人栏申报三键全名与 fill 顺序恰为 sender／kind／num")
    void declaresRecipientFieldsInFillOrder() {
        List<AlertRecipientField> fields = bare(
                properties(PushTargetType.FRIEND.getCode(), 10000L),
                mock(NovaMessageSender.class)).recipientFields();

        assertEquals(3, fields.size());
        assertEquals("novabot.adapter.onebot.alert.platform", fields.get(0).key());
        assertEquals("sender", fields.get(0).fill());
        assertEquals("novabot.adapter.onebot.alert.type", fields.get(1).key());
        assertEquals("kind", fields.get(1).fill());
        assertEquals("novabot.adapter.onebot.alert.num", fields.get(2).key());
        assertEquals("num", fields.get(2).fill());
    }

    @Test
    @DisplayName("发送的告警应带上配置的目标类型与号码")
    void shouldSendToConfiguredTarget() {
        OneBotAdapterPluginProperties properties = properties(PushTargetType.GROUP.getCode(), 12345L);
        NovaMessageSender sender = mock(NovaMessageSender.class);
        NovaSenderService senders = mock(NovaSenderService.class);
        when(senders.getSender("qq-onebot")).thenReturn(Optional.of(new Sender()));
        OneBotConnectionState connections = new OneBotConnectionState();
        markOnline(connections);

        new QqAlertChannel(properties, sender, senders, connections).send("标题", "正文");

        ArgumentCaptor<Message> captured = ArgumentCaptor.forClass(Message.class);
        verify(sender, atLeastOnce()).sendAlert(captured.capture());

        Message message = captured.getValue();
        assertEquals("qq-onebot", message.getPlatform());
        assertEquals(PushTargetType.GROUP, message.getType());
        assertEquals(12345L, message.getNum());
    }

    /**
     * 静音时段与总开关
     * <p>
     * 静音的本意是「不想被机器人吵」，而告警恰恰是出了事要叫人的那一条——
     * 半夜出的问题也得有人知道。总开关则照旧拦告警：它的说明写的是「关闭后所有推送都会被丢弃」。
     * <p>
     * 这几格都走<b>真的</b>发送器（真闸门、真队列）：mock 掉的发送器根本不过闸，
     * 「静音时段里告警照发」这样的缺口在 mock 上永远是绿的。
     */
    @Nested
    @DisplayName("静音时段与总开关")
    class Gates {
        @Test
        @DisplayName("⚠️ 静音时段里告警必须照发——半夜出的问题也得叫到人")
        void alertStillDeliveredDuringQuietHours() {
            NovaCoreProperties core = quietHoursAroundNow();

            CountDownLatch delivered = new CountDownLatch(1);
            openChannel(core, (headers, params) -> {
                delivered.countDown();
                return new JSONObject().fluentPut("code", 0).fluentPut("id", "m1");
            }).send("标题", "正文");

            assertDelivered(delivered, "静音时段里 QQ 告警必须进队列并送达");
        }

        @Test
        @DisplayName("⚠️ 总开关关着时「发一条测试」不谎报已发出，要说清没发出去和原因")
        void testDoesNotClaimDeliveryWhenMasterSwitchOff() {
            NovaCoreProperties core = new NovaCoreProperties();
            core.getPush().setEnabled(false);

            QqAlertChannel channel = openChannel(core,
                    (headers, params) -> new JSONObject().fluentPut("code", 0));

            AlertService.TestResult result = alertService(core, channel).test("qq");

            assertNotEquals(AlertService.TestResult.Status.DELIVERED, result.status(),
                    "没发出去就不许说已发出: " + result.message());
            assertTrue(result.message().contains("全局推送开关"), "要说清原因: " + result.message());
        }

        @Test
        @DisplayName("⚠️ 总开关关着时真告警不记「已报出」，要记成没发出去")
        void realAlertRecordsFailureNotSentWhenMasterSwitchOff() {
            NovaCoreProperties core = new NovaCoreProperties();
            core.getPush().setEnabled(false);

            QqAlertChannel channel = openChannel(core,
                    (headers, params) -> new JSONObject().fluentPut("code", 0));

            List<TimelineEvent> recorded = new ArrayList<>();
            @SuppressWarnings("unchecked")
            ObjectProvider<AlertChannel> provider = mock(ObjectProvider.class);
            when(provider.orderedStream()).thenAnswer(invocation -> List.of((AlertChannel) channel).stream());

            new AlertService(core, provider, recorded::add).alert("link.lost", "连接已断开", "内容");

            assertTrue(recorded.stream().noneMatch(event -> event.type() == TimelineEventType.ALERT_SENT),
                    "没发出去就不许记已报出: " + recorded);
            assertTrue(recorded.stream().anyMatch(event -> event.type() == TimelineEventType.ALERT_FAILED
                            && event.text().contains("发不出去")),
                    "要记成没发出去及原因: " + recorded);
        }

        @Test
        @DisplayName("总开关关着时告警不进队列，抛出说明原因的异常")
        void alertNotQueuedWhenMasterSwitchOff() {
            NovaCoreProperties core = new NovaCoreProperties();
            core.getPush().setEnabled(false);

            List<Map<String, Object>> deliveries = new ArrayList<>();
            QqAlertChannel channel = openChannel(core, (headers, params) -> {
                deliveries.add(params);
                return new JSONObject().fluentPut("code", 0);
            });

            IllegalStateException rejected = assertThrows(IllegalStateException.class,
                    () -> channel.send("标题", "正文"));
            assertTrue(rejected.getMessage().contains("全局推送开关"),
                    "异常要说清原因: " + rejected.getMessage());

            // 稍等片刻再数：若被错误地放进了队列，平台线程会在这一小段时间里把它发出去
            assertNothingDelivered(deliveries, "总开关关着，一条也不该进队列");
        }

        @Test
        @DisplayName("⚠️ 总开关关着时被拦下的告警不进重投队列——开关打开后也不许攒着补发")
        void blockedAlertDoesNotEnterRetryQueue() {
            NovaCoreProperties core = new NovaCoreProperties();
            core.getPush().setEnabled(false);

            QqAlertChannel channel = openChannel(core,
                    (headers, params) -> new JSONObject().fluentPut("code", 0));

            List<TimelineEvent> recorded = new ArrayList<>();
            @SuppressWarnings("unchecked")
            ObjectProvider<AlertChannel> provider = mock(ObjectProvider.class);
            when(provider.orderedStream()).thenAnswer(invocation -> List.of((AlertChannel) channel).stream());

            AlertService service = new AlertService(core, provider, recorded::add);
            service.alert("link.lost", "连接已断开", "内容");

            assertEquals(0, service.pendingCount(), "被总开关拦下算这一次的最终失败, 不进重投队列");
            assertTrue(recorded.stream().noneMatch(event -> event.type() == TimelineEventType.ALERT_SENT),
                    "没发出去就不许记已报出: " + recorded);
            assertEquals(1, recorded.stream().filter(event -> event.type() == TimelineEventType.ALERT_FAILED).count(),
                    "记一条没发出去及原因就够, 不许按重投轮数刷屏: " + recorded);
        }

        /**
         * 造一段必然盖住此刻的静音时段（前后各一小时，跨零点也成立）
         * <p>
         * 写死「23:00 ~ 08:00」会在白天的某几分钟假绿；闸门读的是墙钟，测试只好跟着现配。
         */
        private NovaCoreProperties quietHoursAroundNow() {
            NovaCoreProperties core = new NovaCoreProperties();
            DateTimeFormatter hhmm = DateTimeFormatter.ofPattern("HH:mm");
            LocalTime now = LocalTime.now();
            core.getPush().setQuietStart(now.minusHours(1).format(hhmm));
            core.getPush().setQuietEnd(now.plusHours(1).format(hhmm));

            assertFalse(new PushGate(core).allowed(), "前置条件: 此刻确在静音时段内");
            return core;
        }

        /**
         * 造一个只含指定通道的告警服务
         */
        private AlertService alertService(NovaCoreProperties core, AlertChannel channel) {
            @SuppressWarnings("unchecked")
            ObjectProvider<AlertChannel> provider = mock(ObjectProvider.class);
            when(provider.orderedStream()).thenAnswer(invocation -> List.of(channel).stream());
            return new AlertService(core, provider, TimelineWriter.NONE);
        }

        /**
         * 等到投递发生；超时即失败
         */
        private void assertDelivered(CountDownLatch delivered, String message) {
            try {
                assertTrue(delivered.await(2, TimeUnit.SECONDS), message);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail(message + "（等待被中断）");
            }
        }

        /**
         * 留出平台线程投递的时间后再断言一条也没发出去
         */
        private void assertNothingDelivered(List<Map<String, Object>> deliveries, String message) {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            assertTrue(deliveries.isEmpty(), message + "，实际投递: " + deliveries);
        }
    }

    /**
     * 没配机器人，或机器人掉线
     * <p>
     * 点「发一条测试」要如实说发不出去；真告警在日志页记发不出去。
     * 还有别的路能发出去时不整批再试，三路都发不出去才留下次再发。
     */
    @Nested
    @DisplayName("没配机器人或机器人掉线")
    class RobotMissingOrOffline {
        private static final String SAID_DELIVERED = "已向 QQ 发送一条测试告警，请确认是否收到。";

        private static final String SAID_NO_PLATFORM =
                "没有找到 NapCat 机器人";

        private static final String SAID_OFFLINE =
                "NapCat 机器人的 QQ 已经掉线";

        private static final String SAID_UNREACHABLE =
                "NapCat 机器人连不上";

        private static final String SAID_TOKEN =
                "NapCat 机器人的 Token 不对";

        private static final String SAID_NEVER_SEEN =
                "NapCat 机器人还没连上";

        private void assertReason(AlertService.TestResult result, String reason) {
            assertTrue(result.message().contains(reason), result.message());
            assertFalse(result.message().contains("qq-onebot"), result.message());
        }

        @Test
        @DisplayName("机器人在线时，「发一条测试」要说已经发出")
        void testSaysDeliveredWhenRobotOnline() {
            CountDownLatch delivered = new CountDownLatch(1);
            QqAlertChannel channel = openChannel(new NovaCoreProperties(), (headers, params) -> {
                delivered.countDown();
                return new JSONObject().fluentPut("code", 0).fluentPut("id", "m1");
            });

            AlertService.TestResult result = testQq(channel);

            assertEquals(AlertService.TestResult.Status.DELIVERED, result.status(), result.message());
            assertEquals(SAID_DELIVERED, result.message());
            assertDelivered(delivered, "在线时测试告警要真的发出去");
        }

        @Test
        @DisplayName("⚠️ 没配推送平台时，「发一条测试」不许说已经发出，要说清发不出去和原因")
        void testSaysCannotSendWhenPlatformMissing() {
            List<Map<String, Object>> deliveries = new ArrayList<>();
            Rig rig = rig(new NovaCoreProperties(), (headers, params) -> {
                deliveries.add(params);
                return new JSONObject().fluentPut("code", 0);
            }, false);

            AlertService.TestResult result = testQq(qq(rig));

            assertEquals(AlertService.TestResult.Status.FAILED, result.status(), result.message());
            assertReason(result, SAID_NO_PLATFORM);
            assertNothingDelivered(deliveries, "没配平台就不该把告警送出去");
        }

        @Test
        @DisplayName("⚠️ 配了但 QQ 掉线时，「发一条测试」不许说已经发出，要说清发不出去和原因")
        void testSaysCannotSendWhenAccountOffline() {
            List<Map<String, Object>> deliveries = new ArrayList<>();
            AlertService.TestResult result = testQq(channel(true, deliveries, state -> {
                state.httpOk("qq-onebot", "服务正常");
                state.accountOffline("qq-onebot", "QQ 账号已掉线");
            }));

            assertEquals(AlertService.TestResult.Status.FAILED, result.status(), result.message());
            assertReason(result, SAID_OFFLINE);
            assertNothingDelivered(deliveries, "QQ 掉线就不该把告警送出去");
        }

        @Test
        @DisplayName("⚠️ 配了但机器人连不上时，「发一条测试」不许说已经发出，要说清发不出去和原因")
        void testSaysCannotSendWhenRobotUnreachable() {
            List<Map<String, Object>> deliveries = new ArrayList<>();
            AlertService.TestResult result = testQq(channel(true, deliveries, state ->
                    state.httpFailed("qq-onebot", OneBotConnectionState.Kind.UNREACHABLE, "连接被拒绝")));

            assertEquals(AlertService.TestResult.Status.FAILED, result.status(), result.message());
            assertReason(result, SAID_UNREACHABLE);
            assertNothingDelivered(deliveries, "连不上就不该把告警送出去");
        }

        @Test
        @DisplayName("⚠️ Token 不对时，「发一条测试」不许说已经发出，要说清发不出去和 Token 不对")
        void testSaysCannotSendWhenTokenWrong() {
            List<Map<String, Object>> deliveries = new ArrayList<>();
            AlertService.TestResult result = testQq(channel(true, deliveries, state ->
                    state.httpFailed("qq-onebot", OneBotConnectionState.Kind.TOKEN_INVALID, "Token 不正确")));

            assertEquals(AlertService.TestResult.Status.FAILED, result.status(), result.message());
            assertReason(result, SAID_TOKEN);
            assertNothingDelivered(deliveries, "Token 不对就不该把告警送出去");
        }

        @Test
        @DisplayName("配置多个机器人时，QQ 掉线的告警原因带上通道名")
        void offlineAlertNamesTheConfiguredChannelWhenSeveralRobotsExist() {
            var settings = properties(PushTargetType.FRIEND.getCode(), 10000L);
            var first = new OneBotSender();
            first.setName(settings.getAlert().getPlatform());
            String platform = "another-robot";
            var second = new OneBotSender();
            second.setName(platform);
            settings.getSenders().addAll(List.of(first, second));
            settings.getAlert().setPlatform(platform);
            var rig = rig(new NovaCoreProperties(), (headers, params) -> null, true);
            when(rig.senders.getSender(platform)).thenReturn(Optional.of(new Sender()));
            rig.connections.httpOk(platform, "服务正常");
            rig.connections.accountOffline(platform, "QQ 账号已掉线");
            var channel = new QqAlertChannel(settings, rig.messages, rig.senders, rig.connections);

            assertOfflineReason(channel, "NapCat 机器人（" + platform + "）的 QQ 已经掉线");
        }

        private void assertOfflineReason(QqAlertChannel channel, String expectedStart) {
            var outcomes = new ArrayList<AlertChannel.SendResult>();
            channel.sendReporting("告警", "测试", outcomes::add);
            assertEquals(1, outcomes.size(), "QQ 掉线时应回报一次发送结果");
            var outcome = outcomes.get(0);
            var failure = assertThrows(IllegalStateException.class, () -> channel.send("告警", "测试"));
            var testResult = testQq(channel);
            assertAll(
                    () -> assertEquals(AlertChannel.SendResult.Status.FAILED, outcome.status()),
                    () -> assertTrue(outcome.reason().startsWith(expectedStart), "告警回调原因：" + outcome.reason()),
                    () -> assertTrue(failure.getMessage().startsWith(expectedStart), "同步发送异常：" + failure.getMessage()),
                    () -> assertEquals(outcome.reason(), failure.getMessage(), "同步和异步发送应给出同一句原因"),
                    () -> assertEquals(AlertService.TestResult.Status.FAILED, testResult.status()),
                    () -> assertTrue(testResult.message().endsWith(outcome.reason()), "试发也应给出同一句原因：" + testResult.message()));
        }

        @Test
        @DisplayName("⚠️ 平台在册但还没连上过时，「发一条测试」不许说已经发出")
        void testSaysCannotSendWhenConnectionNeverSeen() {
            List<Map<String, Object>> deliveries = new ArrayList<>();
            AlertService.TestResult result = testQq(channel(true, deliveries, state -> { }));

            assertEquals(AlertService.TestResult.Status.FAILED, result.status(), result.message());
            assertReason(result, SAID_NEVER_SEEN);
            assertNothingDelivered(deliveries, "还没连上过就不该把告警送出去");
        }

        @Test
        @DisplayName("只断了收事件的连接，或还不知道账号在不在线时，测试仍要说已经发出")
        void stillSaysDeliveredWhenPushPathIsOpen() {
            CountDownLatch websocketDelivered = new CountDownLatch(1);
            Rig onlineEnough = rig(new NovaCoreProperties(), (headers, params) -> {
                websocketDelivered.countDown();
                return new JSONObject().fluentPut("code", 0).fluentPut("id", "m1");
            }, true);
            onlineEnough.connections.httpOk("qq-onebot", "服务正常");
            onlineEnough.connections.accountOnline("qq-onebot", "在线");
            onlineEnough.connections.websocketDisconnected("qq-onebot", "已断开");
            AlertService.TestResult websocketResult = testQq(qq(onlineEnough));
            assertEquals(SAID_DELIVERED, websocketResult.message());
            assertDelivered(websocketDelivered, "只断了收事件的连接，消息仍要发得出去");

            Rig unknownAccount = rig(new NovaCoreProperties(), (headers, params) ->
                    new JSONObject().fluentPut("code", 0).fluentPut("id", "m2"), true);
            unknownAccount.connections.httpOk("qq-onebot", "服务正常");
            AlertService.TestResult unknown = testQq(qq(unknownAccount));
            assertEquals(AlertService.TestResult.Status.DELIVERED, unknown.status(), unknown.message());
            assertEquals(SAID_DELIVERED, unknown.message());
        }

        @Test
        @DisplayName("QQ 掉线时日志页时间线的告警原因显示机器人名，另外两路照发且不整批重试")
        void realAlertUsesRobotNameInTimelineAndKeepsOtherChannels() {
            NovaCoreProperties core = new NovaCoreProperties();
            List<TimelineEvent> recorded = new ArrayList<>();
            QqAlertChannel channel = offlineChannel();
            AlertService service = serviceOf(core, List.of(
                    channel,
                    new Sibling("mail", "邮件", false),
                    new Sibling("webhook", "Webhook", false)), recorded);

            service.alert("link.lost", "连接已断开", "内容");

            assertEquals(0, service.pendingCount(), "还有路发出去了，不许整批再试");
            TimelineEvent failed = recorded.stream().filter(event -> "QQ".equals(event.channel())
                            && event.type() == TimelineEventType.ALERT_FAILED
                            && event.text().contains("发不出去")).findFirst()
                    .orElseThrow(() -> new AssertionError("日志页要记 QQ 发不出去：" + recorded));
            String reason = failed.detail().getOrDefault("reason", "");
            assertAll(
                    () -> assertTrue(reason.startsWith(SAID_OFFLINE), "时间线展开明细：" + reason),
                    () -> assertFalse((failed.text() + reason).contains("qq-onebot"), "时间线泄露通道内部名：" + failed),
                    () -> assertOfflineReason(channel, SAID_OFFLINE));
            assertTrue(recorded.stream().noneMatch(event -> "QQ".equals(event.channel())
                            && event.type() == TimelineEventType.ALERT_SENT),
                    "发不出去不许记已报出: " + recorded);
            assertTrue(recorded.stream().anyMatch(event -> "邮件".equals(event.channel())
                            && event.type() == TimelineEventType.ALERT_SENT
                            && event.text().contains("已报出")),
                    "邮件要照发: " + recorded);
            assertTrue(recorded.stream().anyMatch(event -> "Webhook".equals(event.channel())
                            && event.type() == TimelineEventType.ALERT_SENT
                            && event.text().contains("已报出")),
                    "Webhook 要照发: " + recorded);
        }

        @Test
        @DisplayName("⚠️ 三路都发不出去才留下次再发")
        void realAlertRetriesOnlyWhenEveryChannelFails() {
            NovaCoreProperties core = new NovaCoreProperties();
            List<TimelineEvent> recorded = new ArrayList<>();
            AlertService service = serviceOf(core, List.of(
                    offlineChannel(),
                    new Sibling("mail", "邮件", true),
                    new Sibling("webhook", "Webhook", true)), recorded);

            service.alert("link.lost", "连接已断开", "内容");

            assertEquals(1, service.pendingCount(), "三路都发不出去才留下次再发");
            assertEquals(3, recorded.stream().filter(event -> event.type() == TimelineEventType.ALERT_FAILED).count(),
                    recorded.toString());
            assertTrue(recorded.stream().noneMatch(event -> event.type() == TimelineEventType.ALERT_SENT),
                    "没有一路发出去，不许记已报出: " + recorded);
        }

        @Test
        @DisplayName("普通推送没配平台时照旧丢掉，不许改成抛出去")
        void normalPushStillDroppedWhenPlatformMissing() {
            Rig rig = rig(new NovaCoreProperties(), (headers, params) -> {
                throw new IllegalStateException("没配平台的普通推送不该发出去");
            }, false);
            Message message = Message.create("qq-onebot", PushTargetType.FRIEND, 10000L, "普通一条").get(0);

            assertDoesNotThrow(() -> rig.messages.send(message));
        }

        private QqAlertChannel offlineChannel() {
            var settings = properties(PushTargetType.FRIEND.getCode(), 10000L);
            String platform = settings.getAlert().getPlatform();
            var sender = new OneBotSender();
            sender.setName(platform);
            settings.getSenders().add(sender);
            var rig = rig(new NovaCoreProperties(), (headers, params) -> null, true);
            rig.connections.httpOk(platform, "服务正常");
            rig.connections.accountOffline(platform, "QQ 账号已掉线");
            return new QqAlertChannel(settings, rig.messages, rig.senders, rig.connections);
        }

        private QqAlertChannel channel(boolean platformRegistered, List<Map<String, Object>> deliveries,
                                       java.util.function.Consumer<OneBotConnectionState> prepare) {
            Rig rig = rig(new NovaCoreProperties(), (headers, params) -> {
                deliveries.add(params);
                return new JSONObject().fluentPut("code", 0);
            }, platformRegistered);
            prepare.accept(rig.connections);
            return qq(rig);
        }

        private AlertService.TestResult testQq(QqAlertChannel channel) {
            return serviceOf(new NovaCoreProperties(), List.of(channel), new ArrayList<>()).test("qq");
        }

        private AlertService serviceOf(NovaCoreProperties core, List<AlertChannel> channels, List<TimelineEvent> recorded) {
            @SuppressWarnings("unchecked")
            ObjectProvider<AlertChannel> provider = mock(ObjectProvider.class);
            when(provider.orderedStream()).thenAnswer(invocation -> channels.stream());
            return new AlertService(core, provider, recorded::add);
        }

        private void assertDelivered(CountDownLatch delivered, String message) {
            try {
                assertTrue(delivered.await(2, TimeUnit.SECONDS), message);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail(message + "（等待被中断）");
            }
        }

        private void assertNothingDelivered(List<Map<String, Object>> deliveries, String message) {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            assertTrue(deliveries.isEmpty(), message + "，实际投递: " + deliveries);
        }
    }

    /**
     * 入队后才发不出去
     * <p>
     * 入队前就发不出去的几类已经如实拦下了，但入队之后才失败的仍记「已报出」、
     * 不重投。真实故障：告警的 QQ 号不是机器人好友（或机器人被踢出群）——
     * OneBot 回业务失败，这一类体检永远抓不到。日志页却记着「QQ已报出」，也不重投；
     * 点「发一条测试」，界面说发了。
     */
    @Nested
    @DisplayName("入队后才发不出去")
    class PostEnqueueFailure {

        /**
         * 用户故障：告警的 QQ 号不是机器人好友。
         * 修复前：测试说发了，真告警记已报出且不重投——人什么也没收到，日志页却说发了。
         * 夹具走真链：真 NovaMessageSender，发送端回 OneBotHttpService.send:193 的 API_ERROR 形。
         */
        @Test
        @DisplayName("⚠️ 告警的 QQ 号不是好友时，测试不许说已发出；真告警记发不出去并入重投")
        void apiBusinessFailureReportsHonestly() {
            NovaCoreProperties core = new NovaCoreProperties();
            List<TimelineEvent> recorded = new ArrayList<>();
            CountDownLatch alertResultArrived = new CountDownLatch(1);

            Rig rig = rig(core, (headers, params) ->
                    new JSONObject().fluentPut("code", 2)
                            .fluentPut("message", "OneBot API 返回错误代码: 好友不存在")
                            .fluentPut("id", null), true);
            markOnline(rig.connections);
            QqAlertChannel channel = qq(rig);

            @SuppressWarnings("unchecked")
            ObjectProvider<AlertChannel> provider = mock(ObjectProvider.class);
            when(provider.orderedStream()).thenAnswer(invocation -> List.of((AlertChannel) channel).stream());
            AlertService service = new AlertService(core, provider, event -> {
                recorded.add(event);
                alertResultArrived.countDown();
            });

            // 真告警：入队后发送端回业务失败
            service.alert("qq.not.friend", "告警的 QQ 号不是好友", "内容");
            try {
                assertTrue(alertResultArrived.await(3, TimeUnit.SECONDS),
                        "要等到真结果再断言");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("等待被中断");
            }

            assertTrue(recorded.stream().anyMatch(e -> e.type() == TimelineEventType.ALERT_FAILED
                            && e.text().contains("发不出去")),
                    "日志页要记发不出去: " + recorded);
            assertTrue(recorded.stream().noneMatch(e -> e.type() == TimelineEventType.ALERT_SENT),
                    "没发出去就不许记已报出: " + recorded);

            // 等重投入队（时间线先记、再入队，中间有极短窗口）
            long deadline = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < deadline && service.pendingCount() == 0) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            assertEquals(1, service.pendingCount(), "没发出去要入重投");

            // 发一条测试：等到真结果再回话
            AlertService.TestResult result = service.test("qq");
            assertNotEquals(AlertService.TestResult.Status.DELIVERED, result.status(),
                    "发不出去就不许说已发出: " + result.message());
            assertTrue(result.message().contains("发不出去"),
                    "要说清发不出去: " + result.message());
        }

        /**
         * 用户故障：告警的 QQ 号不是机器人好友（或被踢出群），OneBot 回业务失败。
         * 抓的是「排障时时间线详情和测试回话里都没有 NapCat 那句原话」——
         * 人只知道「发不出去」，不知道为什么，还得去翻工程日志。
         */
        @Test
        @DisplayName("⚠️ 业务失败时 NapCat 原话进时间线详情，也进测试回话")
        void businessFailureReasonInTimelineDetailAndTestReply() {
            NovaCoreProperties core = new NovaCoreProperties();
            List<TimelineEvent> recorded = new ArrayList<>();
            CountDownLatch alertResultArrived = new CountDownLatch(1);

            Rig rig = rig(core, (headers, params) ->
                    new JSONObject().fluentPut("code", 2)
                            .fluentPut("message", "OneBot API 返回错误代码: 好友不存在")
                            .fluentPut("id", null), true);
            markOnline(rig.connections);
            QqAlertChannel channel = qq(rig);

            @SuppressWarnings("unchecked")
            ObjectProvider<AlertChannel> provider = mock(ObjectProvider.class);
            when(provider.orderedStream()).thenAnswer(invocation -> List.of((AlertChannel) channel).stream());
            AlertService service = new AlertService(core, provider, event -> {
                recorded.add(event);
                alertResultArrived.countDown();
            });

            service.alert("qq.not.friend2", "告警的 QQ 号不是好友", "内容");
            try {
                assertTrue(alertResultArrived.await(3, TimeUnit.SECONDS), "要等到真结果再断言");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("等待被中断");
            }

            assertTrue(recorded.stream().anyMatch(e -> e.type() == TimelineEventType.ALERT_FAILED
                            && e.detail().getOrDefault("reason", "").contains("好友不存在")),
                    "NapCat 原话要进时间线详情: " + recorded);

            AlertService.TestResult result = service.test("qq");
            assertNotEquals(AlertService.TestResult.Status.DELIVERED, result.status(), result.message());
            assertTrue(result.message().contains("好友不存在"),
                    "NapCat 原话要进测试回话: " + result.message());
        }

        /**
         * 用户故障：OneBot 掉线很久，队列堆满，新告警把最旧的挤掉。
         * 抓的是「被挤掉的那条在日志页查无此事、也不重投」——
         * 人看到的是「最该知道的那条旧告警消失了」。
         */
        @Test
        @DisplayName("⚠️ 队列挤掉走告警链 → 记发不出去，入重投")
        void queueSqueezeRecordsFailureAndEntersRetry() throws Exception {
            NovaCoreProperties core = new NovaCoreProperties();
            List<TimelineEvent> recorded = new CopyOnWriteArrayList<>();

            Rig rig = rig(core, (headers, params) ->
                    new JSONObject().fluentPut("code", 0).fluentPut("id", "m1"), true);
            markOnline(rig.connections);
            QqAlertChannel channel = qq(rig);

            // 把队列换成容量 2 的，免得真填 500 条
            Field queueMapField = NovaMessageSender.class.getDeclaredField("queueMap");
            queueMapField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, BlockingQueue<Message>> queueMap =
                    (Map<String, BlockingQueue<Message>>) queueMapField.get(rig.messages);
            queueMap.put("qq-onebot", new LinkedBlockingQueue<>(2));

            @SuppressWarnings("unchecked")
            ObjectProvider<AlertChannel> provider = mock(ObjectProvider.class);
            when(provider.orderedStream()).thenAnswer(invocation -> List.of((AlertChannel) channel).stream());
            AlertService service = new AlertService(core, provider, recorded::add);

            service.alert("key1", "第一条", "内容");
            service.alert("key2", "第二条", "内容");
            service.alert("key3", "第三条", "内容");

            // 失败回调先记时间线、再入重投，等入队后再检查两项结果。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (service.pendingCount() == 0 && System.nanoTime() < deadline) {
                TimeUnit.MILLISECONDS.sleep(10);
            }

            assertTrue(recorded.stream().anyMatch(e -> e.text().contains("发不出去")),
                    "被挤掉的那条要记发不出去: " + recorded);
            assertEquals(1, service.pendingCount(), "被挤掉的那条要入重投");
        }

        /**
         * 用户故障：QQ 那边回得慢（请求到了、回话没回来），同一条告警 QQ 上收到两条。
         * 抓的是「送达不明被记成发不出去并重投」——群里多一条一样的。
         */
        @Test
        @DisplayName("⚠️ 送达不明 → 记送达不明，不入重投")
        void deliveryUnknownRecordsUncertainAndDoesNotRetry() {
            NovaCoreProperties core = new NovaCoreProperties();
            List<TimelineEvent> recorded = new ArrayList<>();
            CountDownLatch alertResultArrived = new CountDownLatch(1);

            Rig rig = rig(core, (headers, params) ->
                    new JSONObject()
                            .fluentPut(Sender.LocalDelivery.DELIVERY_UNKNOWN, true)
                            .fluentPut("message", "没等到回包"), true);
            markOnline(rig.connections);
            QqAlertChannel channel = qq(rig);

            @SuppressWarnings("unchecked")
            ObjectProvider<AlertChannel> provider = mock(ObjectProvider.class);
            when(provider.orderedStream()).thenAnswer(invocation -> List.of((AlertChannel) channel).stream());
            AlertService service = new AlertService(core, provider, event -> {
                recorded.add(event);
                alertResultArrived.countDown();
            });

            service.alert("qq.uncertain", "送达不明的告警", "内容");
            try {
                assertTrue(alertResultArrived.await(3, TimeUnit.SECONDS), "要等到真结果再断言");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("等待被中断");
            }

            assertTrue(recorded.stream().anyMatch(e -> e.text().contains("送达不明")),
                    "要记送达不明: " + recorded);
            assertTrue(recorded.stream().noneMatch(e -> e.text().contains("发不出去")),
                    "不许记发不出去: " + recorded);
            assertEquals(0, service.pendingCount(), "送达不明不入重投");

            AlertService.TestResult result = service.test("qq");
            assertTrue(result.message().contains("无法确定是否送达") || result.message().contains("送达不明"),
                    "测试回话要说清送达不明: " + result.message());
        }

        /**
         * 用户故障：机器人配置刚被删掉的那一刻来了告警。
         * 抓的是「日志页、重投里都查不到它」——
         * 点「发一条测试」还干等满 10 秒才说没等到结果。
         */
        @Test
        @DisplayName("⚠️ 找不到平台 → 失败回调跑到，告警记发不出去")
        void platformNotFoundRunsFailureCallbackAndRecordsFailure() {
            NovaCoreProperties core = new NovaCoreProperties();
            List<TimelineEvent> recorded = new ArrayList<>();

            // 第一次查得到平台（过 validateCanSend），第二次查不到（enqueue 里丢）
            Sender target = new Sender();
            target.setName("qq-onebot");
            target.setUrl("http://127.0.0.1:7827/onebot/send");
            target.setDelay(0);
            target.setLocalDelivery((headers, params) ->
                    new JSONObject().fluentPut("code", 0).fluentPut("id", "m1"));

            NovaSenderService senders = mock(NovaSenderService.class);
            when(senders.getSender("qq-onebot"))
                    .thenReturn(Optional.of(target))
                    .thenReturn(Optional.empty());

            @SuppressWarnings("unchecked")
            ObjectProvider<AtAllPermissionResolver> resolvers = mock(ObjectProvider.class);
            when(resolvers.iterator()).thenAnswer(invocation -> List.<AtAllPermissionResolver>of().iterator());

            NovaMessageSender messages = new NovaMessageSender(mock(HttpUtil.class), senders,
                    new PushActivityRecorder(TimelineWriter.NONE), new PushGate(core), TimelineWriter.NONE,
                    new AtAllQuotaService(core), resolvers,
                    new FirstPushTipService(new NovaStateStore(core)));

            OneBotConnectionState connections = new OneBotConnectionState();
            markOnline(connections);
            QqAlertChannel channel = new QqAlertChannel(
                    properties(PushTargetType.FRIEND.getCode(), 10000L), messages, senders, connections);

            @SuppressWarnings("unchecked")
            ObjectProvider<AlertChannel> provider = mock(ObjectProvider.class);
            when(provider.orderedStream()).thenAnswer(invocation -> List.of((AlertChannel) channel).stream());
            AlertService service = new AlertService(core, provider, recorded::add);

            service.alert("platform.gone", "找不到平台", "内容");

            assertTrue(recorded.stream().anyMatch(e -> e.text().contains("发不出去")),
                    "找不到平台要记发不出去: " + recorded);
        }
    }

    private static final class Sibling implements AlertChannel {
        private final String id;

        private final String name;

        private final boolean fail;

        private Sibling(String id, String name, boolean fail) {
            this.id = id;
            this.name = name;
            this.fail = fail;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public boolean isAvailable() {
            return true;
        }

        @Override
        public void send(String subject, String content) {
            if (fail) {
                throw new IllegalStateException("这一路发不出去");
            }
        }
    }

    private static final class Rig {
        private final NovaMessageSender messages;

        private final NovaSenderService senders;

        private final OneBotConnectionState connections;

        private Rig(NovaMessageSender messages, NovaSenderService senders, OneBotConnectionState connections) {
            this.messages = messages;
            this.senders = senders;
            this.connections = connections;
        }
    }

    /**
     * 不查在线、平台表是空的。只给「配没配好」那几格用，它们并不发送。
     */
    private QqAlertChannel bare(OneBotAdapterPluginProperties properties, NovaMessageSender sender) {
        return new QqAlertChannel(properties, sender, mock(NovaSenderService.class), new OneBotConnectionState());
    }

    /**
     * 平台已添加，机器人在线。静音与总开关那几格要走到发送那一步。
     */
    private QqAlertChannel openChannel(NovaCoreProperties core, Sender.LocalDelivery delivery) {
        Rig rig = rig(core, delivery, true);
        markOnline(rig.connections);
        return qq(rig);
    }

    private QqAlertChannel qq(Rig rig) {
        return new QqAlertChannel(properties(PushTargetType.FRIEND.getCode(), 10000L),
                rig.messages, rig.senders, rig.connections);
    }

    private static void markOnline(OneBotConnectionState state) {
        state.httpOk("qq-onebot", "服务正常");
        state.accountOnline("qq-onebot", "在线");
    }

    /**
     * 真的发送器：真闸门、真平台线程，只在最末端的投递处替换成进程内回调
     */
    private Rig rig(NovaCoreProperties core, Sender.LocalDelivery delivery, boolean platformRegistered) {
        Sender target = new Sender();
        target.setName("qq-onebot");
        target.setUrl("http://127.0.0.1:7827/onebot/send");
        target.setDelay(0);
        target.setLocalDelivery(delivery);

        NovaSenderService senders = mock(NovaSenderService.class);
        when(senders.getSender("qq-onebot")).thenReturn(platformRegistered ? Optional.of(target) : Optional.empty());

        @SuppressWarnings("unchecked")
        ObjectProvider<AtAllPermissionResolver> resolvers = mock(ObjectProvider.class);
        when(resolvers.iterator()).thenAnswer(invocation -> List.<AtAllPermissionResolver>of().iterator());

        NovaMessageSender messages = new NovaMessageSender(mock(HttpUtil.class), senders,
                new PushActivityRecorder(TimelineWriter.NONE), new PushGate(core), TimelineWriter.NONE,
                new AtAllQuotaService(core), resolvers,
                new FirstPushTipService(new NovaStateStore(core)));
        return new Rig(messages, senders, new OneBotConnectionState());
    }

    /**
     * 构造告警配置
     * @param type 目标类型
     * @param num 群号或 QQ 号
     * @return 配置
     */
    private OneBotAdapterPluginProperties properties(int type, Long num) {
        OneBotAdapterPluginProperties properties = new OneBotAdapterPluginProperties();
        properties.getAlert().setPlatform("qq-onebot");
        properties.getAlert().setType(type);
        properties.getAlert().setNum(num);
        return properties;
    }
}
