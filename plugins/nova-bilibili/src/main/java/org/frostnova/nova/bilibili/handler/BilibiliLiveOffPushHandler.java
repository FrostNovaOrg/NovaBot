package org.frostnova.nova.bilibili.handler;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.bilibili.BilibiliPlatform;
import org.frostnova.nova.bilibili.event.live.BilibiliLiveOffEvent;
import org.frostnova.nova.bilibili.util.BilibiliApiUtil;
import org.frostnova.nova.bilibili.util.DurationFormatUtil;
import org.frostnova.nova.core.event.NovaExternalBaseEvent;
import org.frostnova.nova.core.plugin.push.NovaEventHandler;
import org.frostnova.nova.core.model.Message;
import org.frostnova.nova.core.model.PushMessage;
import org.frostnova.nova.core.model.PushTarget;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.sender.NovaMessageSender;
import org.frostnova.nova.core.plugin.data.LiveDataService;
import org.frostnova.nova.core.service.streamer.StreamerNames;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;

import java.util.Optional;

/**
 * 下播推送处理器
 */
@Slf4j
@NovaComponent
public class BilibiliLiveOffPushHandler implements NovaEventHandler {
    private final BilibiliApiUtil api;

    private final NovaMessageSender sender;

    private final LiveDataService liveDataService;

    private final StreamerNames names;

    public BilibiliLiveOffPushHandler(BilibiliApiUtil api, NovaMessageSender sender, LiveDataService liveDataService) {
        this(api, sender, liveDataService, StreamerNames.none());
    }

    /**
     * @param names 起动时没查到昵称时，从最近一场归档里取主播名
     */
    @Autowired
    public BilibiliLiveOffPushHandler(BilibiliApiUtil api, NovaMessageSender sender, LiveDataService liveDataService,
                                      StreamerNames names) {
        this.api = api;
        this.sender = sender;
        this.liveDataService = liveDataService;
        this.names = names;
    }

    @Override
    public void handle(NovaExternalBaseEvent baseEvent, PushMessage pushMessage) {
        BilibiliLiveOffEvent event = (BilibiliLiveOffEvent) baseEvent;
        JSONObject params = pushMessage.getParamsJsonObject();
        PushTarget target = pushMessage.getTarget();

        // 时长取不到时（如程序在开播后才启动，未记录到开播时间）移除 {time} 所在分句，
        // 避免渲染出「……，本场直播时长 」这样的悬空半句
        String template = params.getString("message");
        var uname = PushHandlerSupport.lookupUname(api, names, event.getPlatform(), event.getSource());
        String content = PushHandlerSupport.replaceOrDropClause(template, "{time}", formatDuration(event))
                .replace("{uname}", uname.forContent())
                .replace("{url}", "https://live.bilibili.com/" + event.getSource().getRoomId());

        PushHandlerSupport.sendWithOrigin(sender, target, uname.origin(Message.PushKind.LIVE_OFF, event.getPlatform()),
                PushHandlerSupport.withoutAtBlocks(content));
    }

    /**
     * 计算本场直播时长
     * @param event 下播事件
     * @return 时长描述，无法计算时返回空字符串
     */
    private String formatDuration(BilibiliLiveOffEvent event) {
        Optional<Long> start = liveDataService.getLiveStartTime(event.getPlatform(), event.getSource().getUid());
        Optional<Long> end = liveDataService.getLiveEndTime(event.getPlatform(), event.getSource().getUid());

        if (start.isEmpty() || end.isEmpty()) {
            return "";
        }

        return DurationFormatUtil.format((end.get() - start.get()) / 1000);
    }

    @Override
    public Class<? extends NovaExternalBaseEvent> getEventType() {
        return BilibiliLiveOffEvent.class;
    }

    @Override
    public JSONObject getDefaultParams() {
        JSONObject params = new JSONObject();
        params.put("at_all", false);
        params.put("message", "{uname} 直播结束了，本场直播时长 {time}");
        return params;
    }

    @Override
    public String displayName() {
        return "下播通知";
    }

    @Override
    public int displayOrder() {
        return 20;
    }

    @Override
    public String description() {
        return "主播结束直播时推送";
    }

    @Override
    public String platform() {
        return BilibiliPlatform.BILIBILI.id();
    }

    @Override
    public Map<String, String> placeholderLabels() {
        return Map.of(
                "{uname}", "主播昵称",
                "{time}", "本场直播时长",
                "{url}", "直播间链接",
                "{next}", "另起一条消息");
    }

    @Override
    public List<String> placeholders() {
        return List.of("{uname}", "{time}", "{url}", "{next}");
    }
}
