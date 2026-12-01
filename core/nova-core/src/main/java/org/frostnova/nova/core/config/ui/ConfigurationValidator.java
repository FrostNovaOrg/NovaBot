package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.service.push.NovaEventHandlerService;
import org.frostnova.nova.core.service.state.RevenueVisibilityService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 配置内容校验器
 * <p>
 * 存在的意义是防止使用者把自己锁在门外：推送配置写坏后，运行期只会表现为
 * 「这个主播没有推送」，排查成本极高，因此必须在保存时就拦下。
 */
@Slf4j
@Service
public class ConfigurationValidator {
    /**
     * 单次校验最多报告的问题数
     * <p>
     * 一处结构性错误往往会连带出大量衍生问题，全部列出反而淹没真正的原因。
     */
    private static final int MAX_ISSUES = 10;

    private final NovaEventHandlerService handlerService;

    @Autowired
    public ConfigurationValidator(NovaEventHandlerService handlerService) {
        this.handlerService = handlerService;
    }

    /**
     * 校验 datasource.json 内容
     * <p>
     * 除 JSON 格式外还检查语义：处理器类名与推送平台写错时，运行期只会表现为「这个主播没有推送」，
     * 排查成本极高，因此必须在保存时就拦下。
     * @param content 文件内容
     * @param knownPlatforms 已注册的推送平台名
     * @return 问题列表，为空表示通过
     */
    public List<String> validateDatasource(String content, Set<String> knownPlatforms) {
        return validateDatasource(content, knownPlatforms, null);
    }

    /** 始终校验所有主播的身份，其余字段只检查本次提交的主播。 */
    public List<String> validateDatasource(String content, Set<String> knownPlatforms, Set<String> submitted) {
        return validateDatasource(content, knownPlatforms, submitted, false);
    }

    /**
     * 成员保存自己的主播时用：判法与 {@link #validateDatasource(String, Set, Set)} 相同
     * <p>
     * 不同只在说法：本次没提交的条目身份有问题时，不写那一条在第几位、uid 是多少，
     * 只在末尾报一句 {@link #OTHER_ENTRIES}——那几条不是这位成员的。他自己那一条的问题照旧逐条说明。
     */
    public List<String> validateMemberDatasource(String content, Set<String> knownPlatforms, Set<String> submitted) {
        return validateDatasource(content, knownPlatforms, submitted, true);
    }

    /** 别的条目有问题、成员存不了时，他看到的那一句 */
    public static final String OTHER_ENTRIES = "配置文件里有别的条目需要管理员处理，暂时无法保存";

    private List<String> validateDatasource(String content, Set<String> knownPlatforms, Set<String> submitted, boolean hideOthers) {
        JSONArray users;
        try {
            users = JSON.parseArray(content);
        } catch (Exception e) {
            return List.of("内容不是合法的 JSON 数组，已拒绝保存");
        }

        if (users == null) {
            return List.of("内容不是合法的 JSON 数组，已拒绝保存");
        }

        List<String> issues = new ArrayList<>();
        // 成员保存时别人条目的问题记在这里，不进 issues：最后只合成一句 OTHER_ENTRIES
        List<String> others = new ArrayList<>();
        boolean hide = hideOthers && submitted != null;
        Set<String> seenUsers = new HashSet<>();
        // 取「认得的」而不是「已注册的」：处理器换过包名之后，老配置里写的是旧名，
        // 运行期按别名回落照样认得出。这里若按主表拦，就成了「跑得起来却存不下去」——
        // 使用者被自己那份还能用的配置挡在保存之外，而界面不会告诉他该改哪儿
        Set<String> handlers = handlerService.getAcceptedHandlerClasses();

        for (int i = 0; i < users.size() && issues.size() < MAX_ISSUES; i++) {
            JSONObject user;
            try {
                user = users.getJSONObject(i);
            } catch (Exception e) {
                (hide ? others : issues).add("第 " + (i + 1) + " 个主播不是对象结构");
                continue;
            }

            List<String> identity = hide && !submitted.contains(userKey(user)) ? others : issues;
            String where = "第 " + (i + 1) + " 个主播";
            Long uid = readUid(user);
            if (uid == null) {
                identity.add(where + "缺少 uid，或 uid 不是数字");
            }

            String platform = user.getString("platform");
            if (platform == null || platform.isBlank()) {
                identity.add(where + "缺少 platform");
            }

            if (uid != null && platform != null && !seenUsers.add(platform + ":" + uid)) {
                identity.add(where + "（uid " + uid + "）重复配置，同一平台下的同一 uid 只能出现一次");
            }

            if (submitted != null && !submitted.contains(userKey(user))) continue;

            checkUserLists(user, where + "（" + platform + ", uid " + uid + "）", issues);
            String streamer = where + "（" + platform + ", uid " + uid + "）";
            checkTargets(user.getJSONArray("targets"), streamer, knownPlatforms, handlers, issues);
        }

        if (!others.isEmpty()) issues.add(OTHER_ENTRIES);
        return issues;
    }

    /** 按主播比较内容，重排或格式化不算更改；新增主播总会校验。 */
    public static Set<String> changedUsers(JSONArray before, JSONArray after) {
        Map<String, JSONObject> old = new HashMap<>();
        if (before != null) for (Object value : before) {
            if (value instanceof JSONObject user) old.put(userKey(user), user);
        }
        Set<String> changed = new HashSet<>();
        for (Object value : after) {
            if (value instanceof JSONObject user && !Objects.equals(user, old.get(userKey(user)))) changed.add(userKey(user));
        }
        return changed;
    }

    /**
     * 读主播的 uid，读不出（手改成「abc」这类非数字字符串时会抛异常）当作 uid 不是数字
     * <p>
     * 不让异常冒出去：那样保存报错就成了异常原文，连同那个原值一起交给保存的人。
     */
    private static Long readUid(JSONObject user) {
        try {
            return user.getLong("uid");
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    private static String userKey(JSONObject user) { return user.getString("platform") + ":" + user.getString("uid"); }

    /** 检查提交保存的通道，允许其他主播的旧配置留待各自保存时处理。 */
    static List<String> validateAssistantRevenue(JSONArray users, Set<String> submitted) {
        List<String> issues = new ArrayList<>();
        for (Object entry : users) {
            if (!(entry instanceof JSONObject user) || submitted != null && !submitted.contains(userKey(user))
                    || !(user.get("targets") instanceof JSONArray targets)) continue;
            for (Object item : targets) {
                if (!(item instanceof JSONObject target) || !Boolean.TRUE.equals(target.get("assistantEnabled"))) continue;
                if (!assistantEnabled(target)) {
                    issues.add("会话 " + target.getString("num") + "：请先把这个通道的金额设为可见，再开启智能助手");
                    if (issues.size() == MAX_ISSUES) return issues;
                }
            }
        }
        return issues;
    }

    static boolean assistantEnabled(JSONObject target) {
        if (target == null || !Boolean.TRUE.equals(target.get("assistantEnabled"))) return false;
        try {
            PushTargetType type = PushTargetType.of(target.getIntValue("type", -1));
            return RevenueVisibilityService.isVisible(type, target.getBoolean("revenueVisible"));
        } catch (RuntimeException malformed) {
            return false;
        }
    }

    private void checkUserLists(JSONObject user, String where, List<String> issues) {
        for (String field : List.of("dynamicBlockWords", "wordCloudBlockWords", "wordCloudExcludeUids")) {
            Object value = user.get(field);
            if (value == null) continue;
            String label = switch (field) {
                case "dynamicBlockWords" -> "动态屏蔽词";
                case "wordCloudBlockWords" -> "词云屏蔽词";
                default -> "词云排除名单";
            };
            String at = where + "的" + label + "（" + field + "）";
            if (!(value instanceof JSONArray list)) {
                issues.add(at + " 必须为字符串数组");
                continue;
            }
            if (list.size() > 500) issues.add(at + " 最多 500 条，第 501 条起超出上限");
            for (int i = 0; i < list.size() && issues.size() < MAX_ISSUES; i++) {
                String row = at + " 第 " + (i + 1) + " 条";
                if (!(list.get(i) instanceof String text)) {
                    issues.add(row + "必须为字符串");
                    continue;
                }
                String trimmed = text.strip();
                if (trimmed.isEmpty()) issues.add(row + "去掉首尾空白后不能为空");
                else if (trimmed.codePointCount(0, trimmed.length()) > 50) issues.add(row + "不能超过 50 个字");
                else if (field.equals("wordCloudExcludeUids") && !trimmed.matches("0*[1-9][0-9]*")) {
                    issues.add(row + "必须为纯数字的正整数 uid");
                }
            }
        }
    }

    /**
     * 校验推送目标
     */
    private void checkTargets(JSONArray targets, String where, Set<String> knownPlatforms, Set<String> handlers, List<String> issues) {
        if (targets == null) {
            return;
        }

        for (int i = 0; i < targets.size() && issues.size() < MAX_ISSUES; i++) {
            JSONObject target;
            try {
                target = targets.getJSONObject(i);
            } catch (Exception e) {
                issues.add(where + "的第 " + (i + 1) + " 个推送目标不是对象结构");
                continue;
            }

            String at = where + "的第 " + (i + 1) + " 个推送目标";

            String platform = target.getString("platform");
            if (platform == null || platform.isBlank()) {
                issues.add(at + "缺少 platform");
            } else if (!knownPlatforms.isEmpty() && !knownPlatforms.contains(platform)) {
                issues.add(at + "的推送平台 " + platform + " 未配置，可用的有: " + String.join("、", knownPlatforms));
            }

            // 取值须与 PushTargetType 的 code 一致：FRIEND(0)、GROUP(1)。
            // 不能凭直觉写成「1 群聊、2 私聊」——2 会被解析为 UNKNOWN，运行期直接丢弃该消息
            Integer type = target.getInteger("type");
            if (type == null || (type != PushTargetType.FRIEND.getCode() && type != PushTargetType.GROUP.getCode())) {
                issues.add(at + "的 type 必须为 " + PushTargetType.GROUP.getCode() + "（群聊）或 "
                        + PushTargetType.FRIEND.getCode() + "（私聊）");
            }

            if (target.getLong("num") == null) {
                issues.add(at + "缺少 num（群号或用户号），或其不是数字");
            }

            checkChannelSettings(target, at, issues);
            checkMessages(target.getJSONArray("messages"), at, handlers, issues);
        }
    }

    public List<String> validateChannelSettings(JSONObject target) {
        List<String> issues = new ArrayList<>();
        checkChannelSettings(target, "通道设置", issues);
        return issues;
    }

    private void checkChannelSettings(JSONObject target, String at, List<String> issues) {
        Object revenue = target.get("revenueVisible");
        if (revenue != null && !(revenue instanceof Boolean)) issues.add(at + "的 revenueVisible 必须为 true、false 或 null");
        Object quiet = target.get("quietHours");
        if (quiet != null) {
            if (!(quiet instanceof JSONObject q)) issues.add(at + "的 quietHours 必须为对象或 null");
            else {
                Object mode = q.get("mode");
                if (!(mode instanceof String) || !Set.of("follow", "custom", "off").contains(mode)) {
                    issues.add(at + "的 quietHours.mode 必须为 follow、custom 或 off");
                } else if ("custom".equals(mode) && (!quietTime(q.get("start")) || !quietTime(q.get("end"))
                        || LocalTime.parse(q.getString("start")).equals(LocalTime.parse(q.getString("end"))))) {
                    issues.add(at + "的 quietHours 起止必须为不同的 HH:mm 或 HH:mm:ss 时刻");
                }
                for (String field : List.of("start", "end")) {
                    if (q.get(field) != null && !quietTime(q.get(field))) issues.add(at + "的 quietHours." + field + " 必须为 HH:mm 或 HH:mm:ss");
                }
            }
        }
        // 认不认得这个 id 不在这里判：读到不认识的 id 时照默认模板的配色出图，不至于存不进去
        Object palette = target.get("reportPalette");
        if (palette != null && (!(palette instanceof String id) || id.isBlank())) {
            issues.add(at + "的 reportPalette 必须为配色 id 或 null");
        }
        Object disabled = target.get("disabledCommands");
        if (disabled != null) {
            if (!(disabled instanceof JSONArray list)) issues.add(at + "的 disabledCommands 必须为用法名数组或 null");
            else for (Object key : list) {
                if (!(key instanceof String name) || !org.frostnova.nova.core.model.ChannelSettings.isKnownCommandKey(name)) {
                    issues.add(at + "的 disabledCommands 包含不可关闭的用法：" + key);
                    break;
                }
            }
        }
    }

    private static boolean quietTime(Object value) {
        if (!(value instanceof String text)) return false;
        try {
            LocalTime.parse(text);
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /**
     * 校验推送消息
     */
    private void checkMessages(JSONArray messages, String at, Set<String> handlers, List<String> issues) {
        if (messages == null) {
            return;
        }

        for (int i = 0; i < messages.size() && issues.size() < MAX_ISSUES; i++) {
            JSONObject message;
            try {
                message = messages.getJSONObject(i);
            } catch (Exception e) {
                issues.add(at + "的第 " + (i + 1) + " 条推送消息不是对象结构");
                continue;
            }

            String handler = message.getString("handler");
            if (handler == null || handler.isBlank()) {
                issues.add(at + "的第 " + (i + 1) + " 条推送消息缺少 handler");
                continue;
            }

            // 处理器在容器就绪后才注册完毕，集合为空时说明尚未加载完，此时不做判定以免误报
            if (!handlers.isEmpty() && !handlers.contains(handler)) {
                issues.add(at + "的处理器 " + handler + " 未注册，请检查类名是否写错或对应插件是否已加载");
            }
        }
    }
}
