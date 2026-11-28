package org.frostnova.nova.core.analytics;

import org.frostnova.nova.core.plugin.report.LiveMetricCatalog;
import org.frostnova.nova.core.plugin.report.StreamerComparison;
import org.frostnova.nova.core.plugin.report.StreamerComposition;
import org.frostnova.nova.core.plugin.report.StreamerCoverage;
import org.frostnova.nova.core.plugin.report.StreamerFans;
import org.frostnova.nova.core.plugin.report.StreamerRange;
import org.frostnova.nova.core.model.LiveSession;
import org.frostnova.nova.core.model.StreamerSnapshot;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** 指定主播在任意半开时间区间内的归档概况；名单仅用于计数。 */
public final class StreamerInsights {
    public static StreamerRange recent(int days, Clock clock) {
        Instant now = clock.instant();
        return new StreamerRange(StatisticsDay.startOf(StatisticsDay.today(Clock.fixed(now, clock.getZone()))
                .minusDays(days - 1)), now);
    }
    public record Day(String date, int sessions, long durationSeconds, Double revenue,
                      Long messages, Integer audience, Long follows, List<Long> starts) {}
    public record Capture(long effectiveSeconds, long gapSeconds, int gapSessions) {}

    /** 名单完整性与时长覆盖独立判断，逐场和各级汇总共用。 */
    public static String listQuality(LiveSession session) {
        if (!session.hasUserSets()) return "missing";
        if (session.anonymousCounts() == null) return "unknown";
        return session.anonymousCounts().values().stream().anyMatch(v -> v > 0) ? "anonymous" : "complete";
    }
    public record Result(long from, long to, boolean metricsKnown, int sessions, long durationSeconds,
                         Double revenue, Long messages, Integer audience, Integer interactionAudience,
                         StreamerComposition composition, Long firstRecordedAt, StreamerCoverage coverage,
                         StreamerFans fans, List<Day> daily, Long follows, Capture capture) {}

    public record PeriodComparison(Result current, Result previous, Map<String, StreamerComparison> comparisons,
                                   String comparisonNote) {}

    /** 上期整体前移指定天数，保留尚未结束的统计日进度。 */
    public PeriodComparison compareRecent(Collection<LiveSession> sessions, Collection<StreamerSnapshot> snapshots,
                                          int days, Clock clock, LiveMetricCatalog.Insights rules) {
        StreamerRange range = recent(days, clock);
        return comparePeriods(sessions, snapshots, range.from(), range.to(),
                range.from().minus(days, ChronoUnit.DAYS), range.to().minus(days, ChronoUnit.DAYS), rules);
    }

    /** 比较两段指定区间；各区间含起点、不含终点，输入须属于同一位主播。 */
    public PeriodComparison comparePeriods(Collection<LiveSession> sessions, Collection<StreamerSnapshot> snapshots,
                                            Instant currentFrom, Instant currentTo,
                                            Instant previousFrom, Instant previousTo, LiveMetricCatalog.Insights rules) {
        Result current = calculate(sessions, snapshots, currentFrom, currentTo, rules);
        Result previous = calculate(sessions, snapshots, previousFrom, previousTo, rules);
        Map<String, StreamerComparison> comparisons = new LinkedHashMap<>();
        comparisons.put("durationSeconds", compare(current, previous, current.durationSeconds(),
                previous.durationSeconds(), false, false));
        comparisons.put("revenue", compare(current, previous, current.revenue(), previous.revenue(), true, false));
        comparisons.put("messages", compare(current, previous, current.messages(), previous.messages(), true, false));
        comparisons.put("audience", compare(current, previous, current.audience(), previous.audience(), true, true));
        comparisons.put("interactionAudience", compare(current, previous, current.interactionAudience(),
                previous.interactionAudience(), true, true));
        String note = current.coverage().unknown() + previous.coverage().unknown() > 0
                ? "6.0 之前开播的场次名单完整性未知，观众数对比仅供参考" : null;
        return new PeriodComparison(current, previous, Map.copyOf(comparisons), note);
    }

    private static StreamerComparison compare(Result current, Result previous, Number value, Number baseline,
                                      boolean platformMetric, boolean audienceMetric) {
        if (previous.sessions() == 0) return unavailable("NO_PREVIOUS_SESSIONS", "上期没有开播");
        if (current.sessions() < 2 || previous.sessions() < 2)
            return unavailable("TOO_FEW_SESSIONS", "本期或上期少于 2 场");
        if (platformMetric && !current.metricsKnown()) return unavailable("UNSUPPORTED_METRIC", "平台没有这项口径");
        if (baseline != null && baseline.doubleValue() == 0) return unavailable("PREVIOUS_ZERO", "上期为 0");
        if (audienceMetric && current.coverage().missing() + previous.coverage().missing() > 0)
            return unavailable("MISSING_AUDIENCE_LIST", "有场次没有观众名单");
        return new StreamerComparison((value.doubleValue() - baseline.doubleValue()) / baseline.doubleValue(), null, null);
    }

    private static StreamerComparison unavailable(String code, String reason) {
        return new StreamerComparison(null, code, reason);
    }

    /** 输入场次与快照须属于同一位主播；区间含起点、不含终点。 */
    public Result calculate(Collection<LiveSession> sessions, Collection<StreamerSnapshot> snapshots,
                            Instant from, Instant to, LiveMetricCatalog.Insights rules) {
        if (!from.isBefore(to)) throw new IllegalArgumentException("统计起点必须早于终点");
        long start = from.toEpochMilli();
        long end = to.toEpochMilli();
        Accumulator total = new Accumulator();
        var daily = new TreeMap<java.time.LocalDate, Accumulator>();
        Set<Long> previous = new HashSet<>();
        boolean historyKnown = false;
        Long firstRecordedAt = null;
        for (LiveSession session : sessions) {
            if (session.startTime() >= end) continue;
            if (session.hasUserSets()) {
                if (firstRecordedAt == null || session.startTime() < firstRecordedAt) {
                    firstRecordedAt = session.startTime();
                }
                if (session.startTime() < start) {
                    historyKnown = true;
                    if (rules != null) addUsers(previous, session, rules.audienceSets());
                }
            }
            if (session.startTime() < start) continue;
            total.add(session, rules);
            daily.computeIfAbsent(StatisticsDay.dateOf(Instant.ofEpochMilli(session.startTime())),
                    ignored -> new Accumulator()).add(session, rules);
        }
        List<Day> days = new ArrayList<>();
        var last = StatisticsDay.dateOf(to.minusMillis(1));
        for (var day = StatisticsDay.dateOf(from); !day.isAfter(last); day = day.plusDays(1)) {
            var a = daily.getOrDefault(day, new Accumulator());
            days.add(new Day(day.toString(), a.sessions, a.duration, rules == null ? null : a.revenue,
                    rules == null ? null : a.messages, a.audience(rules), a.follows(rules), List.copyOf(a.starts)));
        }
        StreamerComposition composition = null;
        if (rules != null && historyKnown && total.listed > 0) {
            int returning = (int) total.audience.stream().filter(previous::contains).count();
            composition = new StreamerComposition(total.audience.size() - returning, returning);
        }
        return new Result(start, end, rules != null, total.sessions, total.duration,
                rules == null ? null : total.revenue, rules == null ? null : total.messages,
                total.audience(rules), rules == null || total.listed == 0 ? null : total.interaction.size(),
                composition, firstRecordedAt, total.coverage(), fans(snapshots, start, end, rules), List.copyOf(days), total.follows(rules), total.capture());
    }
    public record TrendBucket(String label, long start, long end, int sessions, long durationSeconds,
                              Double revenue, Long messages, Integer audience, Long follows, List<Long> starts,
                              long effectiveSeconds, StreamerCoverage coverage) {}

    /** 概况口径按统计周期归桶，页面范围外的场次不参与；下钻边界截到页面范围。 */
    public List<TrendBucket> trend(Collection<LiveSession> sessions, Instant from, Instant to,
                                   LiveSessionAnalytics.Period period, LiveMetricCatalog.Insights rules) {
        var grouped = new LinkedHashMap<Long, Accumulator>();
        for (var session : sessions) {
            if (session.startTime() < from.toEpochMilli() || session.startTime() >= to.toEpochMilli()) continue;
            long start = StatisticsDay.startOf(period.startOf(StatisticsDay.dateOf(
                    Instant.ofEpochMilli(session.startTime())))).toEpochMilli();
            grouped.computeIfAbsent(start, ignored -> new Accumulator()).add(session, rules);
        }
        return new LiveSessionAnalytics().aggregate(sessions, period, Set.of(), from, to).stream().map(bucket -> {
            var a = grouped.getOrDefault(bucket.start(), new Accumulator());
            return new TrendBucket(bucket.label(), Math.max(bucket.start(), from.toEpochMilli()),
                    Math.min(bucket.end(), to.toEpochMilli()), a.sessions, a.duration,
                    rules == null ? null : a.revenue, rules == null ? null : a.messages, a.audience(rules),
                    a.follows(rules), List.copyOf(a.starts), a.effective, a.coverage());
        }).toList();
    }

    private static void addUsers(Set<Long> into, LiveSession session, List<String> keys) {
        for (String key : keys) into.addAll(session.userSet(key));
    }

    public static StreamerFans fans(Collection<StreamerSnapshot> snapshots, long from, long to,
                             LiveMetricCatalog.Insights rules) {
        if (rules == null || rules.fansKey() == null) return null;
        var usable = snapshots.stream().filter(s -> s.at() < to && s.has(rules.fansKey()))
                .sorted(Comparator.comparingLong(StreamerSnapshot::at)).toList();
        if (usable.size() < 2) return null;
        StreamerSnapshot baseline = null;
        for (var snapshot : usable) {
            if (snapshot.at() <= from) baseline = snapshot;
        }
        boolean partial = baseline == null;
        if (partial) baseline = usable.get(0);
        var latest = usable.get(usable.size() - 1);
        if (baseline.at() == latest.at()) return null;
        double before = baseline.metric(rules.fansKey());
        double after = latest.metric(rules.fansKey());
        return new StreamerFans(after - before, baseline.at(), before, latest.at(), after, partial);
    }

    static final class Accumulator {
        int sessions, listed, complete, anonymous, unknown, missing;
        long duration, messages, follows, effective;
        int gapSessions;
        double revenue;
        final List<Long> starts = new ArrayList<>();
        final Set<Long> audience = new HashSet<>();
        final Set<Long> interaction = new HashSet<>();

        void add(LiveSession session, LiveMetricCatalog.Insights rules) {
            sessions++;
            starts.add(session.startTime());
            duration += session.durationSeconds();
            effective += StreamerStartSlots.effectiveSeconds(session);
            if (Math.max(session.maintenanceGapSeconds(), session.roomOutageSeconds()) > 0) gapSessions++;
            if (rules != null) {
                revenue += rules.revenue(session.metrics());
                if (rules.messageKey() != null) messages += (long) session.metric(rules.messageKey());
                if (rules.followsKey() != null) follows += (long) session.metric(rules.followsKey());
            }
            switch (listQuality(session)) {
                case "missing" -> { missing++; return; }
                case "unknown" -> unknown++;
                case "anonymous" -> anonymous++;
                case "complete" -> complete++;
                default -> throw new IllegalStateException("Unknown list quality");
            }
            listed++;
            if (rules != null) {
                addUsers(audience, session, rules.audienceSets());
                addUsers(interaction, session, rules.interactionSets());
            }
        }
        StreamerCoverage coverage() { return new StreamerCoverage(complete, anonymous, unknown, missing); }
        Capture capture() { return new Capture(effective, duration - effective, gapSessions); }
        Long follows(LiveMetricCatalog.Insights rules) {
            return rules == null || rules.followsKey() == null ? null : follows;
        }
        Integer audience(LiveMetricCatalog.Insights rules) {
            return rules == null || listed == 0 ? null : audience.size();
        }
    }
}
