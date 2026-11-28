package org.frostnova.nova.core.config.ui;

import org.frostnova.nova.core.config.ui.auth.ConfigUiAccount;
import org.frostnova.nova.core.enums.PushTargetType;

/** Exact bot membership lookup supplied by a push adapter. */
public interface PushTargetLookup {
    boolean supports(String platform);
    Result lookup(String platform, PushTargetType type, long num, ConfigUiAccount account);

    /**
     * 成员给自己的主播新加这个会话、保存推送配置时，先问一句能不能加
     * <p>
     * 查号对成员可以把几种查不到的情形回成同一句；保存被拒时这里可以另给一句说明原因。
     * 回非空就以这句拒绝保存那一处、不再查号；回 {@code null} 照常查号。默认不拦。
     * @param account 当前成员
     * @return 拒绝的说明，不带会话名称；可以保存时为 {@code null}
     */
    default String memberAddRefusal(String platform, PushTargetType type, long num, ConfigUiAccount account) {
        return null;
    }

    record Result(boolean found, String name, String message) { }
}
