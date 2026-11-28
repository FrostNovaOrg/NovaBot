package org.frostnova.nova.adapter.outbox;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.ConfigUiAccess;
import org.frostnova.nova.core.config.ui.ConfigUiApiInterceptor;
import org.frostnova.nova.core.config.ui.ConfigUiConfiguredUsers;
import org.frostnova.nova.core.config.ui.ConfigUiController;
import org.frostnova.nova.core.config.ui.ConfigUiPermissions;
import org.frostnova.nova.core.config.ui.ConfigUiPushTargetsController;
import org.frostnova.nova.core.config.ui.ConfigurationValidator;
import org.frostnova.nova.core.plugin.console.PushTargetLookup;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.frostnova.nova.core.service.NovaEventHandlerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** 外发会话由管理员安排：成员只看得到、查得到、加得上挂在自己名下主播上的那几个 */
class OutboxMemberScopeTest {
    private static final long A = 71001, B = 72002, C = 73003;
    private static final String ASSIGNED = "已经在你名下主播上用着";
    private static final ConfigUiAccount ADMIN = ConfigUiAccount.local(Instant.EPOCH);
    private static final ConfigUiAccount MEMBER = member("member-a", "bilibili:" + A);
    private static final ConfigUiAccount BOTH = member("member-ac", "bilibili:" + A, "bilibili:" + C);
    @TempDir Path dir;
    private Path file;
    private NovaCoreProperties properties;
    private AbstractDataSource dataSource;
    private DataSourceServiceRegistry platforms;
    private OutboxConversations conversations;
    private MockMvc mvc;
    /** 甲的两个（一个已停用）、乙的两个（一个已停用）、丙的一个、没分给任何主播的一个 */
    private long mine, mineStopped, theirs, theirsStopped, onC, unassigned;

    private static ConfigUiAccount member(String id, String... streamers) {
        return new ConfigUiAccount(id, ConfigUiAccount.Role.MEMBER, ConfigUiAccount.Status.ENABLED, "成员",
                null, null, null, List.of(streamers), Instant.EPOCH, null, true);
    }

    @BeforeEach void setup() throws Exception {
        properties = new NovaCoreProperties();
        file = dir.resolve("datasource.json");
        properties.getDatasource().setJsonPath(file.toString());
        properties.getLive().setLiveDataPath(dir.resolve("live.json").toString());
        dataSource = mock(AbstractDataSource.class);
        when(dataSource.getAllUsers()).thenReturn(List.of());
        platforms = mock(DataSourceServiceRegistry.class);
        when(platforms.platforms()).thenReturn(List.of("bilibili"));
        conversations = conversations(new OutboxDatabase(dir.resolve("outbox")));
        mine = conversations.create("甲的早班群", "甲的备注", 0, 0).id();
        mineStopped = conversations.create("甲的旧群", "", 0, 0).id();
        theirs = conversations.create("乙的私密群", "乙的备注", 5, 9).id();
        theirsStopped = conversations.create("乙的停用群", "乙停用的备注", 0, 0).id();
        onC = conversations.create("丙的群", "", 0, 0).id();
        unassigned = conversations.create("还没分出去的群", "", 0, 0).id();
        conversations.disable(mineStopped);
        conversations.disable(theirsStopped);
        Files.writeString(file, JSONArray.of(
                streamer(A, "甲", mine, mineStopped),
                streamer(B, "乙", theirs, theirsStopped),
                streamer(C, "丙", onC)).toJSONString());

        var config = controller();
        @SuppressWarnings("unchecked") ObjectProvider<PushTargetLookup> lookups = mock(ObjectProvider.class);
        when(lookups.orderedStream()).thenAnswer(call -> Stream.of(conversations));
        ReflectionTestUtils.setField(config, "targetLookups", lookups);
        mvc = MockMvcBuilders.standaloneSetup(new OutboxConversationController(conversations),
                        new ConfigUiPushTargetsController(List.of(conversations), List.of(conversations), dataSource,
                                new ConfigUiConfiguredUsers(properties)), config)
                .addInterceptors(new ConfigUiApiInterceptor(mock(ConfigUiAuthService.class), properties, platforms,
                        ConfigUiPermissions.merge(List.of(new OutboxConsolePermissions())))).build();
    }

    /** 会话目录接上「分给成员的会话」由推送配置现算的那一件 */
    private OutboxConversations conversations(OutboxDatabase database) {
        return new OutboxConversations(database, new OutboxAssignments(properties, () -> dataSource, () -> platforms));
    }

    private static JSONObject streamer(long uid, String name, long... outbox) {
        var targets = new JSONArray();
        for (long num : outbox) targets.add(target(num));
        return JSONObject.of("platform", "bilibili", "uid", uid, "uname", name, "enabled", true, "targets", targets);
    }

    private static JSONObject target(long num) {
        return JSONObject.of("platform", "outbox", "type", 1, "num", num, "enabled", true, "messages", new JSONArray());
    }

    private ConfigUiController controller() throws Exception {
        Map<Class<?>, Object> dependencies = new HashMap<>();
        dependencies.put(NovaCoreProperties.class, properties);
        dependencies.put(AbstractDataSource.class, dataSource);
        dependencies.put(DataSourceServiceRegistry.class, platforms);
        dependencies.put(ConfigurationValidator.class, new ConfigurationValidator(mock(NovaEventHandlerService.class)));
        var constructor = Arrays.stream(ConfigUiController.class.getConstructors())
                .min(Comparator.comparingInt(java.lang.reflect.Constructor::getParameterCount)).orElseThrow();
        return (ConfigUiController) constructor.newInstance(Arrays.stream(constructor.getParameterTypes())
                .map(type -> dependencies.computeIfAbsent(type, key -> mock(type))).toArray());
    }

    private JSONArray list(ConfigUiAccount who) throws Exception {
        var response = mvc.perform(get("/config/api/outbox/conversations").requestAttr(ConfigUiAccess.ACCOUNT, who))
                .andReturn().getResponse();
        assertEquals(200, response.getStatus());
        return JSONObject.parseObject(response.getContentAsString()).getJSONArray("conversations");
    }

    private static List<Long> ids(JSONArray rows) {
        return rows.stream().map(row -> ((JSONObject) row).getLong("id")).toList();
    }

    private MockHttpServletResponse lookup(ConfigUiAccount who, String num) throws Exception {
        return mvc.perform(get("/config/api/bot/targets/lookup").param("platform", "outbox").param("type", "group")
                .param("num", num).requestAttr(ConfigUiAccess.ACCOUNT, who)).andReturn().getResponse();
    }

    /** 查号回应去掉回显的号码，其余逐字段比 */
    private static JSONObject lookupBody(MockHttpServletResponse response) throws Exception {
        var body = JSONObject.parseObject(response.getContentAsString());
        body.remove("num");
        return body.fluentPut("_status", response.getStatus()).fluentPut("_type", response.getContentType());
    }

    private JSONObject loaded(ConfigUiAccount who, long uid) throws Exception {
        var response = mvc.perform(get("/config/api/datasource/users/bilibili/" + uid).requestAttr(ConfigUiAccess.ACCOUNT, who))
                .andReturn().getResponse();
        assertEquals(200, response.getStatus());
        return JSONObject.parseObject(response.getContentAsString());
    }

    private MockHttpServletResponse save(ConfigUiAccount who, long uid, JSONObject loaded) throws Exception {
        return mvc.perform(post("/config/api/datasource/users/bilibili/" + uid).requestAttr(ConfigUiAccess.ACCOUNT, who)
                .contentType("application/json")
                .content(JSONObject.of("user", loaded.get("user"), "version", loaded.get("version")).toJSONString()))
                .andReturn().getResponse();
    }

    /** 给这位主播加一个外发通道后保存 */
    private MockHttpServletResponse attach(ConfigUiAccount who, long uid, long conversation) throws Exception {
        var loaded = loaded(who, uid);
        loaded.getJSONObject("user").getJSONArray("targets").add(target(conversation));
        return save(who, uid, loaded);
    }

    private List<Long> attached(long uid) throws Exception {
        for (Object row : JSONArray.parseArray(Files.readString(file))) {
            var user = (JSONObject) row;
            if (user.getLongValue("uid") == uid) {
                return user.getJSONArray("targets").stream().map(target -> ((JSONObject) target).getLong("num")).toList();
            }
        }
        throw new AssertionError("没有这位主播 " + uid);
    }

    @Test @DisplayName("成员在会话清单里看到了别人主播的外发会话（含已停用的）")
    void memberListShowsOtherStreamersConversations() throws Exception {
        var rows = list(MEMBER);
        assertEquals(List.of(mine, mineStopped), ids(rows));
        assertFalse(rows.toJSONString().contains("乙"), rows.toJSONString());
        assertFalse(rows.toJSONString().contains("还没分出去"), rows.toJSONString());
        assertEquals(List.of(mine, mineStopped, onC), ids(list(BOTH)));
        assertEquals(List.of(mine, mineStopped, theirs, theirsStopped, onC, unassigned), ids(list(ADMIN)));
        var full = list(ADMIN).getJSONObject(2);
        assertEquals("乙的备注", full.getString("remark"));
        assertEquals(5, full.getIntValue("minIntervalSeconds"));
        assertEquals(9, full.getIntValue("dailyLimit"));
    }

    @Test @DisplayName("成员凭号码查到了别人主播的外发会话：别人的、停用的别人的、没分出去的与不存在的回应须逐字段相同")
    void memberLookupRevealsOtherStreamersConversation() throws Exception {
        assertEquals("外发会话不存在", lookupBody(lookup(ADMIN, "999")).getString("message"));
        var missing = lookupBody(lookup(MEMBER, "999"));
        assertEquals(200, missing.getIntValue("_status"));
        assertFalse(missing.getBooleanValue("found"));
        assertTrue(missing.getString("message").contains(ASSIGNED), missing.toJSONString());
        assertTrue(missing.getString("message").contains("联系管理员"), missing.toJSONString());
        for (long hidden : List.of(theirs, theirsStopped, onC, unassigned)) {
            var response = lookup(MEMBER, String.valueOf(hidden));
            assertEquals(missing, lookupBody(response), "会话 " + hidden);
            assertFalse(response.getContentAsString().contains("乙"), response.getContentAsString());
            assertFalse(response.getContentAsString().contains("停用"), response.getContentAsString());
        }
        var admin = JSONObject.parseObject(lookup(ADMIN, String.valueOf(theirs)).getContentAsString());
        assertTrue(admin.getBooleanValue("found"));
        assertEquals("乙的私密群", admin.getString("name"));
        assertEquals("外发会话已停用", JSONObject.parseObject(lookup(ADMIN, String.valueOf(theirsStopped))
                .getContentAsString()).getString("message"));
    }

    @Test @DisplayName("成员直接发保存请求，把自己主播的推送挂到了别人的外发会话上")
    void memberSaveAttachesOtherStreamersConversation() throws Exception {
        String before = Files.readString(file);
        var refused = attach(MEMBER, A, theirs);
        assertEquals(400, refused.getStatus());
        var body = JSONObject.parseObject(refused.getContentAsString());
        assertFalse(body.getBooleanValue("success"));
        assertTrue(body.getString("message").contains(ASSIGNED), body.getString("message"));
        assertTrue(body.getString("message").contains("联系管理员"), body.getString("message"));
        assertFalse(refused.getContentAsString().contains("乙"), refused.getContentAsString());
        assertEquals(before, Files.readString(file), "被拒的保存不能改动原有配置");
        for (long hidden : List.of(theirsStopped, onC, unassigned, 999L)) {
            var other = JSONObject.parseObject(attach(MEMBER, A, hidden).getContentAsString());
            assertEquals(body.getString("message").replace(String.valueOf(theirs), "#"),
                    other.getString("message").replace(String.valueOf(hidden), "#"), "会话 " + hidden);
        }
        assertEquals(before, Files.readString(file));
        assertEquals(200, attach(ADMIN, A, theirs).getStatus());
        assertEquals(List.of(mine, mineStopped, theirs), attached(A));
    }

    @Test @DisplayName("成员自己的外发会话看不到了、查不到了、调整或移除不了、加不到自己另一位主播上")
    void memberKeepsOwnConversations() throws Exception {
        var rows = list(MEMBER);
        assertEquals("甲的早班群", rows.getJSONObject(0).getString("name"));
        assertEquals("甲的备注", rows.getJSONObject(0).getString("remark"));
        assertFalse(rows.getJSONObject(1).getBooleanValue("enabled"), "管理员停用了的自己的会话仍在清单里，显示为停用");
        var found = JSONObject.parseObject(lookup(MEMBER, String.valueOf(mine)).getContentAsString());
        assertEquals(JSONObject.parseObject(lookup(ADMIN, String.valueOf(mine)).getContentAsString()), found);
        assertTrue(found.getBooleanValue("found"));
        assertEquals("甲的早班群", found.getString("name"));
        assertEquals("外发会话已停用", JSONObject.parseObject(lookup(MEMBER, String.valueOf(mineStopped))
                .getContentAsString()).getString("message"));

        var loaded = loaded(MEMBER, A);
        var targets = loaded.getJSONObject("user").getJSONArray("targets");
        targets.getJSONObject(0).put("enabled", false);
        targets.remove(1);
        var adjusted = save(MEMBER, A, loaded);
        assertEquals(200, adjusted.getStatus(), adjusted.getContentAsString());
        assertEquals(List.of(mine), attached(A));
        assertFalse(JSONArray.parseArray(Files.readString(file)).getJSONObject(0).getJSONArray("targets")
                .getJSONObject(0).getBooleanValue("enabled"));

        var shared = attach(BOTH, C, mine);
        assertEquals(200, shared.getStatus(), shared.getContentAsString());
        assertEquals(List.of(onC, mine), attached(C));
    }

    @Test @DisplayName("主播从成员名下移走后，成员仍看得到、查得到、加得上只因这位主播才分给自己的外发会话")
    void conversationStaysVisibleAfterStreamerRemovedFromMember() throws Exception {
        assertEquals(List.of(mine, mineStopped, onC), ids(list(BOTH)));
        assertTrue(JSONObject.parseObject(lookup(BOTH, String.valueOf(onC)).getContentAsString()).getBooleanValue("found"));
        // 管理员把丙从这位成员名下移走：下一次请求带上的就是改过的账号
        var narrowed = member(BOTH.id(), "bilibili:" + A);
        assertEquals(List.of(mine, mineStopped), ids(list(narrowed)));
        assertEquals(lookupBody(lookup(narrowed, "999")), lookupBody(lookup(narrowed, String.valueOf(onC))));
        String before = Files.readString(file);
        var refused = attach(narrowed, A, onC);
        assertEquals(400, refused.getStatus());
        assertTrue(refused.getContentAsString().contains(ASSIGNED), refused.getContentAsString());
        assertFalse(refused.getContentAsString().contains("丙"), refused.getContentAsString());
        assertEquals(before, Files.readString(file));
    }
}
