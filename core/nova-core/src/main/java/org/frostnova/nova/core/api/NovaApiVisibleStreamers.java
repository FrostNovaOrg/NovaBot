package org.frostnova.nova.core.api;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.ui.auth.ConfigUiStreamerId;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.plugin.http.NovaApiCaller;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * 一个账号此刻看得见哪几位主播
 * <p>
 * 自查接口 {@code /me} 与按统一登录身份查账号的 {@code accounts/by-identity} 都调这里，判法只此一段：
 * <ul>
 *   <li>管理员：在册名单里的全部，含停用的；</li>
 *   <li>成员：名下的，并且所在平台此刻装着（{@link ConfigUiStreamerId#owns}，与控制台给成员过滤主播是同一段）。</li>
 * </ul>
 * 交给插件的 {@link NovaApiCaller#canSee} 是同一条规则：插件面只许引用开放的核心类型，那边就地写着同一个式子。
 * 账号此刻能不能用不在这里判：{@code /me} 的令牌底座已核过账号启用，按身份查的那一组自己先看账号状态。
 */
public final class NovaApiVisibleStreamers {
    private NovaApiVisibleStreamers() {
    }

    /**
     * 某平台某主播对这个账号是否可见
     * @param account   账号
     * @param platform  直播平台
     * @param uid       主播 uid
     * @param platforms 此刻装着的平台
     * @return 可见时为 true
     */
    public static boolean canSee(ConfigUiAccount account, String platform, long uid, Collection<String> platforms) {
        return account.role() == ConfigUiAccount.Role.ADMIN || ConfigUiStreamerId.owns(account, platform, uid, platforms);
    }

    /**
     * 在册名单里这个账号看得见的那几位，顺序照名单
     * @param account   账号
     * @param roster    在册主播名单（含停用的）
     * @param platforms 此刻装着的平台
     * @return 看得见的主播
     */
    public static List<NovaApiStreamer> of(ConfigUiAccount account, List<NovaApiStreamer> roster,
                                           Collection<String> platforms) {
        List<NovaApiStreamer> visible = new ArrayList<>();
        for (NovaApiStreamer streamer : roster) {
            if (canSee(account, streamer.platform(), streamer.uid(), platforms)) {
                visible.add(streamer);
            }
        }
        return visible;
    }

    /**
     * 回包里的主播清单：每位 {@code {platform, uid, name}}，名字取不到时为 null
     * @param streamers 主播
     * @return 清单
     */
    public static JSONArray json(List<NovaApiStreamer> streamers) {
        JSONArray items = new JSONArray();
        for (NovaApiStreamer streamer : streamers) {
            JSONObject item = new JSONObject();
            item.put("platform", streamer.platform());
            item.put("uid", streamer.uid());
            item.put("name", streamer.name());
            items.add(item);
        }
        return items;
    }
}
