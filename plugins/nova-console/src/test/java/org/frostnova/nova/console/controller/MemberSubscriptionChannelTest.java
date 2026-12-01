package org.frostnova.nova.console.controller;

import org.frostnova.nova.console.ConsolePluginPermissions;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.command.CommandDispatcher;
import org.frostnova.nova.core.command.CommandSettingsService;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.*;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.frostnova.nova.core.sender.PushGate;
import org.frostnova.nova.core.service.live.LiveSessionArchive;
import org.frostnova.nova.core.service.state.AtSubscriptionService;
import org.frostnova.nova.core.service.state.NovaStateStore;
import org.frostnova.nova.core.service.state.RevenueVisibilityService;
import org.frostnova.nova.core.service.state.SessionQuietHoursService;
import org.frostnova.nova.core.service.streamer.StreamerNames;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 成员的「@我」订阅名单只涉及自己主播现在配着的通道
 * <p>
 * 名单按「群 + 主播 + 类型」存，通道移除后名单不跟着删。只按主播核的话，成员拿自己主播的 uid
 * 配上任意群号，就能看到、清掉不是这位主播通道的群里的名单。
 * <p>
 * 场面：成员名下有甲、乙两位主播，丙是别人的。甲配着群 {@link #OWN} 与停用着的群 {@link #PAUSED}，
 * 乙配着群 {@link #SECOND}，丙配着群 {@link #OTHERS}。名单另有甲在丙的群、在乱填的群、
 * 在已经移除的旧通道里各一份，乙在甲的群里一份。名单与推送配置都是真的，落在临时目录。
 */
@DisplayName("成员的订阅名单只涉及自己主播现有的通道")
class MemberSubscriptionChannelTest {
    private static final String QQ = "qq-onebot";
    private static final long A = 61001, A2 = 61002, C = 62001;
    private static final long OWN = 7101001, PAUSED = 7101002, SECOND = 7101003, OTHERS = 7102001, RANDOM = 7109999, REMOVED = 7101009;
    private static final ConfigUiAccount MEMBER = new ConfigUiAccount("member", ConfigUiAccount.Role.MEMBER,
            ConfigUiAccount.Status.ENABLED, "Member", null, null, null, List.of("bilibili:" + A, "bilibili:" + A2), Instant.EPOCH, null, true);
    private static final ConfigUiAccount ADMIN = ConfigUiAccount.local(Instant.EPOCH);

    @TempDir Path dir;
    private Path datasource;
    private AtSubscriptionService subscriptions;
    private MockMvc mvc;

    @BeforeEach void setUp() throws Exception {
        var properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(dir.resolve("live.json").toString());
        datasource = dir.resolve("datasource.json");
        properties.getDatasource().setJsonPath(datasource.toString());
        writeChannels(true);

        var state = new NovaStateStore(properties);
        subscriptions = new AtSubscriptionService(state);
        subscriptions.subscribe(QQ, OWN, A, "live", 9300001L);
        subscriptions.subscribe(QQ, OWN, A, "live", 9300002L);
        subscriptions.subscribe(QQ, PAUSED, A, "dynamic", 9300003L);
        subscriptions.subscribe(QQ, OTHERS, A, "live", 9300004L);
        subscriptions.subscribe(QQ, RANDOM, A, "live", 9300005L);
        subscriptions.subscribe(QQ, REMOVED, A, "live", 9300006L);
        subscriptions.subscribe(QQ, OWN, A2, "live", 9300007L);
        subscriptions.subscribe(QQ, OTHERS, C, "live", 9300008L);

        var source = mock(AbstractDataSource.class);
        when(source.getAllUsers()).thenReturn(List.of());
        var quiet = new SessionQuietHoursService(state);
        var runtime = new RuntimeStateController(mock(CommandDispatcher.class), new CommandSettingsService(state),
                subscriptions, state, source, new RevenueVisibilityService(state),
                new StreamerNames(new LiveSessionArchive(properties)), quiet, new PushGate(properties, quiet));
        ReflectionTestUtils.setField(runtime, "configured", new ConfigUiConfiguredUsers(properties));
        var platforms = mock(DataSourceServiceRegistry.class);
        when(platforms.platforms()).thenReturn(List.of("bilibili"));
        var advice = new ConfigUiMemberBodyAdvice(platforms, ConfigUiPermissions.merge(List.of(new ConsolePluginPermissions())));
        if (Arrays.stream(ConfigUiMemberBodyAdvice.class.getDeclaredFields()).anyMatch(field -> field.getName().equals("configured")))
            ReflectionTestUtils.setField(advice, "configured", new ConfigUiConfiguredUsers(properties));
        mvc = MockMvcBuilders.standaloneSetup(runtime)
                .addInterceptors(new ConfigUiApiInterceptor(mock(ConfigUiAuthService.class), properties, platforms,
                        ConfigUiPermissions.merge(List.of(new ConsolePluginPermissions()))))
                .setControllerAdvice(advice).build();
    }

    // 抓的问题：成员拿自己主播的 uid 配上不是这位主播通道的群号，清掉了那个群里的名单，还回了移除几人
    @Test void memberClearsListInAGroupThatIsNotTheStreamersChannel() throws Exception {
        var before = snapshot();
        var notYours = clear(MEMBER, OTHERS, C, null);
        assertEquals(404, notYours.getStatus());

        // 群号乱填、别人主播的群、已经移除的旧通道、名下另一位主播的群：与「这位主播不是你的」逐字段相同
        for (long[] attempt : List.of(new long[]{RANDOM, A}, new long[]{OTHERS, A}, new long[]{REMOVED, A}, new long[]{OWN, A2})) {
            for (Long user : Arrays.asList(null, 9300005L)) {
                var response = clear(MEMBER, attempt[0], attempt[1], user);
                String what = "群 " + attempt[0] + " 主播 " + attempt[1] + " 用户 " + user;
                assertEquals(notYours.getStatus(), response.getStatus(), what);
                assertEquals(notYours.getContentType(), response.getContentType(), what);
                assertEquals(body(notYours), body(response), what);
                assertFalse(body(response).toJSONString().contains("移除"), what);
            }
        }
        assertEquals(before, snapshot(), "名单一份也不能少");
    }

    // 抓的问题：通道移除以后，成员仍看得到那个群的群号和里面订阅了的群友号码
    @Test void memberSeesListsInGroupsThatAreNoLongerTheStreamersChannel() throws Exception {
        var member = state(MEMBER);
        assertEquals(List.of(OWN + ":" + A, PAUSED + ":" + A), keys(member));
        String text = member.toJSONString();
        for (long hidden : List.of(OTHERS, RANDOM, REMOVED, 9300004L, 9300005L, 9300006L, 9300007L, 9300008L))
            assertFalse(text.contains(String.valueOf(hidden)), hidden + " 不该出现: " + text);

        // 通道移除：名单还在，只是看不到了；加回来就又看得到
        writeChannels(false);
        assertEquals(List.of(PAUSED + ":" + A), keys(state(MEMBER)));
        assertFalse(state(MEMBER).toJSONString().contains("9300001"));
        writeChannels(true);
        assertEquals(List.of(OWN + ":" + A, PAUSED + ":" + A), keys(state(MEMBER)));
        var restored = state(MEMBER).getJSONArray("subscriptions").getJSONObject(0);
        assertEquals(List.of(9300001L, 9300002L), restored.getList("users", Long.class).stream().sorted().toList());
    }

    // 抓的问题（防修过头）：成员清理自己主播在自己通道上的名单被误拦，包括暂时停用的通道
    @Test void memberCannotClearOwnStreamersListInOwnChannel() throws Exception {
        var removedOne = clear(MEMBER, OWN, A, 9300001L);
        assertEquals(200, removedOne.getStatus());
        assertEquals(JSONObject.of("success", true, "message", "已移除 9300001"), body(removedOne));
        var cleared = clear(MEMBER, OWN, A, null);
        assertEquals(200, cleared.getStatus());
        assertEquals(JSONObject.of("success", true, "message", "已清空名单，移除 1 人"), body(cleared));
        assertEquals(JSONObject.of("success", true, "message", "已清空名单，移除 1 人"), body(clear(MEMBER, PAUSED, A, null)));
        assertTrue(subscriptions.list(QQ, OWN, A, "live").isEmpty());
        assertTrue(subscriptions.list(QQ, PAUSED, A, "dynamic").isEmpty());
        assertEquals(List.of(9300007L), subscriptions.list(QQ, OWN, A2, "live"), "同群乙的名单不受牵连");
    }

    // 抓的问题：管理员读不全名单，或清不了已不是任何通道的群里的旧名单
    @Test void adminLosesListsOutsideConfiguredChannels() throws Exception {
        assertEquals(7, state(ADMIN).getJSONArray("subscriptions").size());
        assertEquals(JSONObject.of("success", true, "message", "已清空名单，移除 1 人"), body(clear(ADMIN, REMOVED, A, null)));
        assertEquals(JSONObject.of("success", true, "message", "已移除 9300005"), body(clear(ADMIN, RANDOM, A, 9300005L)));
        assertEquals(JSONObject.of("success", true, "message", "已清空名单，移除 1 人"), body(clear(ADMIN, OTHERS, C, null)));
        assertEquals(4, state(ADMIN).getJSONArray("subscriptions").size());
    }

    // 抓的问题：配置文件里排在前面的别人条目被手改坏了，成员看得见自己通道上的名单，却清不了
    @Test void memberCannotClearOwnListBecauseAnotherEntryIsBroken() throws Exception {
        var users = JSONArray.parseArray(Files.readString(datasource));
        users.add(0, "oops");
        users.add(1, JSONObject.of("platform", "bilibili", "uid", "abc72005", "targets", JSONArray.of(target(OWN, true))));
        users.add(2, JSONObject.of("platform", "bilibili", "uid", 72006, "targets", JSONArray.of("bad-target")));
        Files.writeString(datasource, users.toJSONString(), StandardCharsets.UTF_8);

        assertEquals(List.of(OWN + ":" + A, PAUSED + ":" + A), keys(state(MEMBER)), "读名单逐条跳过坏条目");
        var cleared = clear(MEMBER, OWN, A, null);
        assertEquals(200, cleared.getStatus(), body(cleared).toJSONString());
        assertEquals(JSONObject.of("success", true, "message", "已清空名单，移除 2 人"), body(cleared));
        assertTrue(subscriptions.list(QQ, OWN, A, "live").isEmpty());

        // 坏条目不能顺带放行：不是这位主播通道的群照旧拒绝，名单不变
        assertEquals(404, clear(MEMBER, OTHERS, A, null).getStatus());
        assertEquals(List.of(9300004L), subscriptions.list(QQ, OTHERS, A, "live"));
    }

    /** ownPresent 为假时，甲的群 OWN 从推送配置里拿掉 */
    private void writeChannels(boolean ownPresent) throws Exception {
        var ownTargets = new JSONArray();
        if (ownPresent) ownTargets.add(target(OWN, true));
        ownTargets.add(target(PAUSED, false));
        var users = JSONArray.of(
                JSONObject.of("platform", "bilibili", "uid", A, "enabled", true, "targets", ownTargets),
                JSONObject.of("platform", "bilibili", "uid", A2, "enabled", true, "targets", JSONArray.of(target(SECOND, true))),
                JSONObject.of("platform", "bilibili", "uid", C, "enabled", true, "targets", JSONArray.of(target(OTHERS, true))));
        Files.writeString(datasource, users.toJSONString(), StandardCharsets.UTF_8);
    }

    private static JSONObject target(long num, boolean enabled) {
        return JSONObject.of("platform", QQ, "type", 1, "num", num, "enabled", enabled);
    }

    private MockHttpServletResponse clear(ConfigUiAccount account, long num, long streamer, Long user) throws Exception {
        var body = JSONObject.of("platform", QQ, "num", num, "streamerUid", streamer, "type", streamer == A && num == PAUSED ? "dynamic" : "live");
        if (user != null) body.put("userUid", user);
        return mvc.perform(post("/config/api/state/subscription").requestAttr(ConfigUiAccess.ACCOUNT, account)
                .contentType("application/json").content(body.toJSONString())).andReturn().getResponse();
    }

    private JSONObject state(ConfigUiAccount account) throws Exception {
        var response = mvc.perform(get("/config/api/state").requestAttr(ConfigUiAccess.ACCOUNT, account)).andReturn().getResponse();
        assertEquals(200, response.getStatus());
        return body(response);
    }

    private static List<String> keys(JSONObject state) {
        var keys = new ArrayList<String>();
        for (Object item : state.getJSONArray("subscriptions")) {
            var json = (JSONObject) item;
            keys.add(json.getLongValue("num") + ":" + json.getLongValue("streamerUid"));
        }
        return keys;
    }

    private List<String> snapshot() {
        return subscriptions.all().stream().map(item -> item.platform() + ":" + item.num() + ":" + item.streamerUid()
                + ":" + item.type() + "=" + item.users().stream().sorted().toList()).toList();
    }

    private static JSONObject body(MockHttpServletResponse response) throws Exception {
        return JSONObject.parseObject(response.getContentAsString(StandardCharsets.UTF_8));
    }
}
