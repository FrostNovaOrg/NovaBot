package org.frostnova.nova.core.api.accounts;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.api.NovaApiConfiguration;
import org.frostnova.nova.core.api.NovaApiStreamer;
import org.frostnova.nova.core.api.NovaApiVisibleStreamers;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAccountStore;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.plugin.http.NovaApiException;
import org.frostnova.nova.core.plugin.http.NovaApiProvider;
import org.frostnova.nova.core.plugin.http.NovaApiRequest;
import org.frostnova.nova.core.plugin.http.NovaApiRoute;
import org.frostnova.nova.core.plugin.http.NovaApiScope;
import org.frostnova.nova.core.service.state.NovaStateStore;
import org.frostnova.nova.core.service.streamer.StreamerDirectory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * 账号接口组 {@code /nova/api/v1/accounts/}：按统一登录身份查 NovaBot 里的账号与它看得见的主播
 *
 * <h2>给谁用</h2>
 * 同一台机器上另一个也接了统一登录的程序：用户在那边登录后，程序手里只有统一登录给的身份
 * （issuer 与 subject），不知道这个人在 NovaBot 里是哪个账号、能看哪几位主播。
 *
 * <h2>口径</h2>
 * <ul>
 *   <li>范围 {@value #READ} 仅管理员：能查任何一个账号，是整个实例层面的事。</li>
 *   <li>只读：按身份找账号用 {@link ConfigUiAccountStore#findByIdentity}，查不到回 404，
 *       不走登录那条会新建、改写账号的路。</li>
 *   <li>身份逐字比较，与登录时认人的口径一样，不归一大小写、结尾斜杠与前后空白。</li>
 *   <li>主播与这个账号自己的令牌调 {@code /me} 看到的同一段判法（{@link NovaApiVisibleStreamers}）；
 *       账号不是启用的（待授权、已停用）时主播为空表。</li>
 * </ul>
 * 回包里的说明都是写死的话，不复述请求里的身份。
 */
@Component
public class AccountsApiProvider implements NovaApiProvider {
    /** 范围标识 */
    static final String READ = "accounts:read";

    private final Supplier<ConfigUiAccountStore> accounts;

    private final Supplier<List<NovaApiStreamer>> roster;

    private final Supplier<List<String>> platforms;

    /**
     * 依赖都在请求到来时现取：这一组要在接口面装配时就登记，那时账号表、主播名单还不必建好。
     * 账号表在控制台开着时与控制台共用同一个对象；关着时另起一个读同一份运行状态的，与接口面的门一样。
     */
    @Autowired
    public AccountsApiProvider(ObjectProvider<ConfigUiAccountStore> accounts, ObjectProvider<NovaStateStore> state,
                               ObjectProvider<DataSourceServiceRegistry> platforms,
                               ObjectProvider<StreamerDirectory> directory,
                               ObjectProvider<AbstractDataSource> dataSource) {
        this(once(() -> accounts.getIfAvailable(() -> new ConfigUiAccountStore(state.getObject()))),
                NovaApiConfiguration.roster(directory, dataSource), NovaApiConfiguration.installedPlatforms(platforms));
    }

    AccountsApiProvider(Supplier<ConfigUiAccountStore> accounts, Supplier<List<NovaApiStreamer>> roster,
                        Supplier<List<String>> platforms) {
        this.accounts = accounts;
        this.roster = roster;
        this.platforms = platforms;
    }

    @Override
    public String segment() {
        return "accounts";
    }

    @Override
    public String name() {
        return "账号";
    }

    @Override
    public String description() {
        return "接了同一套统一登录的程序，凭登录得到的身份查 NovaBot 里对应的账号与它看得见的主播用";
    }

    @Override
    public List<NovaApiScope> scopes() {
        return List.of(NovaApiScope.adminOnly(READ, "查账号与可见主播",
                "凭统一登录身份查出任何一个账号的名字、角色、状态，以及它此刻看得见的主播"));
    }

    @Override
    public List<NovaApiRoute> routes() {
        return List.of(NovaApiRoute.get("by-identity", READ, this::byIdentity));
    }

    private Object byIdentity(NovaApiRequest request) {
        String issuer = required(request.query("issuer"), "issuer 缺了或是空的：应为统一登录的签发方，与登录时拿到的原样一致");
        String subject = required(request.query("subject"), "subject 缺了或是空的：应为签发方给这个人的标识，与登录时拿到的原样一致");
        ConfigUiAccount account = accounts.get().findByIdentity(issuer, subject)
                .orElseThrow(() -> NovaApiException.notFound("没有用这个统一登录身份登录过的账号"));

        List<NovaApiStreamer> visible = account.status() == ConfigUiAccount.Status.ENABLED
                ? NovaApiVisibleStreamers.of(account, roster.get(), platforms.get())
                : List.of();

        JSONObject who = new JSONObject();
        who.put("id", account.id());
        who.put("displayName", account.displayName());
        who.put("role", account.role().name());
        who.put("status", account.status().name());
        JSONObject data = new JSONObject();
        data.put("account", who);
        data.put("streamers", NovaApiVisibleStreamers.json(visible));
        return data;
    }

    private static String required(String value, String refusal) {
        if (value == null || value.isBlank()) {
            throw NovaApiException.badRequest(refusal);
        }
        return value;
    }

    /** 头一次用到时取，之后一直用那一个 */
    private static <T> Supplier<T> once(Supplier<T> source) {
        AtomicReference<T> held = new AtomicReference<>();
        return () -> {
            T value = held.get();
            if (value == null) {
                held.compareAndSet(null, source.get());
                value = held.get();
            }
            return value;
        };
    }
}
