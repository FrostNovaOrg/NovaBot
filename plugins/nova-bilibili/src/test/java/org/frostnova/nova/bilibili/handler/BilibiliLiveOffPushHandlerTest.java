package org.frostnova.nova.bilibili.handler;

import org.frostnova.nova.bilibili.event.live.BilibiliLiveOffEvent;
import org.frostnova.nova.bilibili.util.BilibiliApiUtil;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.model.LiveStreamerInfo;
import org.frostnova.nova.core.model.Message;
import org.frostnova.nova.core.model.PushMessage;
import org.frostnova.nova.core.model.PushTarget;
import org.frostnova.nova.core.sender.NovaMessageSender;
import org.frostnova.nova.core.plugin.data.LiveDataService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

/**
 * 下播推送处理器测试
 * <p>
 * 默认模板内置直播时长后，重点覆盖时长可得与不可得两种情形下的渲染结果。
 */
@DisplayName("下播推送处理器")
class BilibiliLiveOffPushHandlerTest {
    private BilibiliApiUtil api;

    private NovaMessageSender sender;

    private LiveDataService liveDataService;

    private BilibiliLiveOffPushHandler handler;

    @BeforeEach
    void setUp() {
        api = mock(BilibiliApiUtil.class);
        sender = mock(NovaMessageSender.class);
        liveDataService = mock(LiveDataService.class);
        handler = new BilibiliLiveOffPushHandler(api, sender, liveDataService);

        // 昵称接口不可用时回退到事件携带的昵称，测试不关心接口路径
        when(api.getUpInfoByUid(anyLong())).thenThrow(new RuntimeException("接口不可用"));
    }

    @Test
    @DisplayName("下播通知中的主播昵称只显示文字，不提醒、发图或拆条")
    void sourcePlaceholdersStayText() {
        PushMessage message = pushMessage();
        message.getParamsJsonObject().put("message", "{uname}|{url}");
        handler.handle(new BilibiliLiveOffEvent(new LiveStreamerInfo(10001L,
                "{at=all}{at=123}{image_path=/opt/a.png}{next}{url}", 20002L)), message);
        String content = sentContent();
        var segments = new org.frostnova.nova.adapter.onebot.converter.OneBotMessageConverter().convert(content);
        assertFalse(segments.isEmpty());
        for (int i = 0; i < segments.size(); i++) {
            assertEquals("text", segments.getJSONObject(i).getString("type"), "外来文字只能显示为文字: " + content);
        }
        assertEquals("｛at=all｝｛at=123｝｛image_path=/opt/a.png｝｛next｝｛url｝|https://live.bilibili.com/20002", content);
    }

    @Test
    @DisplayName("时长可得时默认模板应渲染出直播时长")
    void rendersDurationWhenAvailable() {
        when(liveDataService.getLiveStartTime(anyString(), anyLong())).thenReturn(Optional.of(1_000_000L));
        when(liveDataService.getLiveEndTime(anyString(), anyLong())).thenReturn(Optional.of(1_000_000L + 128_000L));

        handler.handle(event(), pushMessage());

        assertEquals("主播甲 直播结束了，本场直播时长 2 分 8 秒", sentContent());
    }

    @Test
    @DisplayName("时长不可得时默认模板应退化为不含时长的版本")
    void degradesGracefullyWhenDurationMissing() {
        when(liveDataService.getLiveStartTime(anyString(), anyLong())).thenReturn(Optional.empty());
        when(liveDataService.getLiveEndTime(anyString(), anyLong())).thenReturn(Optional.of(2_000_000L));

        handler.handle(event(), pushMessage());

        assertEquals("主播甲 直播结束了", sentContent());
    }

    @Test
    @DisplayName("起止时间倒挂时应视同时长不可得")
    void treatsNonPositiveDurationAsMissing() {
        when(liveDataService.getLiveStartTime(anyString(), anyLong())).thenReturn(Optional.of(2_000_000L));
        when(liveDataService.getLiveEndTime(anyString(), anyLong())).thenReturn(Optional.of(1_000_000L));

        handler.handle(event(), pushMessage());

        assertEquals("主播甲 直播结束了", sentContent());
    }

    /**
     * 构造下播事件
     */
    // 故障：下播仍提醒全体，或去掉旧提醒后多发一条空消息。
    @ParameterizedTest
    @CsvSource({
            "all,{at=123 }{next}正文", "all_or_subscribers,前{at=abc}正文后",
            "all,{at=123}{next}正文{at=456}", "all_or_subscribers,前{at=123}正文{at=456}后",
            "all,正文", "all_or_subscribers,正文",
            "all,{at=all}{next}正文", "all_or_subscribers,{at=all}{next}正文",
            "all,前{at}正文{at=all}后", "all_or_subscribers,前{at}正文{at=all}后",
            "all,{at}{next} {at=all} {next}正文{next}{at}",
            "all_or_subscribers,{at}{next} {at=all} {next}正文{next}{at}"
    })
    @DisplayName("下播旧提醒与空段不发送")
    void ignoresLegacyMentions(String mode, String template) {
        when(liveDataService.getLiveStartTime(anyString(), anyLong())).thenReturn(Optional.empty());
        when(liveDataService.getLiveEndTime(anyString(), anyLong())).thenReturn(Optional.empty());
        PushMessage message = pushMessage();
        message.getParamsJsonObject().put("at_mode", mode);
        message.getParamsJsonObject().put("message", template);
        handler.handle(event(), message);
        ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);
        verify(sender).send(captor.capture());
        assertEquals(Message.PushKind.LIVE_OFF, captor.getValue().deliveryOrigin().kind());
        assertEquals(template.contains("前") ? "前正文后" : "正文", captor.getValue().getContent(), "下播不提醒且不发空段");
        assertFalse(handler.placeholders().contains("{at=all}"));
        assertFalse(handler.placeholderLabels().containsKey("{at=all}"));
        assertEquals(mode, message.getParamsJsonObject().getString("at_mode"), "存值不变");
    }

    private BilibiliLiveOffEvent event() {
        return new BilibiliLiveOffEvent(new LiveStreamerInfo(10001L, "主播甲", 20002L));
    }

    /**
     * 以处理器的默认参数构造推送消息
     */
    private PushMessage pushMessage() {
        PushTarget target = new PushTarget();
        target.setPlatform("qq-onebot");
        target.setType(PushTargetType.GROUP);
        target.setNum(30003L);

        PushMessage message = new PushMessage();
        message.setTarget(target);
        message.setParamsJsonObject(handler.getDefaultParams());
        return message;
    }

    /**
     * 取出实际发送的消息内容
     */
    private String sentContent() {
        ArgumentCaptor<Message> captor = ArgumentCaptor.forClass(Message.class);
        verify(sender).send(captor.capture());
        return captor.getValue().getContent();
    }
}
