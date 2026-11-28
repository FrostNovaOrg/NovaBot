package org.frostnova.nova.report.analytics;

import org.frostnova.nova.bilibili.model.BilibiliLiveMetric;
import org.frostnova.nova.bilibili.model.BilibiliStreamerMetric;
import org.frostnova.nova.core.plugin.report.LiveMetricCatalog;
import org.frostnova.nova.core.plugin.NovaComponent;

import java.util.List;
import java.util.stream.Stream;

/**
 * 哔哩哔哩指标说明
 * <p>
 * {@link #metrics()} 是周月统计用的可累加指标，{@link #snapshotMetrics()} 是
 * 基础数据快照的说明，{@link #liveMetrics()} 是正在直播卡的说明。下面这一整段说的是可累加表。
 * <p>
 * 只列**可累加**的指标：周月统计做的就是相加，列进来就等于声明「这个数相加有意义」。
 * <p>
 * <b>三项开播快照被有意排除</b>——{@code fans_at_start} / {@code fans_medal_at_start} /
 * {@code guard_at_start} 记的是开播那一刻的存量，把一个月里十场的粉丝数加起来，
 * 得到的既不是月初也不是月末的粉丝数，是个无中生有的数。
 * 想看粉丝增长得记每场的涨幅（终值减快照），归档里没有这一项，硬凑不如不给。
 * <p>
 * <b>在线人数与高能用户也被排除</b>——它们是每场的瞬时峰值，周月统计只会把各场峰值相加，
 * 得到的既不是同时在线人数也不是高能用户人次，是个看起来合理的错数。
 * <p>
 * 顺序即界面展示顺序，按运营关心的程度排：先看互动量，再看收入，最后是长尾。
 */
@NovaComponent
public class BilibiliLiveMetricCatalog implements LiveMetricCatalog {
    private static final List<Metric> METRICS = List.of(
            Metric.count(BilibiliLiveMetric.DANMU_COUNT, "弹幕", "条"),
            // 这两个是一对，要挨着看：主播到手的与观众花掉的，差额来自盲盒运气和背包礼物。
            // 界面上不用「实扣」这个内部叫法——主播容易读成「从我这儿扣钱」
            Metric.money(BilibiliLiveMetric.GIFT_VALUE, "礼物价值"),
            Metric.money(BilibiliLiveMetric.GIFT_PAID, "观众消耗"),
            Metric.count(BilibiliLiveMetric.SUPER_CHAT_COUNT, "醒目留言", "条"),
            Metric.money(BilibiliLiveMetric.SUPER_CHAT_VALUE, "醒目留言价值"),
            Metric.money(BilibiliLiveMetric.GUARD_VALUE, "大航海价值"),
            Metric.count(BilibiliLiveMetric.CAPTAIN_COUNT, "舰长", "人次"),
            Metric.count(BilibiliLiveMetric.COMMANDER_COUNT, "提督", "人次"),
            Metric.count(BilibiliLiveMetric.GOVERNOR_COUNT, "总督", "人次"),
            Metric.count(BilibiliLiveMetric.FOLLOW_COUNT, "新增关注", "人次"),
            Metric.count(BilibiliLiveMetric.LIKE_TOTAL, "点赞", "次"),
            Metric.count(BilibiliLiveMetric.SHARE_COUNT, "分享", "人次"),
            // 单位写「人次」而不是「人」：单场是这场的独立人数，而周月汇总是把各场相加，
            // 同一个人两场都来会被算两次。与已有的点赞总数（同为服务端下发的累计值）口径一致
            Metric.count(BilibiliLiveMetric.WATCHED_COUNT, "看过", "人次"),
            Metric.count(BilibiliLiveMetric.BOX_COUNT, "盲盒", "个"),
            Metric.money(BilibiliLiveMetric.BOX_PROFIT, "盲盒盈亏"),
            Metric.count(BilibiliLiveMetric.FREE_GIFT_COUNT, "免费礼物", "个")
    );

    // 只用于本场显示，不改变周期统计的可累加范围。
    private static final List<Metric> LIVE_METRICS = Stream.concat(METRICS.stream(), Stream.of(
            Metric.count(BilibiliLiveMetric.GUARD_OPEN_COUNT, "大航海新开", "人次"),
            Metric.count(BilibiliLiveMetric.GUARD_RENEW_COUNT, "大航海续费", "人次"),
            Metric.count(BilibiliLiveMetric.IMAGE_DEGRADED_COUNT, "推送图片未送达", "条"),
            Metric.count(BilibiliLiveMetric.ENTER_COUNT, "进房人次", "人次"),
            Metric.count(BilibiliLiveMetric.FANS_AT_START, "开播时粉丝", "人"),
            Metric.count(BilibiliLiveMetric.FANS_MEDAL_AT_START, "开播时粉丝团", "人"),
            Metric.count(BilibiliLiveMetric.GUARD_AT_START, "开播时大航海", "人")
    )).toList();

    /**
     * 基础数据快照那三项，与 {@code BilibiliStreamerSnapshotService} 采的键一一对应
     * <p>
     * 正是上面被排除在可累加集之外的那三个存量。<b>排除的是「相加」，不是「说不出名字」</b>——
     * 主播页那张基础数据卡照样要显示它们，只不过显示的是最近一次采到的值，不做任何聚合。
     * 采样服务多采一项时这里要跟着加，否则界面上那一行显示的是 {@code fans_medal} 这样的裸键。
     */
    private static final List<Metric> SNAPSHOT_METRICS = List.of(
            Metric.count(BilibiliStreamerMetric.FANS, "粉丝", "人"),
            Metric.count(BilibiliStreamerMetric.FANS_MEDAL, "粉丝团", "人"),
            Metric.count(BilibiliStreamerMetric.GUARD, "大航海", "人")
    );

    @Override
    public String platform() {
        return "bilibili";
    }

    @Override
    public List<Metric> metrics() {
        return METRICS;
    }

    @Override
    public List<Metric> liveMetrics() {
        return LIVE_METRICS;
    }

    @Override
    public List<Metric> snapshotMetrics() {
        return SNAPSHOT_METRICS;
    }
    @Override
    public String audienceRevenueRanking() {
        return BilibiliLiveMetric.REVENUE_USERS;
    }

    @Override
    public Insights insights() {
        List<String> interaction = List.of(BilibiliLiveMetric.DANMU_USERS, BilibiliLiveMetric.LIKE_USERS,
                BilibiliLiveMetric.GIFT_USERS, BilibiliLiveMetric.SUPER_CHAT_USERS,
                BilibiliLiveMetric.BOX_USERS, BilibiliLiveMetric.BOX_PROFIT_USERS,
                BilibiliLiveMetric.GUARD_USERS, BilibiliLiveMetric.REVENUE_USERS);
        var audience = new java.util.ArrayList<>(interaction);
        audience.add(BilibiliLiveMetric.ENTER_USERS);
        return new Insights(List.of(BilibiliLiveMetric.GIFT_VALUE, BilibiliLiveMetric.SUPER_CHAT_VALUE,
                BilibiliLiveMetric.GUARD_VALUE), BilibiliLiveMetric.DANMU_COUNT,
                List.copyOf(audience), interaction, BilibiliStreamerMetric.FANS, BilibiliLiveMetric.FOLLOW_COUNT);
    }
}
