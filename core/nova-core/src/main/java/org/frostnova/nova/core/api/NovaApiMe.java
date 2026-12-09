package org.frostnova.nova.core.api;

import org.frostnova.nova.core.plugin.http.NovaApiCaller;
import org.frostnova.nova.core.plugin.http.NovaApiRequest;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.model.PushUser;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.service.streamer.StreamerDirectory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 自查接口 {@code GET /nova/api/v1/me}
 * <p>
 * 任何有效令牌都能调，不要求范围：拿到令牌的程序第一件事就是问「我是谁、能看见谁」，
 * 这件事不该还得先勾一项范围。列出的主播由 {@link NovaApiVisibleStreamers} 算，与按统一登录身份查账号同一段。
 */
final class NovaApiMe {
    private final Supplier<List<NovaApiStreamer>> roster;

    NovaApiMe(Supplier<List<NovaApiStreamer>> roster) {
        this.roster = roster;
    }

    /**
     * @param request   请求
     * @param account   令牌所属的账号，这个请求开头现取的那份
     * @param platforms 此刻装着的平台，与交给调用者的同一份
     */
    Object handle(NovaApiRequest request, ConfigUiAccount account, List<String> platforms) {
        NovaApiCaller caller = request.caller();
        JSONObject who = new JSONObject();
        who.put("id", caller.accountId());
        who.put("displayName", caller.displayName());
        who.put("role", caller.role().name());

        JSONObject token = new JSONObject();
        token.put("id", caller.tokenId());
        token.put("name", caller.tokenName());
        token.put("scopes", new JSONArray(caller.scopes().stream().sorted().toList()));
        token.put("expiresAt", caller.expiresAt() == null ? null : caller.expiresAt().toString());

        JSONArray streamers = NovaApiVisibleStreamers.json(NovaApiVisibleStreamers.of(account, roster.get(), platforms));

        JSONObject data = new JSONObject();
        data.put("account", who);
        data.put("token", token);
        data.put("streamers", streamers);
        return data;
    }

    /**
     * 在册主播名单：推送配置里的（含停用的）加上已载入的，与控制台主播页同一份
     * <p>
     * 名字取已载入的那份；停用的主播没有载入，名字为 null。
     * @param configured 推送配置里的名单
     * @param loaded     已载入的主播
     * @return 名单
     */
    static List<NovaApiStreamer> roster(List<StreamerDirectory.Entry> configured, Collection<PushUser> loaded) {
        Map<String, String> names = new HashMap<>();
        for (PushUser user : loaded) {
            if (user.getPlatform() != null && user.getUid() != null && user.getUname() != null
                    && !user.getUname().isBlank()) {
                names.put(user.getPlatform() + "#" + user.getUid(), user.getUname());
            }
        }
        List<NovaApiStreamer> result = new ArrayList<>();
        for (StreamerDirectory.Entry entry : StreamerDirectory.roster(configured, loaded)) {
            result.add(new NovaApiStreamer(entry.platform(), entry.uid(), names.get(entry.platform() + "#" + entry.uid())));
        }
        return result;
    }
}
