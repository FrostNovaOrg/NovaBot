package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.ui.auth.ConfigUiStreamerId;
import org.frostnova.nova.core.enums.PushTargetType;

import java.util.HashSet;
import java.util.Set;

/**
 * 成员自己的推送通道
 * <p>
 * 成员只能把已经挂在自己名下主播上的群、好友或外发会话加为推送通道，要加新的由管理员加。
 * 「自己的」完全由推送配置推出来：这位成员名下任意一位主播已保存的推送通道里有这个
 * （推送平台、类型、号码），停用的主播、停用的通道也算。所有推送平台一个判法，由核心在问推送平台之前判；
 * 不是自己的，保存与查号都回同一句 {@link #REFUSAL}，分不出机器人在不在那个群、那个号是谁的、存不存在。
 * <p>
 * 每次请求现算、不缓存：主播从成员名下移走、通道被删掉之后的下一次请求就不再算数。
 * 主播是不是成员名下的照 {@link ConfigUiAccess#visible(String, Long)} 判，与成员读推送配置时同一个判法。
 */
final class ConfigUiMemberTargets {
    static final String REFUSAL = "只能添加已经在你名下主播上用着的群、好友或外发会话。要加新的，请联系管理员。";

    private final Set<String> keys;

    private ConfigUiMemberTargets(Set<String> keys) { this.keys = keys; }

    /**
     * @param users 推送配置 datasource.json 原样读出的主播列表
     * @return 当前这位成员名下主播已保存的推送通道
     */
    static ConfigUiMemberTargets of(JSONArray users) {
        Set<String> keys = new HashSet<>();
        for (Object row : users == null ? new JSONArray() : users) {
            if (!(row instanceof JSONObject user)) continue;
            try {
                if (!ConfigUiAccess.visible(user.getString("platform"), ConfigUiStreamerId.positiveDecimal(user.get("uid")))) {
                    continue;
                }
                JSONArray targets = user.getJSONArray("targets");
                if (targets == null) continue;
                for (Object entry : targets) {
                    if (entry instanceof JSONObject target) add(keys, target);
                }
            } catch (RuntimeException malformed) {
                // 认不出的一位主播不算任何人的，也不挡别的主播
            }
        }
        return new ConfigUiMemberTargets(keys);
    }

    private static void add(Set<String> keys, JSONObject target) {
        try {
            String platform = target.getString("platform");
            Integer code = target.getInteger("type");
            Long num = target.getLong("num");
            PushTargetType type = code == null ? null : PushTargetType.of(code);
            if (platform == null || platform.isBlank() || num == null || num <= 0
                    || type == null || type == PushTargetType.UNKNOWN) return;
            keys.add(key(platform, type, num));
        } catch (RuntimeException malformed) {
            // 认不出的一条通道不算数
        }
    }

    /** 推送平台照原样比，不改大小写、不去空格 */
    boolean contains(String platform, PushTargetType type, long num) {
        return platform != null && type != null && keys.contains(key(platform, type, num));
    }

    private static String key(String platform, PushTargetType type, long num) {
        return type.getCode() + "|" + num + "|" + platform;
    }
}
