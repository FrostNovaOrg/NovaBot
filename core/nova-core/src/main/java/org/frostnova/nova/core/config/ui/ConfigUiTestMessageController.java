package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.model.Message;
import org.frostnova.nova.core.plugin.console.ConsolePaths;
import org.frostnova.nova.core.plugin.push.PlatformDeliveryGate;
import org.frostnova.nova.core.sender.NovaMessageSender;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 向指定的推送目标发送测试消息。 */
@Slf4j
@RestController
@RequestMapping(ConsolePaths.BASE_PATH)
@ConditionalOnProperty(name = "novabot.core.config-ui.enabled", havingValue = "true", matchIfMissing = true)
public class ConfigUiTestMessageController {
    private final NovaMessageSender messageSender;

    public ConfigUiTestMessageController(NovaMessageSender messageSender) {
        this.messageSender = messageSender;
    }

    /**
     * 发送测试消息
     * <p>
     * 配置完成后若无法当场验证，群号写错、Token 不匹配、OneBot 未启动、机器人不在群里这四类错误的
     * 表现完全一样：什么都不发生。此处直接发一条消息并把推送接口的原始响应回显出来，
     * 让使用者立刻知道通没通、卡在哪。
     * @param body 请求体，含 platform、type、num，可选 content
     * @return 发送结果与原始响应
     */
    @PostMapping("/api/test-message")
    public JSONObject testMessage(@RequestBody JSONObject body) {
        JSONObject result = new JSONObject();

        String platform = body.getString("platform");
        Integer type = body.getInteger("type");
        Long num = body.getLong("num");

        if (platform == null || platform.isBlank() || type == null || num == null) {
            result.put("success", false);
            result.put("message", "请填写完整的推送平台、类型与号码");
            return result;
        }

        // of() 对未知取值返回 UNKNOWN 而非抛异常，必须显式判断，否则会带着「未知类型」一路发下去
        PushTargetType targetType = PushTargetType.of(type);
        if (targetType == PushTargetType.UNKNOWN) {
            result.put("success", false);
            result.put("message", "推送类型必须为 " + PushTargetType.GROUP.getCode() + "（群聊）或 "
                    + PushTargetType.FRIEND.getCode() + "（私聊）");
            return result;
        }

        String content = body.getString("content");
        if (content == null || content.isBlank()) {
            content = "这是一条来自 NovaBot 的测试消息，收到即表示推送链路正常。";
        }

        // 必须走 create：它负责填充顺序号与创建时间，并处理 {next} 分条，直接 new 会漏字段
        List<Message> messages = Message.create(platform, targetType, num, content);
        if (messages.isEmpty()) {
            result.put("success", false);
            result.put("message", "消息内容为空");
            return result;
        }

        log.info("{} 向会话 {}:{}:{} 发送测试消息", ConfigUiAccess.actor(), platform, type, num);
        try {
            JSONObject raw = null;
            JSONObject failure = null;
            int sent = 0;
            int skipped = 0;

            for (Message message : messages) {
                JSONObject current = messageSender.sendNow(message);

                // 返回 null 表示这一条被**有意跳过**，不是失败：拦截器取消，
                // 或 @全体成员 因无权限、超配额被摘掉后整条为空。
                // 此时必须继续发后面的分条——{next} 会把「{at=all}」与正文拆成两条，
                // 跳过前者就中断的话，正文会一起没了（这个坑真踩过）
                if (current == null) {
                    skipped++;
                    continue;
                }

                raw = current;
                if (!Integer.valueOf(0).equals(current.getInteger("code"))) {
                    failure = current;
                    break;
                }
                sent++;
            }

            boolean ok = failure == null && sent > 0;
            result.put("success", ok);
            result.put("raw", raw);

            if (ok) {
                result.put("message", skipped == 0
                        ? "已发送，请到对应会话中确认是否收到"
                        : "已发送（有 " + skipped + " 条被跳过，多为 @全体成员 无权限或超出每日配额），请到对应会话中确认");
            } else if (failure != null && failure.getBooleanValue(PlatformDeliveryGate.BLOCKED)) {
                result.put("message", failure.getString("message"));
            } else if (failure != null) {
                result.put("message", "发送失败：" + failure.getString("message"));
                result.put("advice", "常见原因：目标号填错、机器人不在该群、机器人程序未启动、Token 不匹配。"
                        + "可到「连接」页的「机器人」卡查看连接状态");
            } else {
                result.put("message", "消息全部被跳过，未实际发出");
                result.put("advice", "可能是推送被拦截器取消，或消息只含 @全体成员 而机器人没有该权限。"
                        + "详情见日志");
            }
        } catch (Exception e) {
            log.error("发送测试消息失败", e);
            result.put("success", false);
            result.put("message", "发送失败：" + e.getMessage());
        }

        return result;
    }
}
