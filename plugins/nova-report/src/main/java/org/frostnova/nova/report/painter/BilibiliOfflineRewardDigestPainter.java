package org.frostnova.nova.report.painter;

import org.frostnova.nova.core.model.MessagePlaceholders;
import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.bilibili.enums.GuardOperateType;
import org.frostnova.nova.bilibili.event.live.BilibiliOfflineRewardDigestEvent;
import org.frostnova.nova.bilibili.handler.PushHandlerSupport;
import org.frostnova.nova.bilibili.util.BilibiliApiUtil;
import org.frostnova.nova.core.lang.StringUtil;
import org.frostnova.nova.core.model.TextWithStyle;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.service.streamer.StreamerNames;
import org.frostnova.nova.report.factory.NovaCommonPainterFactory;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;

import java.awt.Font;
import java.awt.image.BufferedImage;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 下播打赏播报绘制器
 * <p>
 * 主播不在播时攒下的那一阵上舰与礼物，画成与下播报告同一套模板的一张图：
 * 同宽、同页头（头像、名字、副标题写这一阵发出的时刻）、同标识图与底部版权。
 * 正文逐人一段：名字一行，上舰与每种礼物各占一行，行首写东八区的送出分钟或起止分钟。
 * <p>
 * 金额可见性是画图入参而不是图里自行判断的：同一阵推给主播私聊与推给大群
 * 是两次画图，该不该带金额相反，该说的事相同。不可见时一个金额都不画。
 */
@Slf4j
@NovaComponent
public class BilibiliOfflineRewardDigestPainter {
    /**
     * 初始画布高度，绘制过程中按需自动扩展
     */
    private static final int INITIAL_HEIGHT = 900;

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final DateTimeFormatter MINUTE_FORMATTER = DateTimeFormatter.ofPattern("HH:mm").withZone(ZONE);

    private static final DateTimeFormatter TIME_FORMATTER =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZONE);

    /**
     * 每人一段的段间距
     */
    private static final int PERSON_GAP = 18;

    private final NovaCommonPainterFactory factory;

    private final BilibiliApiUtil api;

    private final NovaBilibiliProperties properties;

    /**
     * 底部标识图片只读一次盘，读过的结论这一阵与下一阵共用
     */
    private final ReportSharedStyle.Logo logoDrawer = new ReportSharedStyle.Logo();

    private final StreamerNames names;

    public BilibiliOfflineRewardDigestPainter(NovaCommonPainterFactory factory, BilibiliApiUtil api,
                                              NovaBilibiliProperties properties) {
        this(factory, api, properties, StreamerNames.none());
    }

    /**
     * @param names 起动时没查到昵称时，从最近一场归档里取主播名
     */
    @Autowired
    public BilibiliOfflineRewardDigestPainter(NovaCommonPainterFactory factory, BilibiliApiUtil api,
                                              NovaBilibiliProperties properties, StreamerNames names) {
        this.factory = factory;
        this.api = api;
        this.properties = properties;
        this.names = names;
    }

    /**
     * 画这一阵的播报图
     *
     * @param event 攒好的一阵
     * @param showRevenue 这个会话金额可不可见
     * @return 图片的 Base64 编码，绘制失败时为空
     */
    public Optional<String> paint(BilibiliOfflineRewardDigestEvent event, boolean showRevenue) {
        return paint(event, showRevenue, ReportPalette.DEFAULT);
    }

    public Optional<String> paint(BilibiliOfflineRewardDigestEvent event, boolean showRevenue, ReportPalette palette) {
        try {
            CommonPainter painter = factory.create(ReportSharedStyle.WIDTH, INITIAL_HEIGHT, true, palette);
            painter.setPos(ReportSharedStyle.MARGIN, ReportSharedStyle.MARGIN);

            BufferedImage face = ReportSharedStyle.faceImage(api, event.getSource());
            ReportSharedStyle.drawSimpleHeader(painter,
                    names.uname(event.getPlatform(), event.getSource().getUid(), event.getSource().getUname()), face,
                    title(event));

            for (BilibiliOfflineRewardDigestEvent.Contribution person : event.getContributions()) {
                drawPerson(painter, person, showRevenue, Instant.ofEpochMilli(event.getTimestamp()));
            }

            if (event.getOmittedCount() > 0) {
                painter.drawTextMultiLine(summary(event, showRevenue), painter.palette().text(), ReportSharedStyle.MARGIN);
            }
            painter.movePos(0, 20);
            logoDrawer.draw(painter, properties);
            painter.drawCopyright(ReportSharedStyle.MARGIN);
            painter.movePos(0, 10);

            // 该调用同时把画布裁剪至实际内容高度并铺上背景，必须在全部内容绘制完毕后执行
            painter.createSolidRoundedRectangleBackground(painter.palette().background(), ReportSharedStyle.CANVAS_RADIUS);

            return painter.base64();
        } catch (Exception e) {
            log.error("绘制 {} 的打赏播报图失败", event.getSource().getUname(), e);
            return Optional.empty();
        }
    }

    /**
     * 这一阵播报的<b>文字版</b>，画图失败时顶上
     * <p>
     * 与下播报告同一条退路：图画不出来时这一阵的感谢不能跟着消失。
     * 文字与图共用送出时间和明细，最后十秒的提醒另带标题。
     * 金额可见性照画图那一路走：降级不是放宽口径的理由。
     *
     * @param event 攒好的一阵
     * @param showRevenue 这个会话金额可不可见
     * @return 文字版播报
     */
    public String textDigest(BilibiliOfflineRewardDigestEvent event, boolean showRevenue) {
        return textDigest(event, showRevenue, PushHandlerSupport.resolveUname(api, names, event.getPlatform(), event.getSource()));
    }

    public String textDigest(BilibiliOfflineRewardDigestEvent event, boolean showRevenue, String uname) {
        return (event.isClosingReminder() ? title(event) + "\n" : "") + "感谢 " + renderList(event, showRevenue) + "，"
                + uname + " 都收到啦"
                + "\n\n（播报图片绘制失败，本条为文字版）";
    }

    /**
     * 把够格的人拼成一句感谢，供 {@code {list}} 占位符与文字退路共用
     * <p>
     * 一人一段，段内先写上舰、再写礼物；段与段之间用顿号。
     * 金额可见性只影响括号里的数字，谁做了什么两边都写。
     */
    public String renderList(BilibiliOfflineRewardDigestEvent event, boolean showRevenue) {
        String people = event.getContributions().stream()
                .map(person -> renderPerson(person, showRevenue, Instant.ofEpochMilli(event.getTimestamp())))
                .collect(Collectors.joining("、"));
        return people + (event.getOmittedCount() > 0 ? "\n" + summary(event, showRevenue) : "");
    }

    /**
     * 一个人拼成文字版的一段：名字打头，其后的事用逗号连起来。
     * 行内容与画图那一路同出 {@link #bodyLines}——同一阵的图与文字说的是同一句话
     */
    private String renderPerson(BilibiliOfflineRewardDigestEvent.Contribution person, boolean showRevenue, Instant headerAt) {
        List<String> lines = bodyLines(person, showRevenue, headerAt);
        return MessagePlaceholders.escapeExternalText(lines.get(0) + " " + String.join("，", lines.subList(1, lines.size())));
    }

    /**
     * 画一个人的一段：名字一行，上舰与礼物各一行
     * <p>
     * 画进图里的每一行都出自 {@link #bodyLines}——金额可不可见这一问在那一处就有答案，
     * 不必等图画出来再从像素里找。
     */
    private void drawPerson(CommonPainter painter, BilibiliOfflineRewardDigestEvent.Contribution person,
                            boolean showRevenue, Instant headerAt) {
        List<String> lines = bodyLines(person, showRevenue, headerAt);

        painter.drawTextWithStyle(List.of(new TextWithStyle(lines.get(0),
                CommonPainter.TEXT_FONT_SIZE, painter.palette().streamerName(), Font.BOLD)));
        for (int i = 1; i < lines.size(); i++) {
            // 礼物多的观众一行画不下，按版心宽度折行
            painter.drawTextMultiLine(lines.get(i), painter.palette().text(), ReportSharedStyle.MARGIN);
        }
        painter.movePos(0, PERSON_GAP);
    }

    /**
     * 一个人画进图里的几行字：首行名字，其后上舰与每种礼物各一行
     * <p>
     * 金额可见时上舰行带「（¥x）」、礼物行带「（合计 ¥x）」；不可见时一个金额都没有。
     *
     * @param person 这一位
     * @param showRevenue 这个会话金额可不可见
     * @return 行的列表，至少一行
     */
    static List<String> bodyLines(BilibiliOfflineRewardDigestEvent.Contribution person, boolean showRevenue) {
        return bodyLines(person, showRevenue, Instant.now());
    }

    private static List<String> bodyLines(BilibiliOfflineRewardDigestEvent.Contribution person,
                                          boolean showRevenue, Instant headerAt) {
        List<String> lines = new ArrayList<>();
        lines.add(StringUtil.isBlank(UserText.singleLine(person.getUname()))
                ? String.valueOf(person.getUid()) : UserText.singleLine(person.getUname()));

        if (person.getGuardLevel() != null) {
            String text = timePrefix(person.getGuardSentAt(), person.getGuardSentAt(), headerAt)
                    + guardVerb(person.getOperateType()) + guardLevelName(person.getGuardLevel());
            if (showRevenue && person.getGuardAmountFen() != null) {
                text += "（¥" + ReportSharedStyle.yuanFromFen(person.getGuardAmountFen()) + "）";
            }
            lines.add(text);
        }

        List<BilibiliOfflineRewardDigestEvent.GiftLine> gifts = person.getGifts();
        if (gifts != null && !gifts.isEmpty()) {
            for (BilibiliOfflineRewardDigestEvent.GiftLine gift : gifts) {
                String text = timePrefix(gift.firstSentAt(), gift.lastSentAt(), headerAt)
                        + "送了 " + UserText.singleLine(gift.name()) + "×" + gift.count();
                if (showRevenue && gift.amountFen() != null) {
                    text += "（合计 ¥" + ReportSharedStyle.yuanFromFen(gift.amountFen()) + "）";
                }
                lines.add(text);
            }
            if (showRevenue && gifts.size() > 1 && person.getGiftAmountFen() != null) {
                lines.add("礼物合计 ¥" + ReportSharedStyle.yuanFromFen(person.getGiftAmountFen()));
            }
        }

        return lines;
    }

    private static String title(BilibiliOfflineRewardDigestEvent event) {
        return (event.isClosingReminder() ? "下播前 10 秒内 · 打赏提醒" : "打赏播报")
                + " · " + TIME_FORMATTER.format(Instant.ofEpochMilli(event.getTimestamp()));
    }

    private static String summary(BilibiliOfflineRewardDigestEvent event, boolean showRevenue) {
        return "另有 " + event.getOmittedCount() + " 人"
                + (showRevenue ? "，合计 ¥" + ReportSharedStyle.yuanFromFen(event.getOmittedAmountFen()) : "");
    }

    private static String timePrefix(Instant first, Instant last, Instant headerAt) {
        if (first == null) {
            return "";
        }
        var start = first.atZone(ZONE).withSecond(0).withNano(0);
        var end = (last == null ? first : last).atZone(ZONE).withSecond(0).withNano(0);
        var headerDay = headerAt.atZone(ZONE).toLocalDate();
        String text = (start.toLocalDate().equals(headerDay) ? MINUTE_FORMATTER : TIME_FORMATTER).format(start);
        if (!start.equals(end)) {
            text += "–" + (end.toLocalDate().equals(start.toLocalDate()) ? MINUTE_FORMATTER : TIME_FORMATTER).format(end);
        }
        return text + " ";
    }

    private static String guardLevelName(int level) {
        return switch (level) {
            case 1 -> "总督";
            case 2 -> "提督";
            case 3 -> "舰长";
            default -> "大航海";
        };
    }

    private static String guardVerb(GuardOperateType operateType) {
        return switch (operateType == null ? GuardOperateType.UNKNOWN : operateType) {
            case ACTIVATION -> "开通了";
            case RENEWAL -> "续费了";
            case UNKNOWN -> "上了";
        };
    }
}
