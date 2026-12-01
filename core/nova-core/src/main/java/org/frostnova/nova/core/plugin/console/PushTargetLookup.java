package org.frostnova.nova.core.plugin.console;

import org.frostnova.nova.core.enums.PushTargetType;

/** Exact bot membership lookup supplied by a push adapter. */
public interface PushTargetLookup {
    boolean supports(String platform);

    /**
     * 按完整号码查机器人在不在这个群、有没有这位好友
     * <p>
     * 成员查号或保存新加的通道时，核心先核过这个会话已经在成员名下某位主播上用着，不是的不会问到这里。
     * @param account 当前成员；管理员与未开登录时为 {@code null}
     */
    Result lookup(String platform, PushTargetType type, long num, ConfigUiAccount account);

    record Result(boolean found, String name, String message) { }
}
