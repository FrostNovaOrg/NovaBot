package org.frostnova.nova.report.handler;

import org.frostnova.nova.core.model.MessagePlaceholders;
import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.bilibili.BilibiliPlatform;
import org.frostnova.nova.bilibili.handler.PushHandlerSupport;
import org.frostnova.nova.bilibili.event.live.BilibiliLiveOffEvent;
import org.frostnova.nova.bilibili.model.BilibiliLiveReportOptions;
import org.frostnova.nova.report.painter.BilibiliLiveReportPainter;
import org.frostnova.nova.report.painter.LiveReportRenderCache;
import org.frostnova.nova.core.plugin.data.LiveDataService;
import org.frostnova.nova.report.painter.ReportPalette;
import org.frostnova.nova.report.painter.ReportPalettes;
import org.frostnova.nova.bilibili.util.BilibiliApiUtil;
import org.frostnova.nova.core.event.NovaExternalBaseEvent;
import org.frostnova.nova.core.plugin.push.NovaEventHandler;
import org.frostnova.nova.core.model.HandlerOption;
import org.frostnova.nova.core.model.LiveStreamerInfo;
import org.frostnova.nova.core.model.Message;
import org.frostnova.nova.core.model.PushMessage;
import org.frostnova.nova.core.model.PushTarget;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.sender.NovaMessageSender;
import org.frostnova.nova.core.service.push.HandlerPackageNames;
import org.frostnova.nova.core.plugin.push.ReportDeliveryListener;
import org.frostnova.nova.core.service.state.RevenueVisibilityService;
import org.frostnova.nova.core.service.streamer.StreamerNames;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * 下播报告推送处理器
 * <p>
 * 主播结束直播时，把本场直播累计的统计数据绘制为报告图片并推送。
 * 与「下播通知」相互独立，可单独启用或同时启用。
 */
@Slf4j
@NovaComponent
public class BilibiliLiveReportPushHandler implements NovaEventHandler {
    private final BilibiliApiUtil api;

    private final NovaMessageSender sender;

    private final BilibiliLiveReportPainter painter;

    private final RevenueVisibilityService revenueVisibility;

    private final StreamerNames names;

    private final ReportPalettes palettes;

    @Autowired(required = false)
    private LiveDataService liveData;

    @Autowired(required = false)
    private LiveReportRenderCache rendered = new LiveReportRenderCache();

    @Autowired(required = false)
    private ReportDeliveryListener reportDeliveryListener;

    private final PaintOnce drawn = new PaintOnce();

    public BilibiliLiveReportPushHandler(BilibiliApiUtil api, NovaMessageSender sender,
                                         BilibiliLiveReportPainter painter, RevenueVisibilityService revenueVisibility) {
        this(api, sender, painter, revenueVisibility, StreamerNames.none());
    }

    public BilibiliLiveReportPushHandler(BilibiliApiUtil api, NovaMessageSender sender,
                                         BilibiliLiveReportPainter painter, RevenueVisibilityService revenueVisibility,
                                         StreamerNames names) {
        this(api, sender, painter, revenueVisibility, names, ReportPalettes.factory());
    }

    /**
     * @param names 起动时没查到昵称时，从最近一场归档里取主播名
     * @param palettes 各通道的报告图配色
     */
    @Autowired
    public BilibiliLiveReportPushHandler(BilibiliApiUtil api, NovaMessageSender sender,
                                         BilibiliLiveReportPainter painter, RevenueVisibilityService revenueVisibility,
                                         StreamerNames names, ReportPalettes palettes) {
        this.api = api;
        this.sender = sender;
        this.painter = painter;
        this.revenueVisibility = revenueVisibility;
        this.names = names;
        this.palettes = palettes;
    }

    @Override
    public void handle(NovaExternalBaseEvent baseEvent, PushMessage pushMessage) {
        BilibiliLiveOffEvent event = (BilibiliLiveOffEvent) baseEvent;
        JSONObject params = pushMessage.getParamsJsonObject();
        PushTarget target = pushMessage.getTarget();

        // 版式来自推送配置，金额可见性来自会话：前者是「长什么样」，后者是「给谁看」。
        // 同一套版式推给主播私聊和推给大群，该显示的区块相同，该不该带金额则相反
        boolean showRevenue = revenueVisibility.isVisible(target);

        // 画图失败时改发文字版，而不是什么都不发。默认模板只含 {report}，
        // 此前占位符被替换成空串会让整条消息成为空白、发送环节直接跳过——
        // 主播看到的是「这场没有报告」，而真相是「报告画不出来」
        BilibiliLiveReportOptions options = BilibiliLiveReportOptions.of(params, showRevenue);
        // 画法按解析后的版式认：模板文字不同而版式相同的两个通道，画出来是同一张
        ReportPalette.Preset palette = palettes.forChannel(target);
        var original = event.getSource();
        String uname = names.uname(event.getPlatform(), original.getUid(), original.getUname());
        var source = new LiveStreamerInfo(original.getUid(), uname, original.getRoomId(), original.getFace());
        Optional<String> image = drawn.get(event, JSON.toJSONString(options) + "|" + palette.id(),
                () -> painter.paint(event.getPlatform(), source, options, palette.palette()));

        if (liveData != null) liveData.getLiveStartTime(event.getPlatform(), event.getSource().getUid())
                .ifPresent(start -> image.ifPresent(base64 -> rendered.putOriginal(event.getPlatform(), event.getSource().getUid(),
                        start, event.getTimestamp(), options, palette.palette(), base64)));

        String report = image
                .map(base64 -> "{image_base64=" + base64 + "}")
                .orElseGet(() -> {
                    log.warn("{} 的下播报告图片绘制失败, 改发文字版", event.getSource().getUname());
                    return MessagePlaceholders.escapeExternalText(painter.textReport(event.getPlatform(), source, options));
                });

        Consumer<Message> onSuccess = null;
        var listener = reportDeliveryListener;
        if (listener != null) {
            try {
                // 发送可能排队，趁本场统计仍在时取下摘要。
                var platform = event.getPlatform();
                var uid = source.getUid();
                var summary = painter.historySummary(platform, source, options);
                var summaryWithoutAmounts = showRevenue
                        ? painter.historySummary(platform, source, BilibiliLiveReportOptions.of(params, false)) : summary;
                onSuccess = sent -> listener.reportDelivered(new ReportDeliveryListener.Report(
                        sent.getPlatform(), sent.getType(), sent.getNum(), platform, uid,
                        ReportDeliveryListener.Kind.LIVE, Instant.now(), showRevenue, summary, summaryWithoutAmounts));
            } catch (RuntimeException error) {
                log.warn("无法生成下播报告的问答摘要", error);
            }
        }
        var origin = new Message.PushOrigin(Message.PushKind.LIVE_REPORT, event.getPlatform(), source.getUid(), uname);
        PushHandlerSupport.sendWithOrigin(sender, target, origin,
                report, null, null, onSuccess);
    }

    @Override
    public Class<? extends NovaExternalBaseEvent> getEventType() {
        return BilibiliLiveOffEvent.class;
    }

    /**
     * 报告版式选项
     * <p>
     * <b>取自 {@link BilibiliLiveReportOptions#layoutOptions()}，这里不另存一份。</b>
     * 版式项的名字、默认值与取值范围原本在这里抄了一遍，而真正生效的是那个类的字段初值——
     * 两处各写一份，改了一处忘了另一处，界面上勾的与实际生效的就会对不上，
     * 而这种不一致不会有任何报错，只会让人以为「配了没用」。
     * <p>
     * {@link #getDefaultParams()}、配置界面与版式枚举接口自此读的是同一张表。
     */
    private static final List<HandlerOption> OPTIONS = BilibiliLiveReportOptions.layoutOptions();

    @Override
    public JSONObject getDefaultParams() {
        JSONObject params = new JSONObject();
        params.put("at_all", false);
        params.put("message", "{report}");
        OPTIONS.forEach(option -> params.put(option.key(), option.defaultValue()));
        return params;
    }

    @Override
    public boolean reportLayout() {
        return true;
    }

    @Override
    public List<HandlerOption> options() {
        return OPTIONS;
    }

    /**
     * 本类原在哔哩哔哩插件的 handler 包下，随报告插件拆出时搬到了本模块。
     * 使用者的 {@code datasource.json} 与 {@code template-defaults.json} 里存的仍是那一串。
     *
     * @see NovaEventHandler#legacyClassNames() 为什么搬包必须连这张表一起改
     */
    @Override
    public List<String> legacyClassNames() {
        return List.of(HandlerPackageNames.oldBot("bilibili.handler.BilibiliLiveReportPushHandler"));
    }

    @Override
    public String displayName() {
        return "直播报告";
    }

    @Override
    public int displayOrder() {
        return 30;
    }

    @Override
    public String description() {
        return "下播后自动推送本场直播报告";
    }

    @Override
    public String platform() {
        return BilibiliPlatform.BILIBILI.id();
    }

    @Override
    public Map<String, String> placeholderLabels() {
        return Map.of();
    }

    @Override
    public List<String> placeholders() {
        return List.of();
    }
}
