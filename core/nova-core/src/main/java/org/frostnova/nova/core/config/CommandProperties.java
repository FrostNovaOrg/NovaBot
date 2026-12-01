package org.frostnova.nova.core.config;

import lombok.Getter;
import lombok.Setter;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.frostnova.nova.core.plugin.config.ConfigLevel;
import org.frostnova.nova.core.plugin.config.ConfigSummary;

import java.util.ArrayList;
import java.util.List;

/**
 * 聊天命令相关
 */
@Getter
@Setter
public class CommandProperties {
    /**
     * 超级管理员账号，跨群生效。「禁用命令」这类操作只对管理员开放；群主与群管理员天生有权限，这里填的是额外名单。
     */
    // 机器人的主人未必是每个群的管理员，因此有不依赖群角色的这一份名单。
    @ConfigLevel(ConfigLevel.Level.COMMON)
    @ConfigEffect(ConfigEffect.Effect.IMMEDIATE)
    @ConfigLabel("超级管理员")
    @ConfigSummary("每行一个账号；权限跨群生效。")
    private volatile List<Long> admins = new ArrayList<>();

    /**
     * 换上一份新名单
     * <p>
     * 存的是不可变的副本：保存设置时整份换掉，判权限的那条线程拿到的要么是旧表、要么是新表。
     * @param admins 账号表
     */
    public void setAdmins(List<Long> admins) {
        this.admins = admins == null ? List.of() : List.copyOf(admins);
    }
}
