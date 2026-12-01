package org.frostnova.nova.core.sender;

import org.frostnova.nova.core.plugin.push.AtAllPermissionResolver;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.health.PushActivityRecorder;
import org.frostnova.nova.core.model.Message;
import org.frostnova.nova.core.model.Sender;
import org.frostnova.nova.core.service.push.NovaSenderService;
import org.frostnova.nova.core.plugin.data.TimelineEvent;
import org.frostnova.nova.core.plugin.data.TimelineWriter;
import org.frostnova.nova.core.util.HttpUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 消息发送器测试
 * <p>
 * 覆盖投递环节的三处加固：网络抖动重试、响应缺字段不再空指针、静音时不投递。
 */
@DisplayName("消息发送器")
class NovaMessageSenderTest {
    private static final String PLATFORM = "qq-onebot";

    @Test
    @DisplayName("运行中的平台线程每条消息后使用当前间隔，负数按零处理")
    void platformThreadUsesCurrentDelayAfterEachMessage() throws InterruptedException {
        Sender target = new Sender(PLATFORM, "http://127.0.0.1:7827/onebot/send", 2000);
        target.setLocalDelivery((headers, params) -> JSONObject.of("code", 0));
        BlockingQueue<Long> delays = new LinkedBlockingQueue<>();
        NovaMessageSender sender = spy(localSender(mock(HttpUtil.class), target));
        doAnswer(invocation -> {
            delays.add(invocation.getArgument(0));
            return null;
        }).when(sender).waitForNextMessage(anyLong());

        try {
            sender.send(message());
            assertEquals(Long.valueOf(2000), delays.poll(10, TimeUnit.SECONDS));
            target.setDelay(1000);
            sender.send(message());
            assertEquals(Long.valueOf(1000), delays.poll(10, TimeUnit.SECONDS));
            target.setDelay(-1);
            sender.send(message());
            assertEquals(Long.valueOf(0), delays.poll(10, TimeUnit.SECONDS));
        } finally {
            sender.shutdown();
        }
    }

    @Test
    @DisplayName("请求失败应重试, 成功后不再继续")
    void retriesOnFailure() {
        HttpUtil http = mock(HttpUtil.class);
        AtomicInteger attempts = new AtomicInteger();

        when(http.postJson(anyString(), anyMap(), anyMap())).thenAnswer(invocation -> {
            if (attempts.incrementAndGet() < 3) {
                throw new IllegalStateException("连接被拒绝");
            }
            return new JSONObject().fluentPut("code", 0).fluentPut("id", "m1");
        });

        JSONObject result = sender(http).sendNow(message());

        assertEquals(3, attempts.get(), "应重试到第三次");
        assertEquals(0, result.getInteger("code"));
    }

    @Test
    @DisplayName("重试用尽后应返回错误结果, 而非抛出异常")
    void returnsErrorAfterRetriesExhausted() {
        HttpUtil http = mock(HttpUtil.class);
        when(http.postJson(anyString(), anyMap(), anyMap())).thenThrow(new IllegalStateException("连接被拒绝"));

        JSONObject result = sender(http).sendNow(message());

        assertNotNull(result);
        assertNotEquals(0, result.getInteger("code"));
        assertTrue(result.getString("message").contains("投递失败"), result.getString("message"));
    }

    @Test
    @DisplayName("响应缺少 code 字段时不应空指针")
    void toleratesMissingCode() {
        HttpUtil http = mock(HttpUtil.class);
        // 缺 code 字段时旧实现会在自动拆箱处抛出 NPE，表现为消息静默丢失而日志指向别处
        when(http.postJson(anyString(), anyMap(), anyMap())).thenReturn(new JSONObject().fluentPut("msg", "ok"));

        assertDoesNotThrow(() -> sender(http).sendNow(message()));
    }

    @Test
    @DisplayName("静音期间入队的消息应被丢弃, 但测试消息不受影响")
    void quietHoursBlockQueueButNotTestMessage() {
        HttpUtil http = mock(HttpUtil.class);
        when(http.postJson(anyString(), anyMap(), anyMap())).thenReturn(new JSONObject().fluentPut("code", 0));

        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getPush().setEnabled(false);

        NovaMessageSender messageSender = sender(http, properties);

        messageSender.send(message());
        assertEquals(0, messageSender.getPendingCount(), "全局开关关闭时不应入队");

        // 测试消息用于验证配置，被静音拦下只会让人误以为配置又出了问题
        assertDoesNotThrow(() -> messageSender.sendNow(message()));
        verify(http, atLeastOnce()).postJson(anyString(), anyMap(), anyMap());
    }

    @Test
    @DisplayName("静音时段里普通消息照旧被丢弃")
    void quietHoursStillDropNormalMessages() {
        HttpUtil http = okHttp();
        NovaMessageSender sender = sender(http, quietHoursAroundNow());

        sender.send(message());
        assertEquals(0, sender.getPendingCount(), "静音时段里普通消息不该入队");

        // 留出平台线程投递的时间再数一次：若被错误地放行，它会在这段时间里发出去
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        verify(http, never()).postJson(anyString(), anyMap(), anyMap());
    }

    @Test
    @DisplayName("静音时段里告警消息照进队列并投递")
    void sendAlertBypassesQuietHours() {
        HttpUtil http = okHttp();
        NovaMessageSender sender = sender(http, quietHoursAroundNow());

        sender.sendAlert(message());

        verify(http, timeout(2000).atLeastOnce()).postJson(anyString(), anyMap(), anyMap());
    }

    @Test
    @DisplayName("总开关关着时告警消息不进队列, 抛出说明原因的异常")
    void sendAlertThrowsWhenMasterSwitchOff() {
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getPush().setEnabled(false);
        NovaMessageSender sender = sender(okHttp(), properties);

        IllegalStateException rejected = assertThrows(IllegalStateException.class,
                () -> sender.sendAlert(message()));
        assertTrue(rejected.getMessage().contains("全局推送开关"),
                "异常要说清原因: " + rejected.getMessage());
        assertEquals(0, sender.getPendingCount(), "总开关关着时告警不该入队");
    }

    @Test
    @DisplayName("告警送达后不跟首推用法提示——提示教的是推送怎么用，跟在出事的通报后面是另一件事")
    void alertDoesNotCarryFirstPushTip() {
        HttpUtil http = okHttp();
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getPush().setFirstPushTip(true);
        NovaMessageSender sender = sender(http, properties);

        sender.sendAlert(message());

        // 恰好一条：告警本体。用法提示若跟了来，会是紧跟其后的第二条
        verify(http, timeout(2000).times(1)).postJson(anyString(), any(), any());

        // 留出「紧跟其后」的那条提示的时间再数总数，一条也不许多
        try {
            Thread.sleep(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        verify(http, times(1)).postJson(anyString(), any(), any());

        // 告警也没有把这个会话的一次性提示用掉：随后的第一条普通推送仍要带上它
        sender.send(message());
        verify(http, timeout(2000).times(3)).postJson(anyString(), any(), any());
    }

    /**
     * 造一段必然盖住此刻的静音时段（前后各一小时，跨零点也成立）
     * <p>
     * 写死「23:00 ~ 08:00」会在白天的某几分钟假绿；闸门读的是墙钟，测试只好跟着现配。
     */
    private NovaCoreProperties quietHoursAroundNow() {
        NovaCoreProperties properties = new NovaCoreProperties();
        DateTimeFormatter hhmm = DateTimeFormatter.ofPattern("HH:mm");
        LocalTime now = LocalTime.now();
        properties.getPush().setQuietStart(now.minusHours(1).format(hhmm));
        properties.getPush().setQuietEnd(now.plusHours(1).format(hhmm));

        assertFalse(new PushGate(properties).allowed(), "前置条件: 此刻确在静音时段内");
        return properties;
    }

    private Message message() {
        List<Message> messages = Message.create(PLATFORM, PushTargetType.GROUP, 12345L, "测试内容");
        Message message = messages.get(0);
        message.setCreateTime(Instant.now());
        return message;
    }

    private NovaMessageSender sender(HttpUtil http) {
        return sender(http, new NovaCoreProperties());
    }

    @Test
    @DisplayName("@全体成员 独占一条时，超配额应整条跳过而不是发出一条空消息")
    void skipsStandaloneAtAllWhenQuotaExhausted() {
        // Message.create 在 {next} 处就把消息拆开了，at_all 拼出的
        // 「{at=all}{next}正文」会变成两条，第一条只有占位符
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getPush().setAtAllDailyLimit(1);

        HttpUtil http = okHttp();
        NovaMessageSender sender = sender(http, properties);

        sender.sendNow(standaloneAtAll());
        sender.sendNow(standaloneAtAll());

        ArgumentCaptor<Map<String, Object>> captor = paramsCaptor();
        // 第二条整条跳过，因此只该有一次投递
        verify(http, times(1)).postJson(anyString(), any(), captor.capture());
        assertEquals("{at=all}", captor.getValue().get("content"));
    }

    @Test
    @DisplayName("@全体成员 与正文同条时，超配额应只摘掉占位符、保留正文")
    void stripsAtAllButKeepsContent() {
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getPush().setAtAllDailyLimit(1);

        HttpUtil http = okHttp();
        NovaMessageSender sender = sender(http, properties);

        sender.sendNow(inlineAtAll());
        sender.sendNow(inlineAtAll());

        ArgumentCaptor<Map<String, Object>> captor = paramsCaptor();
        verify(http, times(2)).postJson(anyString(), any(), captor.capture());
        assertTrue(String.valueOf(captor.getAllValues().get(0).get("content")).contains("{at=all}"));
        assertFalse(String.valueOf(captor.getAllValues().get(1).get("content")).contains("{at=all}"));
        assertTrue(String.valueOf(captor.getAllValues().get(1).get("content")).contains("开播啦"),
                "正文必须保留");
    }

    @Test
    @DisplayName("私聊不占 @全体成员 的配额")
    void privateChatDoesNotConsumeQuota() {
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getPush().setAtAllDailyLimit(1);

        HttpUtil http = okHttp();
        NovaMessageSender sender = sender(http, properties);

        sender.sendNow(Message.create(PLATFORM, PushTargetType.FRIEND, 10000L, "{at=all}开播啦").get(0));
        // 私聊没消耗额度，群聊这一条仍应保留占位符
        sender.sendNow(inlineAtAll());

        ArgumentCaptor<Map<String, Object>> captor = paramsCaptor();
        verify(http, times(2)).postJson(anyString(), any(), captor.capture());
        assertTrue(String.valueOf(captor.getAllValues().get(1).get("content")).contains("{at=all}"));
    }

    @Test
    @DisplayName("机器人没有 @全体成员 权限时应摘掉占位符")
    void stripsAtAllWithoutPermission() {
        // 实测过：无权限的账号经 OneBot 接口发 at:all 竟能真的 @ 到全体，
        // 那是 QQ 的漏洞。钻这个空子有风控风险，因此自己先拦下
        HttpUtil http = okHttp();
        List<TimelineEvent> events = new java.util.ArrayList<>();
        NovaMessageSender sender = sender(http, new NovaCoreProperties(), false,
                new PushActivityRecorder(TimelineWriter.NONE), events::add);

        sender.sendNow(inlineAtAll());

        ArgumentCaptor<Map<String, Object>> captor = paramsCaptor();
        verify(http).postJson(anyString(), any(), captor.capture());
        assertFalse(String.valueOf(captor.getValue().get("content")).contains("{at=all}"));
        assertTrue(String.valueOf(captor.getValue().get("content")).contains("开播啦"), "正文必须保留");
        assertEquals("机器人不是群主或管理员", events.get(0).detail().get("reason"));
    }

    @Test
    @DisplayName("没有权限时不应消耗配额——那份额度是全账号共享的")
    void noPermissionDoesNotConsumeQuota() {
        NovaCoreProperties properties = new NovaCoreProperties();
        properties.getPush().setAtAllDailyLimit(1);

        HttpUtil http = okHttp();
        // 无权限的会话连发两次，都应只是被摘掉，而不该把那 1 次额度吃掉
        NovaMessageSender denied = sender(http, properties, false);
        denied.sendNow(inlineAtAll());
        denied.sendNow(inlineAtAll());

        // 换一个有权限的发送器共用同一份配置，若额度已被吃掉这里就会被摘
        NovaMessageSender allowed = sender(http, properties, true);
        allowed.sendNow(inlineAtAll());

        ArgumentCaptor<Map<String, Object>> captor = paramsCaptor();
        verify(http, times(3)).postJson(anyString(), any(), captor.capture());
        assertTrue(String.valueOf(captor.getAllValues().get(2).get("content")).contains("{at=all}"),
                "有权限的那条应仍保有额度");
    }

    @Test
    @DisplayName("有权限时应照常发出 @全体成员")
    void keepsAtAllWithPermission() {
        HttpUtil http = okHttp();
        NovaMessageSender sender = sender(http, new NovaCoreProperties(), true);

        sender.sendNow(inlineAtAll());

        ArgumentCaptor<Map<String, Object>> captor = paramsCaptor();
        verify(http).postJson(anyString(), any(), captor.capture());
        assertTrue(String.valueOf(captor.getValue().get("content")).contains("{at=all}"));
    }

    @Test
    @DisplayName("没有任何适配器认领该平台时应放行，保持原有行为")
    void allowsWhenNoResolver() {
        HttpUtil http = okHttp();
        NovaMessageSender sender = sender(http, new NovaCoreProperties(), null);

        sender.sendNow(inlineAtAll());

        ArgumentCaptor<Map<String, Object>> captor = paramsCaptor();
        verify(http).postJson(anyString(), any(), captor.capture());
        assertTrue(String.valueOf(captor.getValue().get("content")).contains("{at=all}"));
    }

    private HttpUtil okHttp() {
        HttpUtil http = mock(HttpUtil.class);
        when(http.postJson(anyString(), any(), any())).thenReturn(
                new JSONObject().fluentPut("code", 0).fluentPut("id", "1"));
        return http;
    }

    private Message standaloneAtAll() {
        return Message.create(PLATFORM, PushTargetType.GROUP, 10000003L, "{at=all}{next}开播啦").get(0);
    }

    private Message inlineAtAll() {
        return Message.create(PLATFORM, PushTargetType.GROUP, 10000003L, "{at=all} 开播啦").get(0);
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<Map<String, Object>> paramsCaptor() {
        return ArgumentCaptor.forClass(Map.class);
    }

    private NovaMessageSender sender(HttpUtil http, NovaCoreProperties properties) {
        Sender target = new Sender();
        target.setName(PLATFORM);
        target.setUrl("http://127.0.0.1:7827/onebot/send");
        target.setDelay(0);

        NovaSenderService senderService = mock(NovaSenderService.class);
        when(senderService.getSender(PLATFORM)).thenReturn(Optional.of(target));

        return sender(http, properties, null);
    }

    /**
     * 造一个带指定权限判定的发送器；resolver 为 null 表示没有任何适配器认领该平台
     */
    private NovaMessageSender sender(HttpUtil http, NovaCoreProperties properties, Boolean canAtAll) {
        return sender(http, properties, canAtAll, new PushActivityRecorder(TimelineWriter.NONE));
    }

    private NovaMessageSender sender(HttpUtil http, NovaCoreProperties properties, Boolean canAtAll,
                                     PushActivityRecorder recorder) {
        return sender(http, properties, canAtAll, recorder, TimelineWriter.NONE);
    }

    private NovaMessageSender sender(HttpUtil http, NovaCoreProperties properties, Boolean canAtAll,
                                     PushActivityRecorder recorder, TimelineWriter timeline) {
        Sender target = new Sender();
        target.setName(PLATFORM);
        target.setUrl("http://127.0.0.1:7827/onebot/send");
        target.setDelay(0);

        NovaSenderService senderService = mock(NovaSenderService.class);
        when(senderService.getSender(PLATFORM)).thenReturn(Optional.of(target));

        @SuppressWarnings("unchecked")
        ObjectProvider<AtAllPermissionResolver> resolvers = mock(ObjectProvider.class);
        List<AtAllPermissionResolver> list = canAtAll == null ? List.of() : List.of(new AtAllPermissionResolver() {
            @Override
            public boolean supports(String platform) {
                return PLATFORM.equals(platform);
            }

            @Override
            public boolean canAtAll(String platform, Long num) {
                return canAtAll;
            }
        });
        when(resolvers.iterator()).thenAnswer(invocation -> list.iterator());

        return new NovaMessageSender(http, senderService, recorder, new PushGate(properties),
                timeline, new org.frostnova.nova.core.service.push.AtAllQuotaService(properties), resolvers,
                new FirstPushTipService(new org.frostnova.nova.core.service.state.NovaStateStore(properties), properties));
    }

    // 推送消息发送时必须从通道记下主播；成功、失败、送达不明都能按主播筛到。
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"success", "failure", "uncertain"})
    void deliveryRecordsCarryTheChannelStreamer(String outcome) {
        HttpUtil http = mock(HttpUtil.class);
        JSONObject response = JSONObject.of("code", outcome.equals("success") ? 0 : -1, "message", "delivery");
        if (outcome.equals("uncertain")) response.put(Sender.LocalDelivery.DELIVERY_UNKNOWN, true);
        when(http.postJson(anyString(), anyMap(), anyMap())).thenReturn(response);
        java.util.List<org.frostnova.nova.core.plugin.data.TimelineEvent> events = new java.util.ArrayList<>();
        var recorder = new PushActivityRecorder(events::add);
        var user = new org.frostnova.nova.core.model.PushUser(); user.setPlatform("bilibili"); user.setUid(71001L); user.setUname("Owner A");
        var channel = new org.frostnova.nova.core.model.PushTarget(); channel.setUser(user);
        Message message = message(); message.setChannel(channel);
        sender(http, new NovaCoreProperties(), null, recorder).sendNow(message);
        assertEquals(1, recorder.getHistory().size());
        assertEquals("bilibili", recorder.getHistory().get(0).streamerPlatform());
        assertEquals(71001L, recorder.getHistory().get(0).streamerUid());
        assertEquals("Owner A", events.get(0).streamer());
        assertEquals("71001", events.get(0).detail().get("streamerUid"));
        assertEquals("bilibili", events.get(0).detail().get("streamerPlatform"));
        sender(http, new NovaCoreProperties(), null, recorder).sendNow(message());
        assertNull(recorder.getHistory().get(0).streamerUid());
        assertNull(events.get(1).streamer());
    }

    /**
     * 进程内直调（任务 7a）
     * <p>
     * 验收标准：<b>测试桩模拟 6 秒以上的慢响应，文字与图片都不能丢。</b>
     * <p>
     * 旧路径是核心把消息 POST 给自己的服务端口，再由自己的控制器转给下游。
     * 那一圈自环有个很难查的后果：服务端口的工作线程有限（默认 8 个），
     * 控制器转发下游时同步阻塞，下游一慢线程就被占满，<b>没有线程去读请求体</b>。
     * 体积小的文字一次写进 socket 缓冲区就完事、照常送达；
     * 而图片是几百 KB 的内联 base64，必须服务端一边读才写得完，于是卡满 60 秒超时被丢弃。
     * 2026-08-10 生产上就是这么丢了一条动态配图。
     */
    @org.junit.jupiter.api.Nested
    @DisplayName("进程内直调")
    class LocalDelivery {
        /** 一张图片消息的量级：几百 KB 的内联 base64 */
        private String imageContent() {
            return "{image_base64=" + "A".repeat(400 * 1024) + "}";
        }

        @Test
        @DisplayName("⚠️ 下游每次慢 6 秒时，文字与图片都必须送达")
        void neitherTextNorImageIsLostWhenDownstreamIsSlow() {
            HttpUtil http = mock(HttpUtil.class);
            AtomicInteger delivered = new AtomicInteger();

            Sender.LocalDelivery slow = (headers, params) -> {
                try {
                    // 验收条件：每次 6 秒以上
                    Thread.sleep(6_100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                delivered.incrementAndGet();
                return new JSONObject().fluentPut("code", 0).fluentPut("id", "m" + delivered.get());
            };

            NovaMessageSender sender = localSender(http, slow);

            Message text = message();
            text.setContent("开播啦");
            assertEquals(0, sender.sendNow(text).getInteger("code"), "文字消息不该丢");

            Message image = message();
            image.setContent(imageContent());
            assertEquals(0, sender.sendNow(image).getInteger("code"), "图片消息同样不该丢——这正是旧路径丢掉的那种");

            assertEquals(2, delivered.get(), "两条都应真正到达下游");
            verify(http, never()).postJson(anyString(), anyMap(), anyMap());
        }

        @Test
        @DisplayName("配了进程内投递就不该再发本机 HTTP —— 没有 socket 就没有读不完请求体的问题")
        void neverTouchesHttpWhenLocalDeliveryPresent() {
            HttpUtil http = mock(HttpUtil.class);
            NovaMessageSender sender = localSender(http,
                    (headers, params) -> new JSONObject().fluentPut("code", 0));

            sender.sendNow(message());

            // 这一条是整个 7a 的结构性保证：请求体不再需要「谁来读」
            verify(http, never()).postJson(anyString(), anyMap(), anyMap());
        }

        @Test
        @DisplayName("没配进程内投递时回落到 HTTP，外部推送平台照旧可用")
        void fallsBackToHttpWhenAbsent() {
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), anyMap(), anyMap()))
                    .thenReturn(new JSONObject().fluentPut("code", 0));

            sender(http).sendNow(message());

            verify(http, times(1)).postJson(anyString(), anyMap(), anyMap());
        }

        @Test
        @DisplayName("进程内投递抛异常时照样重试，语义与走 HTTP 时一致")
        void retriesLikeTheHttpPath() {
            HttpUtil http = mock(HttpUtil.class);
            AtomicInteger attempts = new AtomicInteger();

            NovaMessageSender sender = localSender(http, (headers, params) -> {
                if (attempts.incrementAndGet() < 3) {
                    throw new IllegalStateException("下游暂时不可用");
                }
                return new JSONObject().fluentPut("code", 0);
            });

            assertEquals(0, sender.sendNow(message()).getInteger("code"));
            assertEquals(3, attempts.get(), "重试次数应与 HTTP 路径相同");
        }

        @Test
        @DisplayName("交给下游的参数与走 HTTP 时逐字段相同")
        void passesTheSameParamsAsHttp() {
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), anyMap(), anyMap()))
                    .thenReturn(new JSONObject().fluentPut("code", 0));

            ArgumentCaptor<Map<String, Object>> viaHttp = ArgumentCaptor.forClass(Map.class);
            sender(http).sendNow(message());
            verify(http).postJson(anyString(), anyMap(), viaHttp.capture());

            java.util.concurrent.atomic.AtomicReference<Map<String, Object>> viaLocal =
                    new java.util.concurrent.atomic.AtomicReference<>();
            localSender(mock(HttpUtil.class), (headers, params) -> {
                viaLocal.set(params);
                return new JSONObject().fluentPut("code", 0);
            }).sendNow(message());

            // 两条路必须喂给下游同样的东西，否则「改走直调」就成了偷偷改协议
            assertEquals(viaHttp.getValue().keySet(), viaLocal.get().keySet());
            assertEquals(viaHttp.getValue().get("platform"), viaLocal.get().get("platform"));
            assertEquals(viaHttp.getValue().get("type"), viaLocal.get().get("type"));
            assertEquals(viaHttp.getValue().get("num"), viaLocal.get().get("num"));
            assertEquals(viaHttp.getValue().get("content"), viaLocal.get().get("content"));
            assertTrue(viaLocal.get().containsKey("create_time"), "时间戳不能在这条路上丢掉");
        }
    }

    /**
     * 造一个走进程内直调的发送器
     */
    private NovaMessageSender localSender(HttpUtil http, Sender.LocalDelivery delivery) {
        Sender target = new Sender();
        target.setName(PLATFORM);
        target.setUrl("http://127.0.0.1:7827/onebot/send");
        target.setDelay(0);
        target.setLocalDelivery(delivery);
        return localSender(http, target);
    }

    private NovaMessageSender localSender(HttpUtil http, Sender target) {
        NovaSenderService senderService = mock(NovaSenderService.class);
        when(senderService.getSender(PLATFORM)).thenReturn(Optional.of(target));

        @SuppressWarnings("unchecked")
        ObjectProvider<AtAllPermissionResolver> resolvers = mock(ObjectProvider.class);
        when(resolvers.iterator()).thenAnswer(invocation -> List.<AtAllPermissionResolver>of().iterator());

        NovaCoreProperties properties = new NovaCoreProperties();
        return new NovaMessageSender(http, senderService, new PushActivityRecorder(TimelineWriter.NONE), new PushGate(properties),
                TimelineWriter.NONE, new org.frostnova.nova.core.service.push.AtAllQuotaService(properties), resolvers,
                new FirstPushTipService(new org.frostnova.nova.core.service.state.NovaStateStore(properties)));
    }

    /**
     * 含图消息发送失败时剥掉图片段重发纯文字
     * <p>
     * 要求原文：<b>推送文字的可达性不得依赖图片的可取性，任何模板写法下都必须成立。</b>
     * 实测（2026-08-11，NapCat）一条消息里图片下载失败会让<b>整条发送失败</b>，不是只丢图，
     * 于是封面拉不到的那一次，开播通知<b>整条消失</b>。
     * <p>
     * 触发三条件缺一不可：<b>发送失败 + 含图片段 + 剥掉之后还剩东西</b>。
     * 刻意<b>不</b>判断「失败是不是图片引起的」——解析 NapCat 的错误文案是用错量，
     * 版本一改就静默失效，而失效方向是「再也不降级」。不判断成因是设计的一部分：
     * 非图片故障下纯文字重发同样会失败，所以双发不成立。
     */
    @org.junit.jupiter.api.Nested
    @DisplayName("含图消息失败后的纯文字兜底")
    class ImageFallback {
        /** 一条「文字 + 封面」的开播通知，合并在同一条里（用户自行改模板删掉 {next} 的写法） */
        private Message withImage() {
            return Message.create(PLATFORM, PushTargetType.GROUP, 12345L,
                    "某某 开播啦 {image_url=https://example.com/cover.jpg}").get(0);
        }

        /** 图片下载失败时 NapCat 的响应形态：报错、且 id 为空（2026-08-11 实测两次都是这个形状） */
        private JSONObject imageFailure() {
            return new JSONObject()
                    .fluentPut("code", 2)
                    .fluentPut("message", "下载文件失败: Not Found");
        }

        @Test
        @DisplayName("⚠️ 守卫：含图消息发送失败时，文字必须仍然送达")
        void textSurvivesWhenImageSendFails() {
            HttpUtil http = mock(HttpUtil.class);
            List<String> sent = new java.util.ArrayList<>();

            when(http.postJson(anyString(), any(), any())).thenAnswer(invocation -> {
                Map<String, Object> params = invocation.getArgument(2);
                sent.add(String.valueOf(params.get("content")));
                return imageFailure();
            });

            sender(http).sendNow(withImage());

            assertTrue(sent.stream().anyMatch(c -> !c.contains("{image_url=") && c.contains("开播啦")),
                    "含图消息失败后应当有一次不含图片段的纯文字投递，实际投递内容: " + sent);
        }

        @Test
        @DisplayName("尺子先过阳性对照：'只投递一次' 这个断言必须真的数得出双发")
        void deliveryCounterActuallyCountsTwice() {
            // 下面几个用例都靠「只投递了一次」来证明没有双发。
            // 若那个计数根本数不出第二次，它们会全部假绿——先用一次真的双发证明它数得出来
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), any(), any())).thenReturn(imageFailure());

            NovaMessageSender sender = sender(http);
            sender.sendNow(withImage());

            // 含图 + 失败 + 剥完还剩文字 → 必然是两次投递（原内容一次、纯文字一次）
            verify(http, times(2)).postJson(anyString(), any(), any());
        }

        @Test
        @DisplayName("A 图片失败：应剥掉图片段重发纯文字并送达")
        void stripsImageAndResendsText() {
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), any(), any()))
                    .thenReturn(imageFailure())
                    .thenReturn(new JSONObject().fluentPut("code", 0).fluentPut("id", "m2"));

            sender(http).sendNow(withImage());

            ArgumentCaptor<Map<String, Object>> captor = paramsCaptor();
            verify(http, times(2)).postJson(anyString(), any(), captor.capture());

            String second = String.valueOf(captor.getAllValues().get(1).get("content"));
            assertFalse(second.contains("{image_url="), "重发的那条不该再带图片段");
            assertEquals("某某 开播啦", second, "文字必须原样保留，且首尾空白已修剪");
        }

        @Test
        @DisplayName("B 非图片故障：纯文字重发同样失败，所以不会双发")
        void nonImageFailureDoesNotDoubleDeliver() {
            // 被禁言、机器人被踢、群号错、Token 错、出网故障——剥掉图不改变其中任何一个。
            // 这正是「不必判断失败成因」的依据：双发在这条路径上不成立
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), any(), any()))
                    .thenReturn(new JSONObject().fluentPut("code", 1200).fluentPut("message", "机器人不在该群"));

            sender(http).sendNow(withImage());

            // 两次投递、零次送达：重发也失败，没有任何一条到达
            verify(http, times(2)).postJson(anyString(), any(), any());
        }

        @Test
        @DisplayName("C' 失败但响应带着消息 id：模糊态，不重发")
        void doesNotResendWhenResponseCarriesId() {
            // 接口谎报失败（报错但其实送到了）是唯一可能双发的情形。
            // 收成一个有定义的条件：只在响应没带 id 时才重发。
            // 2026-08-11 实测的两次真失败都是 id 为空且群里一条没出现
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), any(), any())).thenReturn(
                    new JSONObject().fluentPut("code", 2).fluentPut("message", "超时").fluentPut("id", "m9"));

            sender(http).sendNow(withImage());

            verify(http, times(1)).postJson(anyString(), any(), any());
        }

        @Test
        @DisplayName("D 图片独占一条：剥完为空，不重发也不发空消息")
        void doesNotResendWhenNothingLeftAfterStripping() {
            // 开播模板默认就是「文字{next}封面」，第二条只有封面
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), any(), any())).thenReturn(imageFailure());

            Message imageOnly = Message.create(PLATFORM, PushTargetType.GROUP, 12345L,
                    "{image_url=https://example.com/cover.jpg}").get(0);
            sender(http).sendNow(imageOnly);

            verify(http, times(1)).postJson(anyString(), any(), any());
        }

        @Test
        @DisplayName("E 纯文字消息失败：不触发兜底，否则所有失败的重试次数都翻倍")
        void plainTextFailureDoesNotTriggerFallback() {
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), any(), any())).thenReturn(
                    new JSONObject().fluentPut("code", 1200).fluentPut("message", "机器人不在该群"));

            sender(http).sendNow(Message.create(PLATFORM, PushTargetType.GROUP, 12345L, "某某 开播啦").get(0));

            verify(http, times(1)).postJson(anyString(), any(), any());
        }

        @Test
        @DisplayName("降级那行日志必须同时带上原始失败原因与「图片未送达」")
        void degradeLogCarriesRootCauseAndImageLoss() {
            // 降级不能掩盖根因：只说「图没了」而不说为什么，等于把故障藏进一行 WARN 里
            ch.qos.logback.classic.Logger logger =
                    (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(NovaMessageSender.class);
            ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                    new ch.qos.logback.core.read.ListAppender<>();
            appender.start();
            logger.addAppender(appender);

            try {
                HttpUtil http = mock(HttpUtil.class);
                when(http.postJson(anyString(), any(), any()))
                        .thenReturn(imageFailure())
                        .thenReturn(new JSONObject().fluentPut("code", 0).fluentPut("id", "m2"));

                sender(http).sendNow(withImage());

                String degrade = appender.list.stream()
                        .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                        .filter(m -> m.contains("已剥除图片段重发纯文字"))
                        .findFirst()
                        .orElse(null);

                assertNotNull(degrade, "降级成功必须留下一行日志，实际日志: " + appender.list);
                assertTrue(degrade.contains("图片未送达"), "必须显式写明图没送到: " + degrade);
                assertTrue(degrade.contains("下载文件失败: Not Found"), "必须带上原始失败原因: " + degrade);
            } finally {
                logger.detachAppender(appender);
            }
        }

        @Test
        @DisplayName("降级送达时应触发图片降级回调，供直播报告记录")
        void notifiesImageDegradedCallback() {
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), any(), any()))
                    .thenReturn(imageFailure())
                    .thenReturn(new JSONObject().fluentPut("code", 0).fluentPut("id", "m2"));

            AtomicInteger degraded = new AtomicInteger();
            Message message = withImage();
            message.addOnImageDegradedCallback(degraded::incrementAndGet);

            sender(http).sendNow(message);

            assertEquals(1, degraded.get(), "文字到了、图没到，应当记一次降级");
        }

        @Test
        @DisplayName("重发仍然失败时不该记成降级——那一条完全没送达")
        void doesNotNotifyCallbackWhenResendAlsoFails() {
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), any(), any()))
                    .thenReturn(new JSONObject().fluentPut("code", 1200).fluentPut("message", "机器人不在该群"));

            AtomicInteger degraded = new AtomicInteger();
            Message message = withImage();
            message.addOnImageDegradedCallback(degraded::incrementAndGet);

            sender(http).sendNow(message);

            assertEquals(0, degraded.get(), "零送达不是降级");
        }
    }

    /**
     * 抓的故障：带封面的开播通知等回包超时，NapCat 其实已经发进了群，核心却剥掉图片再发一条纯文字，
     * 群里多出一条；带 @全体成员 的那条，补发的纯文字连 @全体成员 一起再发一遍。
     * <p>
     * 适配器在「请求已送出、等回包超时」时在回包里标上 {@code delivery_unknown}。
     * 核心见到它：不剥图重发，不记成送达，也不当没发出去（不退 @全体成员 额度）。
     * 回包带着消息 id 的那一种照旧不重发，见 {@link ImageFallback#doesNotResendWhenResponseCarriesId}。
     */
    @org.junit.jupiter.api.Nested
    @DisplayName("含图推送送达不明")
    class DeliveryUnknown {
        private static final String COVER = " {image_url=https://example.com/cover.jpg}";

        /** 适配器等回包超时时的回包：码与一般异常相同，多一个标记 */
        private JSONObject deliveryUnknown() {
            return new JSONObject()
                    .fluentPut("code", 1)
                    .fluentPut("message", "送达不明: 请求已送出, 等回包超时")
                    .fluentPut("id", null)
                    .fluentPut("delivery_unknown", true);
        }

        /** 适配器一般异常时的回包：没有标记 */
        private JSONObject generalError() {
            return new JSONObject()
                    .fluentPut("code", 1)
                    .fluentPut("message", "OneBot HTTP 发送消息异常, 请检查插件日志错误信息")
                    .fluentPut("id", null);
        }

        private Message atAllWithCover() {
            return Message.create(PLATFORM, PushTargetType.GROUP, 10000003L, "{at=all} 开播啦" + COVER).get(0);
        }

        @Test
        @DisplayName("送达不明：不发纯文字、不重试，带 @全体成员 的也只出去一次")
        void deliveryUnknownDoesNotResendText() {
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), any(), any())).thenReturn(deliveryUnknown());

            sender(http).sendNow(atAllWithCover());

            ArgumentCaptor<Map<String, Object>> captor = paramsCaptor();
            verify(http, times(1)).postJson(anyString(), any(), captor.capture());
            assertTrue(String.valueOf(captor.getValue().get("content")).contains("{image_url="),
                    "唯一那次应是原内容: " + captor.getAllValues());
        }

        @Test
        @DisplayName("送达不明：不记成送达、不跑成功回调，也不计进失败次数，记录写明送达不明")
        void deliveryUnknownIsNeitherDeliveredNorFailed() {
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), any(), any())).thenReturn(deliveryUnknown());
            PushActivityRecorder recorder = new PushActivityRecorder(TimelineWriter.NONE);

            AtomicInteger succeeded = new AtomicInteger();
            Message message = atAllWithCover();
            message.addOnSuccessCallback(succeeded::incrementAndGet);

            sender(http, new NovaCoreProperties(), null, recorder).sendNow(message);

            assertEquals(0, succeeded.get(), "没收到回包，不能当送达");
            assertEquals(0, recorder.getSuccessCount(), "不记成送达");
            assertEquals(0, recorder.getFailureCount(), "也不按没发出去算");
            assertEquals(1, recorder.getHistory().size(), "推送记录里应有这一条: " + recorder.getHistory());
            assertTrue(String.valueOf(recorder.getHistory().get(0).reason()).contains("送达不明"),
                    "记录要写明送达不明: " + recorder.getHistory().get(0));
        }

        @Test
        @DisplayName("送达不明：@全体成员 额度不退——那条可能已经 @ 过了")
        void deliveryUnknownKeepsAtAllQuota() {
            NovaCoreProperties properties = new NovaCoreProperties();
            properties.getPush().setAtAllDailyLimit(1);

            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), any(), any()))
                    .thenReturn(deliveryUnknown())
                    .thenReturn(new JSONObject().fluentPut("code", 0).fluentPut("id", "2"));

            NovaMessageSender sender = sender(http, properties);
            sender.sendNow(atAllWithCover());
            sender.sendNow(inlineAtAll());

            ArgumentCaptor<Map<String, Object>> captor = paramsCaptor();
            verify(http, times(2)).postJson(anyString(), any(), captor.capture());
            assertFalse(String.valueOf(captor.getAllValues().get(1).get("content")).contains("{at=all}"),
                    "第一条可能已经用掉了今天那一次，第二条不该再 @: " + captor.getAllValues());
        }

        @Test
        @DisplayName("一般异常（无标记）：照旧剥图重发纯文字")
        void generalErrorStillFallsBack() {
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), any(), any()))
                    .thenReturn(generalError())
                    .thenReturn(new JSONObject().fluentPut("code", 0).fluentPut("id", "m2"));

            sender(http).sendNow(atAllWithCover());

            ArgumentCaptor<Map<String, Object>> captor = paramsCaptor();
            verify(http, times(2)).postJson(anyString(), any(), captor.capture());
            assertFalse(String.valueOf(captor.getAllValues().get(1).get("content")).contains("{image_url="),
                    "重发那条不该再带图片段");
        }

        /**
         * 抓的故障：含图消息发送失败后剥图重发纯文字，那一条纯文字送达不明（请求已送出、
         * 等回包超时）。它可能已经进群，却被当成没发出去：失败回调让上层再推一次，群里多一条；
         * @全体成员 的当天额度被退回，本地记数可能超过上限。
         * <p>
         * 应与首次投递的送达不明同一处理：额度不退、不记进失败、跑送达不明回调而不是失败回调。
         */
        @org.junit.jupiter.api.Nested
        @DisplayName("剥图重发的纯文字送达不明")
        class FallbackTextUncertain {

            @Test
            @DisplayName("不退额度、不跑失败回调，跑送达不明回调")
            void uncertainFallbackIsNotFailure() {
                HttpUtil http = mock(HttpUtil.class);
                when(http.postJson(anyString(), any(), any()))
                        .thenReturn(generalError())
                        .thenReturn(deliveryUnknown());

                AtomicInteger failed = new AtomicInteger();
                AtomicInteger uncertain = new AtomicInteger();
                Message message = atAllWithCover();
                message.addOnFailureCallback(failed::incrementAndGet);
                message.addOnUncertainCallback(uncertain::incrementAndGet);

                sender(http).sendNow(message);

                ArgumentCaptor<Map<String, Object>> captor = paramsCaptor();
                verify(http, times(2)).postJson(anyString(), any(), captor.capture());
                assertFalse(String.valueOf(captor.getAllValues().get(1).get("content")).contains("{image_url="),
                        "前置: 第二次投递应是剥图后的纯文字；实际: " + captor.getAllValues());
                assertEquals(0, failed.get(),
                        "纯文字可能已经进群，跑了失败回调上层就会再推一次，群里多一条");
                assertEquals(1, uncertain.get(), "该跑送达不明回调，让上层按「说不准」而不是「没发出去」处理");
            }

            @Test
            @DisplayName("@全体成员 额度不退——那条纯文字可能已经带着 @ 进了群")
            void uncertainFallbackKeepsAtAllQuota() {
                NovaCoreProperties properties = new NovaCoreProperties();
                properties.getPush().setAtAllDailyLimit(1);

                HttpUtil http = mock(HttpUtil.class);
                when(http.postJson(anyString(), any(), any()))
                        .thenReturn(generalError())
                        .thenReturn(deliveryUnknown())
                        .thenReturn(new JSONObject().fluentPut("code", 0).fluentPut("id", "3"));

                NovaMessageSender sender = sender(http, properties);
                sender.sendNow(atAllWithCover());
                sender.sendNow(inlineAtAll());

                ArgumentCaptor<Map<String, Object>> captor = paramsCaptor();
                verify(http, times(3)).postJson(anyString(), any(), captor.capture());
                assertFalse(String.valueOf(captor.getAllValues().get(2).get("content")).contains("{at=all}"),
                        "额度退了的话本地记数会超过上限；第二条不该再 @: " + captor.getAllValues());
            }

            @Test
            @DisplayName("日志说清是剥图重发的纯文字送达不明、图片未送达，并带上原始失败原因")
            void uncertainFallbackLogCarriesImageLossAndRootCause() {
                // 降级不能掩盖根因，送达不明也不能：只说「没等到回包」而不说图没送到、
                // 为什么剥的图，看日志的人拼不出刚才群里可能发生了什么
                ch.qos.logback.classic.Logger logger =
                        (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(NovaMessageSender.class);
                ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                        new ch.qos.logback.core.read.ListAppender<>();
                appender.start();
                logger.addAppender(appender);

                try {
                    HttpUtil http = mock(HttpUtil.class);
                    when(http.postJson(anyString(), any(), any()))
                            .thenReturn(generalError())
                            .thenReturn(deliveryUnknown());

                    sender(http).sendNow(atAllWithCover());

                    String line = appender.list.stream()
                            .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                            .filter(m -> m.contains("剥除图片段后重发"))
                            .findFirst()
                            .orElse(null);

                    assertNotNull(line, "剥图重发必须留下一行日志，实际日志: " + appender.list);
                    assertTrue(line.contains("送达不明"), "要说清是纯文字送达不明: " + line);
                    assertTrue(line.contains("图片未送达"), "必须显式写明图没送到: " + line);
                    assertTrue(line.contains("OneBot HTTP 发送消息异常"), "必须带上原始失败原因: " + line);
                } finally {
                    logger.detachAppender(appender);
                }
            }
        }
    }

    /**
     * 替外部调用方当场发一条（{@link NovaMessageSender#deliverForCaller}）
     */
    @org.junit.jupiter.api.Nested
    @DisplayName("替调用方当场发一条")
    class DeliverForCaller {
        // 抓的故障：外部程序发了一条，对方回得慢，核心按平常的重试又交了两次，群里收到三条一样的。
        @Test
        @DisplayName("走 HTTP 的去向等回包超时时只交一次、回送达不明；连接被拒才重试")
        void anHttpDestinationThatNeverAnswersIsUnknown() {
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), anyMap(), anyMap())).thenThrow(new org.springframework.web.client.ResourceAccessException(
                    "I/O error on POST request", new java.net.SocketTimeoutException("Read timed out")));

            DeliveryReceipt receipt = sender(http).deliverForCaller(message());

            assertEquals(DeliveryReceipt.Outcome.UNKNOWN, receipt.outcome());
            assertNull(receipt.id());
            verify(http, times(1)).postJson(anyString(), anyMap(), anyMap());

            HttpUtil refused = mock(HttpUtil.class);
            when(refused.postJson(anyString(), anyMap(), anyMap())).thenThrow(new org.springframework.web.client.ResourceAccessException(
                    "I/O error on POST request", new java.net.ConnectException("Connection refused")));

            assertEquals(DeliveryReceipt.Outcome.UNREACHABLE, sender(refused).deliverForCaller(message()).outcome());
            verify(refused, times(3)).postJson(anyString(), anyMap(), anyMap());
        }

        // 抓的故障：进程内的去向没连上（请求没离开本机），却回了「不明」，调用方不敢重发，这条就丢了。
        @Test
        @DisplayName("进程内的去向每一次都没接住时回连不上")
        void anInProcessDestinationThatNeverTakesItIsUnreachable() {
            AtomicInteger attempts = new AtomicInteger();
            NovaMessageSender sender = localSender(mock(HttpUtil.class), (headers, params) -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("Connection refused");
            });

            DeliveryReceipt receipt = sender.deliverForCaller(message());

            assertEquals(DeliveryReceipt.Outcome.UNREACHABLE, receipt.outcome());
            assertEquals(3, attempts.get(), "与平常一样只对没交出去的请求重试");
        }

        // 抓的故障：外部程序发的每一条都进了推送记录（完整号码与正文），或失败时把推送健康拖成「推送坏了」。
        @Test
        @DisplayName("结果交回调用方，不进推送记录")
        void theResultGoesBackWithoutAPushRecord() {
            HttpUtil http = mock(HttpUtil.class);
            when(http.postJson(anyString(), anyMap(), anyMap()))
                    .thenReturn(JSONObject.of("code", 0, "id", "m-9"))
                    .thenReturn(JSONObject.of("code", -1, "message", "群不存在"));
            java.util.List<TimelineEvent> events = new java.util.ArrayList<>();
            PushActivityRecorder recorder = new PushActivityRecorder(events::add);
            NovaMessageSender sender = sender(http, new NovaCoreProperties(), null, recorder);

            DeliveryReceipt sent = sender.deliverForCaller(message());
            DeliveryReceipt refused = sender.deliverForCaller(message());

            assertEquals(new DeliveryReceipt(DeliveryReceipt.Outcome.SENT, "m-9", null), sent);
            assertEquals(DeliveryReceipt.Outcome.FAILED, refused.outcome());
            assertEquals("群不存在", refused.reason());
            assertTrue(recorder.getHistory().isEmpty());
            assertEquals(0, recorder.getFailureCount());
            assertTrue(events.isEmpty());
            verify(http, times(2)).postJson(anyString(), anyMap(), anyMap());
        }

        // 抓的故障：没有这个去向时抛异常，接口回了 500。
        @Test
        @DisplayName("没有这个去向时如实交回")
        void aMissingDestinationIsReported() {
            NovaSenderService senderService = mock(NovaSenderService.class);
            when(senderService.getSender(anyString())).thenReturn(Optional.empty());
            @SuppressWarnings("unchecked")
            ObjectProvider<AtAllPermissionResolver> resolvers = mock(ObjectProvider.class);
            NovaCoreProperties properties = new NovaCoreProperties();
            NovaMessageSender sender = new NovaMessageSender(mock(HttpUtil.class), senderService,
                    new PushActivityRecorder(TimelineWriter.NONE), new PushGate(properties), TimelineWriter.NONE,
                    new org.frostnova.nova.core.service.push.AtAllQuotaService(properties), resolvers,
                    new FirstPushTipService(new org.frostnova.nova.core.service.state.NovaStateStore(properties)));

            assertEquals(DeliveryReceipt.Outcome.MISSING, sender.deliverForCaller(message()).outcome());
        }
    }
}
