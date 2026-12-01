package org.frostnova.nova.core.health;

import org.frostnova.nova.core.plugin.data.TimelineEvent;
import org.frostnova.nova.core.plugin.data.TimelineEventType;
import org.frostnova.nova.core.plugin.data.TimelineWriter;
import lombok.Getter;
import org.frostnova.nova.core.model.PushTarget;
import org.frostnova.nova.core.model.PushUser;
import org.frostnova.nova.core.service.streamer.StreamerNames;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 推送活动记录
 * <p>
 * 记录最近一次推送成功与失败的时间，供健康探针判断「系统是不是还在正常干活」。
 * 只有连接状态是不够的：连接全部正常但一条也没推出去，同样是故障。
 */
@Component
public class PushActivityRecorder {
    /**
     * 保留的推送记录条数
     */
    private static final int HISTORY_CAPACITY = 50;

    /**
     * 最近一次推送成功的时间
     */
    @Getter
    private volatile Instant lastSuccessAt;

    /**
     * 最近一次推送失败的时间
     */
    @Getter
    private volatile Instant lastFailureAt;

    /**
     * 最近一次推送失败的原因
     */
    @Getter
    private volatile String lastFailureReason;

    private final AtomicLong successCount = new AtomicLong();

    private final AtomicLong failureCount = new AtomicLong();

    /**
     * 最近的推送记录，容量固定
     * <p>
     * 「刚才那条推了吗」「为什么没推」此前只能翻 journalctl。此处保留最近若干条供界面查看，
     * 容量固定以免长期运行后无界增长——推送记录是排障线索，不是需要持久化的业务数据。
     */
    private final Deque<PushRecord> history = new ArrayDeque<>();

    /**
     * 事件时间线
     * <p>
     * 与上面那份 {@link #history} <b>并写、不互相取代</b>：内存里这份只有 50 条、
     * 重启即空，答的是「此刻系统还在不在干活」；时间线落磁盘、按日留存，
     * 答的是「昨晚那条到底怎么了」。把前者换成后者，健康探针就得去读文件才能判活。
     */
    private final TimelineWriter timeline;

    private final StreamerNames names;

    public PushActivityRecorder(TimelineWriter timeline) { this(timeline, StreamerNames.none()); }

    @Autowired
    public PushActivityRecorder(TimelineWriter timeline, StreamerNames names) {
        this.timeline = timeline;
        this.names = names;
    }

    private PushUser streamer(PushTarget channel) {
        PushUser user = channel == null ? null : channel.getUser();
        return user == null || user.getPlatform() == null || user.getUid() == null ? null : user;
    }

    private TimelineEvent.Builder withStreamer(TimelineEvent.Builder event, PushUser user) {
        if (user == null) return event;
        String name = names.uname(user);
        return event.streamer(name == null || name.isBlank() ? String.valueOf(user.getUid()) : name)
                .detail("streamerPlatform", user.getPlatform()).detail("streamerUid", String.valueOf(user.getUid()));
    }

    private PushRecord record(Instant at, String platform, String target, String summary, boolean success,
                              String reason, boolean uncertain, PushUser user) {
        return new PushRecord(at, platform, target, summary, success, reason, uncertain,
                user == null ? null : user.getPlatform(), user == null ? null : user.getUid());
    }

    /**
     * 记录一次推送成功
     * @param platform 推送平台
     * @param target 推送目标描述
     * @param summary 消息摘要
     * @param elapsedMillis 投递耗时，单位毫秒
     */
    public void recordSuccess(String platform, String target, String summary, long elapsedMillis) {
        recordSuccess(platform, target, summary, elapsedMillis, null);
    }

    public void recordSuccess(String platform, String target, String summary, long elapsedMillis, PushTarget channel) {
        recordDelivered(platform, target, summary, elapsedMillis, channel, null);
    }

    /** 记录已送达的推送，部分图片未送达时在日志页标为警告。 */
    public void recordImageDegraded(String platform, String target, String summary, String reason,
                                    long elapsedMillis, PushTarget channel) {
        recordDelivered(platform, target, summary, elapsedMillis, channel,
                reason == null || reason.isBlank() ? "未给出原因" : reason);
    }

    private void recordDelivered(String platform, String target, String summary, long elapsedMillis,
                                 PushTarget channel, String imageFailure) {
        PushUser user = streamer(channel);
        lastSuccessAt = Instant.now();
        successCount.incrementAndGet();
        append(record(lastSuccessAt, platform, target, summary, true, null, false, user));

        var event = TimelineEvent.of(TimelineEventType.PUSH_SENT,
                imageFailure == null ? TimelineEvent.Level.INFO : TimelineEvent.Level.WARN);
        if (imageFailure != null) {
            event.detail("reason", imageFailure);
        }
        timeline.record(withStreamer(event, user)
                .at(lastSuccessAt)
                .channel(target)
                .text((imageFailure == null ? "已推送：" : "已推送（部分图片未送达）：") + summary)
                .detail("platform", platform)
                .detail("elapsed_ms", String.valueOf(elapsedMillis))
                .build());
    }

    /**
     * 记录一次推送失败
     * @param platform 推送平台
     * @param target 推送目标描述
     * @param summary 消息摘要
     * @param reason 失败原因
     * @param elapsedMillis 投递耗时，单位毫秒
     */
    public void recordFailure(String platform, String target, String summary, String reason, long elapsedMillis) {
        recordFailure(platform, target, summary, reason, elapsedMillis, null);
    }

    public void recordFailure(String platform, String target, String summary, String reason, long elapsedMillis, PushTarget channel) {
        PushUser user = streamer(channel);
        lastFailureAt = Instant.now();
        lastFailureReason = reason;
        failureCount.incrementAndGet();
        append(record(lastFailureAt, platform, target, summary, false, reason, false, user));

        timeline.record(withStreamer(TimelineEvent.of(TimelineEventType.PUSH_FAILED, TimelineEvent.Level.ERROR), user)
                .at(lastFailureAt)
                .channel(target)
                .text("推送失败：" + (reason == null || reason.isBlank() ? "未给出原因" : reason))
                .detail("platform", platform)
                .detail("summary", summary)
                .detail("elapsed_ms", String.valueOf(elapsedMillis))
                .build());
    }

    /**
     * 记录一次送达不明的推送：请求已经交出去，没等到回包
     * <p>
     * 既不算成功也不算失败，两个计数与「最近一次」都不动：记成成功会让没收到的那条看着到了，
     * 记成失败会让健康探针报「推送坏了」，而这一条可能已经在群里。
     * @param platform 推送平台
     * @param target 推送目标描述
     * @param summary 消息摘要
     * @param reason 适配器给的说法
     * @param elapsedMillis 投递耗时，单位毫秒
     */
    public void recordUncertain(String platform, String target, String summary, String reason, long elapsedMillis) {
        recordUncertain(platform, target, summary, reason, elapsedMillis, null);
    }

    public void recordUncertain(String platform, String target, String summary, String reason, long elapsedMillis, PushTarget channel) {
        PushUser user = streamer(channel);
        Instant at = Instant.now();
        append(record(at, platform, target, summary, false, reason, true, user));

        timeline.record(withStreamer(TimelineEvent.of(TimelineEventType.PUSH_UNCERTAIN, TimelineEvent.Level.WARN), user)
                .at(at)
                .channel(target)
                .text("送达不明（可能已发出，未重发）：" + summary)
                .detail("platform", platform)
                .detail("reason", reason == null || reason.isBlank() ? "未给出原因" : reason)
                .detail("elapsed_ms", String.valueOf(elapsedMillis))
                .build());
    }

    /**
     * 获取最近的推送记录，按时间倒序
     * @return 推送记录列表
     */
    public List<PushRecord> getHistory() {
        synchronized (history) {
            List<PushRecord> records = new ArrayList<>(history);
            Collections.reverse(records);
            return records;
        }
    }

    private void append(PushRecord record) {
        synchronized (history) {
            if (history.size() >= HISTORY_CAPACITY) {
                history.removeFirst();
            }
            history.addLast(record);
        }
    }

    /**
     * 单条推送记录
     *
     * @param at 时间
     * @param platform 推送平台
     * @param target 推送目标描述，例如「群 12345」
     * @param summary 消息摘要
     * @param success 是否成功
     * @param reason 失败原因，成功时为空
     * @param uncertain 送达不明：请求已交出去、没等到回包，此时 success 为 false
     */
    public record PushRecord(Instant at, String platform, String target, String summary, boolean success, String reason,
                             boolean uncertain, String streamerPlatform, Long streamerUid) {
        public PushRecord(Instant at, String platform, String target, String summary, boolean success, String reason, boolean uncertain) {
            this(at, platform, target, summary, success, reason, uncertain, null, null);
        }
        public PushRecord(Instant at, String platform, String target, String summary, boolean success, String reason) {
            this(at, platform, target, summary, success, reason, false, null, null);
        }
    }

    /**
     * 累计推送成功次数
     * @return 成功次数
     */
    public long getSuccessCount() {
        return successCount.get();
    }

    /**
     * 累计推送失败次数
     * @return 失败次数
     */
    public long getFailureCount() {
        return failureCount.get();
    }
}
