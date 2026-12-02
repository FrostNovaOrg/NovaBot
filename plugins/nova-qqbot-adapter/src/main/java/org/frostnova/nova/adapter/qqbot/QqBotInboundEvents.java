package org.frostnova.nova.adapter.qqbot;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.frostnova.nova.core.event.remote.NovaRemoteMessageEvent;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.plugin.data.TimelineEvent;
import org.frostnova.nova.core.plugin.data.TimelineEventType;
import org.frostnova.nova.core.plugin.data.TimelineWriter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.regex.Pattern;

import static org.frostnova.nova.adapter.qqbot.QqBotDirectory.ProactiveStatus.DISABLED;
import static org.frostnova.nova.adapter.qqbot.QqBotDirectory.ProactiveStatus.ENABLED;
import static org.frostnova.nova.adapter.qqbot.QqBotDirectory.SwitchSource.EVENT;

/** 将开放平台群事件接入群对照表和核心命令。 */
@Slf4j
@NovaComponent
final class QqBotInboundEvents implements QqBotEventListener {
    private static final Duration MESSAGE_MAX_AGE = Duration.ofMinutes(30);
    private static final long REPLAY_WINDOW_MILLIS = Duration.ofHours(1).toMillis();
    private static final int MAX_RECENT_EVENTS = 5000;
    private static final Pattern WORD = Pattern.compile("\\P{IsWhite_Space}+");
    private static final String EVERYONE_TOKEN = "<@all>";
    private static final String INVALID_CODE = "认领码不对或已过期";
    private static final String MALFORMED_CLAIM = "这个认领码格式不对，已作废，请到控制台重新生成";

    private final QqBotDirectory directory;
    private final QqBotSettings settings;
    private final QqBotMembers members;
    private final QqBotSender sender;
    private final ObjectProvider<TimelineWriter> timeline;
    private final ApplicationEventPublisher publisher;
    private final QqBotGatewayScheduler scheduler;
    private final QqBotReplyWindows replies;
    private final QqBotWelcome welcome;
    private final LinkedHashMap<EventKey, Long> recentEvents = new LinkedHashMap<>();

    QqBotInboundEvents(QqBotDirectory directory, ApplicationEventPublisher publisher, QqBotGatewayScheduler scheduler,
                       QqBotSettings settings, QqBotReplyWindows replies, QqBotWelcome welcome,
                       QqBotMembers members, QqBotSender sender, ObjectProvider<TimelineWriter> timeline) {
        this.directory = directory;
        this.settings = settings;
        this.members = members;
        this.sender = sender;
        this.timeline = timeline;
        this.publisher = publisher;
        this.scheduler = scheduler;
        this.replies = replies;
        this.welcome = welcome;
    }

    @Override
    public void onEvent(String name, Object data, String eventId, Long sequence) {
        onEventForApp(settings.snapshot().appId(), name, data, eventId, sequence);
    }

    @Override
    public void onEventForApp(String appId, String name, Object data, String eventId, Long sequence) {
        var credentials = settings.snapshot().credentials();
        if (!credentials.configured() || !credentials.appId().equals(appId)) return;
        try {
            switch (name) {
                case "GROUP_AT_MESSAGE_CREATE", "GROUP_MESSAGE_CREATE" ->
                        routeGroupMessage(credentials, name, requireObject(data));
                case "GROUP_ADD_ROBOT", "GROUP_DEL_ROBOT", "GROUP_MSG_RECEIVE", "GROUP_MSG_REJECT" ->
                        updateDirectory(credentials, name, requireObject(data), eventId);
                case "FRIEND_ADD", "FRIEND_DEL", "C2C_MESSAGE_CREATE", "C2C_MSG_REJECT", "C2C_MSG_RECEIVE" ->
                        log.debug("忽略 QQ 开放平台好友或单聊事件 {}", name);
                default -> { }
            }
        } catch (RuntimeException e) {
            // 异常信息可能带有报文内容。
            log.warn("处理 QQ 开放平台事件 {} 失败（{}）", name, e.getClass().getSimpleName());
        }
    }

    private void routeGroupMessage(QqBotSettings.Credentials credentials, String name, JSONObject message) {
        boolean dedicatedEvent = "GROUP_AT_MESSAGE_CREATE".equals(name);
        List<?> mentions = message.get("mentions") instanceof JSONArray items ? items : List.of();
        JSONObject selfMention = null;
        boolean mentionsEveryone = false;
        List<String> details = log.isDebugEnabled() ? new ArrayList<>(mentions.size()) : null;
        for (Object item : mentions) {
            JSONObject mention = item instanceof JSONObject object ? object : null;
            Object scope = mention == null ? null : mention.get("scope");
            Object isYou = mention == null ? null : mention.get("is_you");
            if ("all".equals(scope)) {
                mentionsEveryone = true;
            } else if (selfMention == null && Boolean.TRUE.equals(isYou)) {
                selfMention = mention;
            }
            if (details != null) {
                Object safeScope = scope == null || "all".equals(scope) || "single".equals(scope) ? scope : "unknown";
                details.add("{scope=" + safeScope + ", is_you=" + (isYou instanceof Boolean ? isYou : null) + "}");
            }
        }

        String content = text(message.get("content"));
        boolean hasEveryoneToken = content != null && content.contains(EVERYONE_TOKEN);
        // 专用事件可以省略机器人的提及项，但已有全体提及时不能靠事件名认定。
        boolean mentionsBot = selfMention != null || (dedicatedEvent && !mentionsEveryone && !hasEveryoneToken);
        if (details != null) {
            log.debug("QQ 群消息提及判定 {} mentions={} details={} mentionsBot={}",
                    name, mentions.size(), details, mentionsBot);
        }
        if (!mentionsBot) return;

        if (content != null) {
            if (hasEveryoneToken) content = content.replace(EVERYONE_TOKEN, " ");
            if (!dedicatedEvent) {
                String memberOpenId = text(selfMention.get("member_openid"));
                if (memberOpenId != null && !memberOpenId.isBlank()) {
                    content = content.replace("<@" + memberOpenId + ">", "");
                }
                content = content.strip();
            }
        }
        publishGroupMessage(credentials, message, content);
    }

    private void publishGroupMessage(QqBotSettings.Credentials credentials, JSONObject message, String content) {
        String id = requireText(message, "id");
        if (!remember(new EventKey("message", id, null))) {
            return;
        }
        JSONObject author = requireObject(message.get("author"));
        if (Boolean.TRUE.equals(author.get("bot"))) {
            return;
        }
        Instant at = Instant.parse(requireText(message, "timestamp"));
        Instant now = Instant.now();
        if (at.isBefore(now.minus(MESSAGE_MAX_AGE))) {
            log.info("忽略超过 30 分钟的 QQ 官方机器人群消息");
            return;
        }
        String groupOpenId = requireText(message, "group_openid");
        String memberOpenId = requireText(author, "member_openid");
        String appId = credentials.appId();
        long group = directory.groupSeen(appId, groupOpenId, at);
        long member = directory.memberSeen(appId, memberOpenId, at);
        String nickname = nickname(author, groupOpenId, memberOpenId);
        members.observe(appId, group, member, nickname, at);
        if (settings.snapshot().credentials() != credentials) return;

        var reply = replies.get(appId, id, at, now);
        String candidate = claimCandidate(content);
        if (members.invalidateMalformedClaim(credentials, content, candidate)) {
            sender.submitClaimReply(credentials, group, id, reply, MALFORMED_CLAIM);
            return;
        }
        if (candidate != null) {
            replyToClaim(credentials, group, member, nickname, candidate, id, reply);
            return;
        }
        String safeContent = members.maskClaimCodes(content);
        var event = new NovaRemoteMessageEvent(QqBotPluginAutoConfiguration.PLATFORM, "group", group, member,
                safeContent == null ? "" : safeContent.strip(), text(author.get("member_role")), true);
        event.setMessageId(id);
        if (settings.snapshot().credentials() == credentials) publisher.publishEvent(event);
    }

    private void replyToClaim(QqBotSettings.Credentials credentials, long group, long member,
                              String nickname, String candidate, String messageId, QqBotReplyWindows.Window reply) {
        QqBotMembers.Claim claim;
        try {
            claim = members.redeem(credentials, group, member, nickname, candidate);
        } catch (IllegalStateException e) {
            log.warn("无法保存官方机器人的超级管理员认领");
            sender.submitClaimReply(credentials, group, messageId, reply, "暂时无法保存认领结果，请稍后重试");
            return;
        }
        if (claim == null) {
            sender.submitClaimReply(credentials, group, messageId, reply, INVALID_CODE);
            return;
        }
        sender.submitClaimReply(credentials, group, messageId, reply, "已认领超级管理员：" + claim.nickname());
        String groupName = directory.groupDisplayName(credentials.appId(), group);
        timeline.ifAvailable(writer -> writer.record(TimelineEvent
                .of(TimelineEventType.SUPER_ADMIN_CLAIMED, TimelineEvent.Level.INFO)
                .at(claim.claimedAt())
                .text("群『" + groupName + "』的『" + claim.nickname() + "』认领了超级管理员")
                .build()));
    }

    private static String claimCandidate(String content) {
        if (content == null) return null;
        var words = WORD.matcher(content);
        if (!words.find() || !"认领".equals(words.group())) return null;
        String candidate = words.find() ? words.group() : "";
        return words.find() ? "" : candidate;
    }

    private static String nickname(JSONObject author, String groupOpenId, String memberOpenId) {
        String name = text(author.get("member_nickname"));
        if (name == null || name.isBlank()) name = text(author.get("username"));
        if (name == null || name.isBlank()) return null;
        return name.strip().replace(groupOpenId, "…").replace(memberOpenId, "…");
    }

    private void updateDirectory(QqBotSettings.Credentials credentials, String name, JSONObject event, String eventId) {
        String groupOpenId = requireText(event, "group_openid");
        Instant at = groupEventTime(event.getString("timestamp"));
        EventKey key = eventId == null || eventId.isBlank()
                ? new EventKey(name, groupOpenId, at) : new EventKey("dispatch", eventId, null);
        if (settings.snapshot().credentials() != credentials || !remember(key)) {
            return;
        }
        switch (name) {
            case "GROUP_ADD_ROBOT" -> {
                long group = directory.groupJoined(groupOpenId, at);
                var current = settings.snapshot();
                if (current.credentials() == credentials && current.welcomeEnabled()) {
                    welcome.send(credentials.appId(), group, groupOpenId, eventId);
                }
            }
            case "GROUP_DEL_ROBOT" -> directory.groupRemoved(groupOpenId, at);
            case "GROUP_MSG_RECEIVE", "GROUP_MSG_REJECT" -> {
                long group = directory.groupSeen(groupOpenId, at);
                directory.recordProactive(group, name.equals("GROUP_MSG_RECEIVE") ? ENABLED : DISABLED, EVENT, at);
            }
        }
    }

    private boolean remember(EventKey key) {
        long now = scheduler.nowMillis();
        var arrivals = recentEvents.values().iterator();
        while (arrivals.hasNext() && now - arrivals.next() >= REPLAY_WINDOW_MILLIS) {
            arrivals.remove();
        }
        if (recentEvents.containsKey(key)) {
            return false;
        }
        if (recentEvents.size() == MAX_RECENT_EVENTS) {
            var oldest = recentEvents.keySet().iterator();
            oldest.next();
            oldest.remove();
        }
        recentEvents.put(key, now);
        return true;
    }

    private static Instant groupEventTime(String timestamp) {
        try {
            return Instant.ofEpochSecond(Long.parseLong(timestamp));
        } catch (NumberFormatException e) {
            return Instant.parse(timestamp);
        }
    }

    private static JSONObject requireObject(Object value) {
        if (value instanceof JSONObject object) {
            return object;
        }
        throw new IllegalArgumentException("事件字段不是对象");
    }

    private static String requireText(JSONObject object, String field) {
        String value = text(object.get(field));
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("事件缺少字段 " + field);
        }
        return value;
    }

    private static String text(Object value) {
        return value instanceof String string ? string : null;
    }

    private record EventKey(String type, String id, Instant timestamp) {}
}
