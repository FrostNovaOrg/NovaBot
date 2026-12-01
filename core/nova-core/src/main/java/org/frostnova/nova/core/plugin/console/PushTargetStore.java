package org.frostnova.nova.core.plugin.console;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.enums.PushTargetType;

import java.util.function.Consumer;

/**
 * 推送配置文件 {@code datasource.json} 里推送通道的修改入口
 * <p>
 * 一个推送通道是某位主播的推送配置里 {@code targets} 下的一项：推到哪个平台的哪个群或好友、
 * 带着这个通道自己的设置。插件要改通道上的设置时依赖这个接口，按类型注入即可；
 * 程序里只有核心提供的那一个实现。核心里实现它的类属于内部实现，不保证兼容，插件不要直接引用。
 */
public interface PushTargetStore {
    /**
     * 改一个会话的推送通道
     * <p>
     * 指定主播时只改这位主播下的那个通道；不指定（{@code uid} 为 null）时改这个会话的全部通道，
     * 包括暂时停用的。
     * <p>
     * 什么时候落盘：改完内容有变化时，校验通过就立即整件写进 {@code datasource.json}（这一步不留备份），
     * 记下操作记录并重新加载推送配置；内容没变化时不写文件。校验不通过时抛异常，文件不动。
     * @param platform 会话所在的平台
     * @param type 群或好友
     * @param num 群号或好友号
     * @param streamerPlatform 主播所在的平台，仅在 {@code uid} 和平台均非 {@code null} 时用于筛选
     * @param uid 主播的号，为 null 时不按主播筛
     * @param change 修改方式，入参是一个通道的 JSON 对象，每个命中的通道调一次
     * @return 命中的通道数（含改后内容没变的）；为 0 时这个会话没有可改的通道
     * @throws IllegalArgumentException 改后的配置校验不通过时抛出
     * @throws IllegalStateException 读写推送配置文件失败时抛出
     */
    int change(String platform, PushTargetType type, Long num, String streamerPlatform, Long uid,
               Consumer<JSONObject> change);
}
