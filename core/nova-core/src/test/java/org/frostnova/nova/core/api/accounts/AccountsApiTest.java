package org.frostnova.nova.core.api.accounts;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import jakarta.servlet.Filter;
import org.frostnova.nova.core.api.NovaApiConfiguration;
import org.frostnova.nova.core.api.NovaApiFilter;
import org.frostnova.nova.core.api.NovaApiOpenGroups;
import org.frostnova.nova.core.api.NovaApiPage;
import org.frostnova.nova.core.api.NovaApiRegistry;
import org.frostnova.nova.core.api.NovaApiStreamer;
import org.frostnova.nova.core.api.NovaApiThrottle;
import org.frostnova.nova.core.api.NovaApiTokenStore;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.ConfigUiAccess;
import org.frostnova.nova.core.config.ui.ConfigUiApiTokenController;
import org.frostnova.nova.core.config.ui.ConfigUiClosedRegistrar;
import org.frostnova.nova.core.config.ui.ConfigUiRegistrar;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAccountStore;
import org.frostnova.nova.core.config.ui.auth.oidc.OidcClient;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.plugin.http.NovaApiProvider;
import org.frostnova.nova.core.plugin.http.NovaApiRoute;
import org.frostnova.nova.core.plugin.http.NovaApiScope;
import org.frostnova.nova.core.service.state.NovaStateStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 账号接口组：按统一登录身份查账号与它看得见的主播，经底座的门（来源、令牌、范围）
 */
class AccountsApiTest {
    private static final String API = "/nova/api/v1/accounts/by-identity";

    private static final String ISSUER = "https://login.example.com/home";

    private static final String OUTSIDER = "203.0.113.9";

    @TempDir
    Path directory;

    private NovaCoreProperties properties;

    /** 账号表落盘的那一份：令牌另放一份，调接口时令牌记「上次使用」不会动到这里 */
    private NovaStateStore accountState;

    private Path accountFile;

    private ConfigUiAccountStore accounts;

    private NovaApiTokenStore tokens;

    private NovaApiRegistry registry;

    /** 在册主播：/me 与这一组读的是同一份 */
    private final List<NovaApiStreamer> roster = new ArrayList<>();

    /** 此刻装着的平台 */
    private final List<String> platforms = List.of("bilibili");

    private MockMvc mvc;

    /** 只要一项普通范围的另一组 */
    static final class ParcelApi implements NovaApiProvider {
        @Override
        public String segment() {
            return "parcel";
        }

        @Override
        public List<NovaApiScope> scopes() {
            return List.of(new NovaApiScope("parcel:read", "读取取件", "测试用"));
        }

        @Override
        public List<NovaApiRoute> routes() {
            return List.of(NovaApiRoute.get("items", "parcel:read", request -> NovaApiPage.last(List.of())));
        }
    }

    @BeforeEach
    void api() throws Exception {
        properties = new NovaCoreProperties();
        Files.createDirectories(directory.resolve("accounts"));
        Files.createDirectories(directory.resolve("tokens"));
        properties.getLive().setLiveDataPath(directory.resolve("accounts").resolve("live.json").toString());
        accountState = new NovaStateStore(properties);
        accountFile = directory.resolve("accounts").resolve("state.json");
        accounts = new ConfigUiAccountStore(accountState);

        NovaCoreProperties tokenProperties = new NovaCoreProperties();
        tokenProperties.getLive().setLiveDataPath(directory.resolve("tokens").resolve("live.json").toString());
        tokens = new NovaApiTokenStore(new NovaStateStore(tokenProperties));

        AccountsApiProvider provider = new AccountsApiProvider(() -> accounts, () -> List.copyOf(roster), () -> platforms);
        registry = new NovaApiRegistry(List.of(new ParcelApi(), provider));
        NovaApiFilter filter = new NovaApiFilter(
                new NovaApiOpenGroups(properties.getConfigUi()::getApiAnySourceGroups, registry), tokens, accounts,
                () -> true, registry, new NovaApiThrottle(), () -> platforms, () -> List.copyOf(roster));
        mvc = MockMvcBuilders.standaloneSetup().addFilters(filter).build();
    }

    // ———— 成员借这组接口查别人 ————

    // 抓的故障：访问令牌页上看不到这一组，或这项范围被标成了成员也能勾。
    @Test
    void theGroupAndItsAdminOnlyScopeShowUpForTheConsole() {
        var group = registry.groups().stream().filter(g -> g.segment().equals("accounts")).findFirst().orElseThrow();
        assertFalse(group.name().isBlank());
        assertFalse(group.description().isBlank());
        NovaApiScope scope = registry.scope(AccountsApiProvider.READ).orElseThrow();
        assertEquals("accounts:read", scope.id());
        assertTrue(scope.adminOnly());

        ResponseEntity<String> listed = new ConfigUiApiTokenController(tokens, registry, accounts, () -> true)
                .list(console(accounts.find(ConfigUiAccount.LOCAL_ID).orElseThrow()));
        JSONObject item = JSONObject.parseObject(listed.getBody()).getJSONArray("scopes").stream()
                .map(JSONObject.class::cast).filter(s -> s.getString("id").equals(AccountsApiProvider.READ))
                .findFirst().orElseThrow();
        assertTrue(item.getBooleanValue("adminOnly"));
    }

    // 抓的故障：成员签得出这项范围，拿它查别人的账号与主播；被降成成员的前管理员拿旧令牌照样查得动；
    // 管理员的令牌没勾这一项也查得动。
    @Test
    void membersCanNeitherHoldNorUseTheScope() throws Exception {
        ConfigUiAccount member = enabled("member-1", "成员甲");
        ResponseEntity<String> forged = new ConfigUiApiTokenController(tokens, registry, accounts, () -> true)
                .issue(JSONObject.of("name", "伪造", "scopes", List.of(AccountsApiProvider.READ)), console(member));
        assertEquals(403, forged.getStatusCode().value(), forged.getBody());
        assertTrue(tokens.list().isEmpty(), "成员一把也不该签出来");

        String memberToken = issue(member.id(), "parcel:read");
        assertError(lookup(memberToken, ISSUER, "member-1"), 403, "insufficient_scope");

        ConfigUiAccount admin = accounts.role(enabled("admin-1", "管理员乙").id(), ConfigUiAccount.Role.ADMIN);
        String adminToken = issue(admin.id(), AccountsApiProvider.READ, "parcel:read");
        assertEquals(200, lookup(adminToken, ISSUER, "member-1").getStatus());

        accounts.role(admin.id(), ConfigUiAccount.Role.MEMBER);
        MockHttpServletResponse demoted = lookup(adminToken, ISSUER, "member-1");
        assertError(demoted, 403, "forbidden");
        assertFalse(demoted.getContentAsString().contains("成员甲"), "被拒时不带出查的那个账号");
        assertEquals(200, perform(get("/nova/api/v1/parcel/items")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + adminToken)).getStatus(), "别的范围照常");

        String withoutScope = issue(ConfigUiAccount.LOCAL_ID, "parcel:read");
        assertError(lookup(withoutScope, ISSUER, "member-1"), 403, "insufficient_scope");
    }

    // ———— 查出来的主播与 NovaBot 别处的判法一致 ————

    // 抓的故障：这一组按自己的一套算主播，与这个账号自己的令牌调 /me 看到的对不上
    // （管理员漏了停用的、成员多出没装平台的、停用的主播丢了、名下为空时回了别人的）。
    @Test
    void streamersAreExactlyWhatTheAccountsOwnTokenSeesOnMe() throws Exception {
        roster.addAll(List.of(new NovaApiStreamer("bilibili", 100, "主播甲"),
                new NovaApiStreamer("bilibili", 200, "主播乙"),
                new NovaApiStreamer("bilibili", 300, null),
                new NovaApiStreamer("elsewhere", 500, "别处的主播")));
        ConfigUiAccount admin = accounts.role(enabled("admin-1", "管理员").id(), ConfigUiAccount.Role.ADMIN);
        ConfigUiAccount two = accounts.streamers(enabled("member-two", "成员两位").id(),
                List.of("bilibili:100", "elsewhere:500"));
        ConfigUiAccount stopped = accounts.streamers(enabled("member-stopped", "成员停用").id(), List.of("bilibili:300"));
        ConfigUiAccount empty = enabled("member-empty", "成员空");
        String reader = issue(ConfigUiAccount.LOCAL_ID, AccountsApiProvider.READ);

        Map<ConfigUiAccount, List<Long>> expected = Map.of(admin, List.of(100L, 200L, 300L, 500L),
                two, List.of(100L), stopped, List.of(300L), empty, List.of());
        for (var entry : expected.entrySet()) {
            ConfigUiAccount account = entry.getKey();
            JSONObject found = data(lookup(reader, ISSUER, account.subject()));
            JSONObject me = data(perform(get("/nova/api/v1/me")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + issue(account.id()))));

            JSONArray streamers = found.getJSONArray("streamers");
            assertEquals(text(me.getJSONArray("streamers")), text(streamers), account.displayName());
            assertEquals(entry.getValue(), streamers.stream().map(o -> ((JSONObject) o).getLong("uid")).toList(),
                    account.displayName());
            assertEquals(account.id(), found.getJSONObject("account").getString("id"));
            assertEquals(me.getJSONObject("account").getString("role"), found.getJSONObject("account").getString("role"));
        }

        JSONObject stoppedItem = data(lookup(reader, ISSUER, "member-stopped")).getJSONArray("streamers").getJSONObject(0);
        assertEquals(List.of("platform", "uid", "name"), List.copyOf(stoppedItem.keySet()), "与 /me 同一个形状，名字取不到时为 null");
        assertNull(stoppedItem.get("name"));
    }

    // 抓的故障：回包里的账号缺项，或多带出邮箱、统一登录身份、名下主播的原始配置。
    @Test
    void theAccountCarriesOnlyItsIdNameRoleAndStatus() throws Exception {
        ConfigUiAccount member = accounts.streamers(accounts.status(accounts.register(
                new OidcClient.Identity(ISSUER, "member-1", "成员甲", "member@example.com"), Instant.now()).id(),
                ConfigUiAccount.Status.ENABLED).id(), List.of("bilibili:100"));
        roster.add(new NovaApiStreamer("bilibili", 100, "主播甲"));
        MockHttpServletResponse response = lookup(issue(ConfigUiAccount.LOCAL_ID, AccountsApiProvider.READ), ISSUER, "member-1");
        JSONObject data = data(response);
        assertEquals(List.of("account", "streamers"), List.copyOf(data.keySet()));
        JSONObject account = data.getJSONObject("account");
        assertEquals(List.of("id", "displayName", "role", "status"), List.copyOf(account.keySet()));
        assertEquals(member.id(), account.getString("id"));
        assertEquals("成员甲", account.getString("displayName"));
        assertEquals("MEMBER", account.getString("role"));
        assertEquals("ENABLED", account.getString("status"));
        assertFalse(response.getContentAsString().contains("member@example.com"));
        assertFalse(response.getContentAsString().contains("bilibili:100"));
    }

    // 抓的故障：本地管理员绑了统一登录身份之后查不到，或被当成成员只回名下的主播。
    @Test
    void theLocalAdministratorIsFoundByItsBoundIdentity() throws Exception {
        roster.addAll(List.of(new NovaApiStreamer("bilibili", 100, "主播甲"), new NovaApiStreamer("bilibili", 300, null)));
        accounts.bind(new OidcClient.Identity(ISSUER, "owner", "站长", null));
        JSONObject data = data(lookup(issue(ConfigUiAccount.LOCAL_ID, AccountsApiProvider.READ), ISSUER, "owner"));
        assertEquals(ConfigUiAccount.LOCAL_ID, data.getJSONObject("account").getString("id"));
        assertEquals("ADMIN", data.getJSONObject("account").getString("role"));
        assertEquals(2, data.getJSONArray("streamers").size());
    }

    // ———— 查询顺手建了或改了账号 ————

    // 抓的故障：查询借了登录那条路（register、bind），从没登录过的身份一查就多出一个待授权账号，
    // 或已有账号的名字、邮箱、登录时刻被改写。
    @Test
    void lookingUpNeverCreatesOrRewritesAnAccount() throws Exception {
        ConfigUiAccount member = accounts.streamers(enabled("member-1", "成员甲").id(), List.of("bilibili:100"));
        accounts.loggedIn(member.id(), Instant.parse("2026-11-01T08:00:00Z"));
        String reader = issue(ConfigUiAccount.LOCAL_ID, AccountsApiProvider.READ);
        byte[] onDisk = Files.readAllBytes(accountFile);
        String inMemory = accountState.namespace(ConfigUiAccountStore.NAMESPACE).toJSONString();
        int count = accounts.list().size();

        MockHttpServletResponse unknown = lookup(reader, ISSUER, "never-signed-in");
        assertError(unknown, 404, "not_found");
        assertFalse(unknown.getContentAsString().contains("never-signed-in"), "说明里不复述请求里的身份");
        assertSameStore(onDisk, inMemory, count);

        assertEquals(200, lookup(reader, ISSUER, "member-1").getStatus());
        assertSameStore(onDisk, inMemory, count);

        assertEquals(404, lookup(reader, "https://other.example.com/", "member-1").getStatus());
        assertSameStore(onDisk, inMemory, count);
    }

    // ———— 待授权、停用的账号 ————

    // 抓的故障：待授权、已停用的账号被当成可用，照样回出名下的主播。
    @Test
    void pendingAndDisabledAccountsComeBackWithoutStreamers() throws Exception {
        roster.addAll(List.of(new NovaApiStreamer("bilibili", 100, "主播甲"), new NovaApiStreamer("bilibili", 200, "主播乙")));
        ConfigUiAccount pending = accounts.streamers(accounts.register(
                new OidcClient.Identity(ISSUER, "pending-1", "待授权成员", null), Instant.now()).id(), List.of("bilibili:100"));
        assertEquals(ConfigUiAccount.Status.PENDING, pending.status());
        ConfigUiAccount disabled = accounts.streamers(enabled("disabled-1", "停用成员").id(), List.of("bilibili:200"));
        accounts.status(disabled.id(), ConfigUiAccount.Status.DISABLED);
        ConfigUiAccount formerAdmin = accounts.role(enabled("disabled-admin", "停用管理员").id(), ConfigUiAccount.Role.ADMIN);
        accounts.status(formerAdmin.id(), ConfigUiAccount.Status.DISABLED);
        String reader = issue(ConfigUiAccount.LOCAL_ID, AccountsApiProvider.READ);

        for (String[] row : List.of(new String[]{"pending-1", "PENDING", "MEMBER"},
                new String[]{"disabled-1", "DISABLED", "MEMBER"}, new String[]{"disabled-admin", "DISABLED", "ADMIN"})) {
            JSONObject data = data(lookup(reader, ISSUER, row[0]));
            assertEquals(row[1], data.getJSONObject("account").getString("status"), row[0]);
            assertEquals(row[2], data.getJSONObject("account").getString("role"), row[0]);
            assertNotNull(data.getJSONArray("streamers"), row[0] + "：streamers 要在，是空数组");
            assertTrue(data.getJSONArray("streamers").isEmpty(), row[0]);
        }

        accounts.status(disabled.id(), ConfigUiAccount.Status.ENABLED);
        assertEquals(List.of(200L), data(lookup(reader, ISSUER, "disabled-1")).getJSONArray("streamers").stream()
                .map(o -> ((JSONObject) o).getLong("uid")).toList(), "启用回来后下一次查询就回出主播");
    }

    // ———— 身份匹配太松 ————

    // 抓的故障：查询把 issuer 的大小写、结尾斜杠，subject 前后的空格抹平了，查到了别人的账号。
    @Test
    void theIdentityMustMatchCharacterForCharacter() throws Exception {
        enabled("member-1", "成员甲");
        String reader = issue(ConfigUiAccount.LOCAL_ID, AccountsApiProvider.READ);
        assertEquals(200, lookup(reader, ISSUER, "member-1").getStatus(), "对照：原样能查到");

        for (String[] identity : List.of(new String[]{"https://LOGIN.example.com/home", "member-1"},
                new String[]{"https://login.example.com/Home", "member-1"},
                new String[]{ISSUER + "/", "member-1"},
                new String[]{ISSUER, " member-1"},
                new String[]{ISSUER, "member-1 "},
                new String[]{ISSUER, " member-1 "},
                new String[]{ISSUER, "MEMBER-1"},
                new String[]{"member-1", ISSUER})) {
            assertError(lookup(reader, identity[0], identity[1]), 404, "not_found");
        }

        // 存的那一份带结尾斜杠时，不带斜杠去查同样找不到
        enabled("member-slash", "成员乙", ISSUER + "/");
        assertEquals(200, lookup(reader, ISSUER + "/", "member-slash").getStatus());
        assertError(lookup(reader, ISSUER, "member-slash"), 404, "not_found");
    }

    // 抓的故障：缺了参数或参数是空的，被当成「找空身份」去查，甚至查到了没绑身份的本地管理员。
    @Test
    void missingOrEmptyParametersAre400() throws Exception {
        enabled("member-1", "成员甲");
        String reader = issue(ConfigUiAccount.LOCAL_ID, AccountsApiProvider.READ);
        for (MockHttpServletRequestBuilder request : List.of(get(API),
                get(API).param("subject", "member-1"),
                get(API).param("issuer", ISSUER),
                get(API).param("issuer", "").param("subject", "member-1"),
                get(API).param("issuer", ISSUER).param("subject", ""),
                get(API).param("issuer", "").param("subject", ""),
                get(API).param("issuer", "   ").param("subject", "member-1"))) {
            MockHttpServletResponse response = perform(request.header(HttpHeaders.AUTHORIZATION, "Bearer " + reader));
            assertError(response, 400, "bad_request");
            assertFalse(response.getContentAsString().contains("本地管理员"));
        }
    }

    // ———— 本机以外的来源 ————

    // 抓的故障：这一组默认就对本机以外的地址开着，或打开别的组就连带打开了它。
    @Test
    void theGroupIsLocalOnlyUntilOpenedByName() throws Exception {
        enabled("member-1", "成员甲");
        String reader = issue(ConfigUiAccount.LOCAL_ID, AccountsApiProvider.READ, "parcel:read");
        assertTrue(properties.getConfigUi().getApiAnySourceGroups().isEmpty());
        assertError(perform(byIdentity(ISSUER, "member-1").header(HttpHeaders.AUTHORIZATION, "Bearer " + reader)
                .with(request -> { request.setRemoteAddr(OUTSIDER); return request; })), 403, "source_not_allowed");

        properties.getConfigUi().setApiAnySourceGroups(List.of("parcel"));
        assertError(perform(byIdentity(ISSUER, "member-1").header(HttpHeaders.AUTHORIZATION, "Bearer " + reader)
                .with(request -> { request.setRemoteAddr(OUTSIDER); return request; })), 403, "source_not_allowed");

        properties.getConfigUi().setApiAnySourceGroups(List.of("accounts"));
        assertEquals(200, perform(byIdentity(ISSUER, "member-1").header(HttpHeaders.AUTHORIZATION, "Bearer " + reader)
                .with(request -> { request.setRemoteAddr(OUTSIDER); return request; })).getStatus());
    }

    // ———— 真实装配 ————

    // 抓的故障：只在手搭的测试里调得通，程序里装配起来这一组没登记上，或关着控制台时找不到账号表。
    @Test
    void theApplicationContextWiresTheGroupWithTheConsoleSwitchedOff() {
        NovaCoreProperties wired = new NovaCoreProperties();
        wired.getLive().setLiveDataPath(directory.resolve("wired-live.json").toString());
        wired.getConfigUi().setEnabled(false);
        NovaStateStore state = new NovaStateStore(wired);
        ConfigUiAccountStore store = new ConfigUiAccountStore(state);
        store.status(store.register(new OidcClient.Identity(ISSUER, "member-1", "成员甲", null), Instant.now()).id(),
                ConfigUiAccount.Status.ENABLED);

        new ApplicationContextRunner()
                .withPropertyValues("novabot.core.config-ui.enabled=false")
                .withBean(NovaCoreProperties.class, () -> wired)
                .withBean(NovaStateStore.class, () -> state)
                .withUserConfiguration(NovaApiConfiguration.class, ConfigUiRegistrar.class, ConfigUiClosedRegistrar.class,
                        AccountsApiProvider.class)
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertTrue(context.getBean(NovaApiRegistry.class).segments().contains("accounts"));
                    String token = context.getBean(NovaApiTokenStore.class)
                            .issue(ConfigUiAccount.LOCAL_ID, "查账号", List.of(AccountsApiProvider.READ), null).plaintext();
                    FilterRegistrationBean<?> api = context.getBean("novaApiFilterRegistration", FilterRegistrationBean.class);
                    MockMvc wiredMvc = MockMvcBuilders.standaloneSetup()
                            .addFilter((Filter) api.getFilter(), "/nova/api", "/nova/api/*").build();
                    MockHttpServletResponse response = wiredMvc.perform(byIdentity(ISSUER, "member-1")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).andReturn().getResponse();
                    assertEquals(200, response.getStatus(), response.getContentAsString());
                    assertEquals("成员甲", data(response).getJSONObject("account").getString("displayName"));
                    assertEquals(404, wiredMvc.perform(byIdentity(ISSUER, "member-2")
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)).andReturn().getResponse().getStatus());
                });
    }

    private void assertSameStore(byte[] onDisk, String inMemory, int count) throws Exception {
        assertArrayEquals(onDisk, Files.readAllBytes(accountFile), "账号表落盘的那一份不该有一个字节变化");
        assertEquals(inMemory, accountState.namespace(ConfigUiAccountStore.NAMESPACE).toJSONString());
        assertEquals(count, accounts.list().size());
    }

    private ConfigUiAccount enabled(String subject, String name) {
        return enabled(subject, name, ISSUER);
    }

    private ConfigUiAccount enabled(String subject, String name, String issuer) {
        var account = accounts.register(new OidcClient.Identity(issuer, subject, name, null), Instant.now());
        return accounts.status(account.id(), ConfigUiAccount.Status.ENABLED);
    }

    private String issue(String accountId, String... scopes) {
        return tokens.issue(accountId, "登录对接", List.of(scopes), null).plaintext();
    }

    private static MockHttpServletRequestBuilder byIdentity(String issuer, String subject) {
        return get(API).param("issuer", issuer).param("subject", subject);
    }

    private MockHttpServletResponse lookup(String token, String issuer, String subject) throws Exception {
        return perform(byIdentity(issuer, subject).header(HttpHeaders.AUTHORIZATION, "Bearer " + token));
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder builder) throws Exception {
        return mvc.perform(builder).andReturn().getResponse();
    }

    private static MockHttpServletRequest console(ConfigUiAccount account) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute(ConfigUiAccess.ACCOUNT, account);
        return request;
    }

    private static String text(JSONArray array) {
        return JSON.toJSONString(array, JSONWriter.Feature.WriteNulls);
    }

    private static JSONObject data(MockHttpServletResponse response) throws Exception {
        JSONObject json = JSONObject.parseObject(response.getContentAsString());
        assertEquals(200, response.getStatus(), response.getContentAsString());
        assertEquals(true, json.get("ok"), response.getContentAsString());
        return json.getJSONObject("data");
    }

    private static void assertError(MockHttpServletResponse response, int status, String code) throws Exception {
        assertEquals(status, response.getStatus(), response.getContentAsString());
        JSONObject json = JSONObject.parseObject(response.getContentAsString());
        assertEquals(false, json.get("ok"), response.getContentAsString());
        assertEquals(code, json.getJSONObject("error").getString("code"), response.getContentAsString());
        assertFalse(json.getJSONObject("error").getString("message").isBlank());
    }
}
