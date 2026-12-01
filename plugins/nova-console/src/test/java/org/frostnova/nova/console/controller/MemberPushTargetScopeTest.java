package org.frostnova.nova.console.controller;

import org.frostnova.nova.console.ConsolePluginPermissions;
import org.frostnova.nova.core.config.ui.ConfigUiPermissions;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.ConfigUiAccess;
import org.frostnova.nova.core.config.ui.ConfigUiApiInterceptor;
import org.frostnova.nova.core.config.ui.ConfigUiConfiguredUsers;
import org.frostnova.nova.core.config.ui.ConfigUiDatasourceController;
import org.frostnova.nova.core.config.ui.ConfigUiControllerFixture;
import org.frostnova.nova.core.config.ui.ConfigUiPushTargetsController;
import org.frostnova.nova.core.config.ui.ConfigurationValidator;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.frostnova.nova.core.enums.PushTargetType;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.plugin.console.PushTargetLookup;
import org.frostnova.nova.core.service.push.NovaEventHandlerService;
import org.frostnova.nova.core.service.report.WeeklyReportDeliveryService;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 成员只能把已经挂在自己名下主播上的群、好友加为推送通道
 * <p>
 * 成员名下：主播甲（启用）与主播乙（停用）；别人名下：主播丙。机器人在 1001、1500、2002、4004 这几个群里，
 * 有 3003、5005 两位好友，不在 6006 这个群里。
 */
class MemberPushTargetScopeTest {
    private static final long A = 71001, A2 = 71002, B = 72002;
    private static final long MINE = 1001, MINE_ON_A2 = 1500, MY_FRIEND = 3003, THEIRS = 2002,
            UNUSED_GROUP = 4004, UNUSED_FRIEND = 5005, BOT_ABSENT = 6006, MISSING = 987654321;
    private static final String REFUSAL_PART = "已经在你名下主播上用着";
    private static final ConfigUiAccount ADMIN = ConfigUiAccount.local(Instant.EPOCH);
    private static final ConfigUiAccount MEMBER = member("bilibili:" + A, "bilibili:" + A2);

    @TempDir Path dir;
    private Path file;
    private NovaCoreProperties properties;
    private PushTargetLookup bot;
    private WeeklyReportDeliveryService reports;
    private MockMvc mvc;

    private static ConfigUiAccount member(String... streamers) {
        return new ConfigUiAccount("member-a", ConfigUiAccount.Role.MEMBER, ConfigUiAccount.Status.ENABLED, "成员甲",
                null, null, null, List.of(streamers), Instant.EPOCH, null, true);
    }

    private static JSONObject target(String platform, int type, Object num) {
        return JSONObject.of("platform", platform, "type", type, "num", num, "enabled", true, "messages", new JSONArray());
    }

    @BeforeEach void setup() throws Exception {
        properties = new NovaCoreProperties();
        file = dir.resolve("datasource.json");
        properties.getDatasource().setJsonPath(file.toString());
        properties.getLive().setLiveDataPath(dir.resolve("live.json").toString());
        var stoppedFriend = target("qq", 0, MY_FRIEND).fluentPut("enabled", false);
        Files.writeString(file, JSONArray.of(
                JSONObject.of("platform", "bilibili", "uid", A, "uname", "甲", "enabled", true,
                        "targets", JSONArray.of(target("qq", 1, MINE), stoppedFriend)),
                JSONObject.of("platform", "bilibili", "uid", A2, "uname", "乙", "enabled", false,
                        "targets", JSONArray.of(target("qq", 1, MINE_ON_A2), target("gone", 1, 8008))),
                JSONObject.of("platform", "bilibili", "uid", B, "uname", "丙", "enabled", true,
                        "targets", JSONArray.of(target("qq", 1, THEIRS)))).toJSONString());

        Set<Long> groups = Set.of(MINE, MINE_ON_A2, THEIRS, UNUSED_GROUP), friends = Set.of(MY_FRIEND, UNUSED_FRIEND);
        bot = mock(PushTargetLookup.class);
        when(bot.supports("qq")).thenReturn(true);
        when(bot.lookup(eq("qq"), any(), anyLong(), any())).thenAnswer(call -> {
            PushTargetType type = call.getArgument(1);
            long num = call.getArgument(2);
            boolean group = type == PushTargetType.GROUP;
            return (group ? groups : friends).contains(num) ? new PushTargetLookup.Result(true, "会话" + num, null)
                    : new PushTargetLookup.Result(false, null, group ? "机器人不在这个群" : "机器人没有这个好友");
        });

        var platforms = mock(DataSourceServiceRegistry.class);
        when(platforms.platforms()).thenReturn(List.of("bilibili"));
        var source = mock(AbstractDataSource.class);
        when(source.getAllUsers()).thenReturn(List.of());
        ConfigUiDatasourceController config = ConfigUiControllerFixture.builder(properties).dataSource(source)
                .validator(new ConfigurationValidator(mock(NovaEventHandlerService.class))).buildDatasource();
        @SuppressWarnings("unchecked") ObjectProvider<PushTargetLookup> lookups = mock(ObjectProvider.class);
        when(lookups.orderedStream()).thenAnswer(call -> Stream.of(bot));
        ReflectionTestUtils.setField(config, "targetLookups", lookups);
        reports = mock(WeeklyReportDeliveryService.class);
        when(reports.trial(anyString(), anyLong(), any())).thenReturn(JSONObject.of("code", 0));
        mvc = MockMvcBuilders.standaloneSetup(config, targetsController(source), new WeeklyReportPushController(reports))
                .addInterceptors(new ConfigUiApiInterceptor(mock(ConfigUiAuthService.class), properties, platforms,
                        ConfigUiPermissions.merge(List.of(new ConsolePluginPermissions())))).build();
    }

    private ConfigUiPushTargetsController targetsController(AbstractDataSource source) {
        return new ConfigUiPushTargetsController(List.of(), List.of(bot), source, new ConfigUiConfiguredUsers(properties));
    }

    private JSONObject loaded(ConfigUiAccount who, long uid) throws Exception {
        var response = mvc.perform(get("/config/api/datasource/users/bilibili/" + uid)
                .requestAttr(ConfigUiAccess.ACCOUNT, who)).andReturn().getResponse();
        assertEquals(200, response.getStatus(), response.getContentAsString());
        return JSONObject.parseObject(response.getContentAsString());
    }

    /** 读出这位主播的配置，照 change 改过后整份交回保存，不经页面 */
    private MockHttpServletResponse save(ConfigUiAccount who, long uid, Consumer<JSONArray> change) throws Exception {
        var loaded = loaded(who, uid);
        change.accept(loaded.getJSONObject("user").getJSONArray("targets"));
        return mvc.perform(post("/config/api/datasource/users/bilibili/" + uid).requestAttr(ConfigUiAccess.ACCOUNT, who)
                .contentType("application/json")
                .content(JSONObject.of("user", loaded.get("user"), "version", loaded.get("version")).toJSONString()))
                .andReturn().getResponse();
    }

    private MockHttpServletResponse add(ConfigUiAccount who, long uid, JSONObject target) throws Exception {
        return save(who, uid, targets -> targets.add(target));
    }

    private MockHttpServletResponse lookup(ConfigUiAccount who, String platform, String type, String num) throws Exception {
        return mvc.perform(get("/config/api/bot/targets/lookup").param("platform", platform).param("type", type)
                .param("num", num).requestAttr(ConfigUiAccess.ACCOUNT, who)).andReturn().getResponse();
    }

    private MockHttpServletResponse trial(long uid, long num) throws Exception {
        return mvc.perform(post("/config/api/weekly-report/bilibili/" + uid + "/trial").requestAttr(ConfigUiAccess.ACCOUNT, MEMBER)
                .param("pushPlatform", "qq").param("type", "1").param("num", String.valueOf(num))).andReturn().getResponse();
    }

    /** 回应的全部字段；把他自己填的号换成 #，好让不同号码的几次回应逐字段比 */
    private static Map<String, Object> shape(MockHttpServletResponse response, long typed) throws Exception {
        var body = JSONObject.parseObject(response.getContentAsString());
        if (Objects.equals(body.getLong("num"), typed)) body.put("num", "#");
        return Map.of("status", response.getStatus(), "type", String.valueOf(response.getContentType()),
                "body", JSONObject.parseObject(body.toJSONString().replace(String.valueOf(typed), "#")));
    }

    private List<Long> nums(long uid) throws Exception {
        for (Object row : JSONArray.parseArray(Files.readString(file))) {
            var user = (JSONObject) row;
            if (user.getLongValue("uid") == uid) {
                return user.getJSONArray("targets").stream().map(t -> ((JSONObject) t).getLong("num")).toList();
            }
        }
        throw new AssertionError("没有这位主播 " + uid);
    }

    @Test @DisplayName("成员把推送加到了不是自己的群上：别人主播的、谁也没挂过的、机器人不在的、不存在的号都整次拒绝，文件不变、试发仍被拒")
    void memberSavePushesToGroupNotOnOwnStreamers() throws Exception {
        String before = Files.readString(file);
        assertEquals(403, trial(A, THEIRS).getStatus(), "改前对别人的群试发就该被拒");

        var refused = add(MEMBER, A, target("qq", 1, THEIRS));
        assertEquals(400, refused.getStatus(), refused.getContentAsString());
        var body = JSONObject.parseObject(refused.getContentAsString());
        assertFalse(body.getBooleanValue("success"));
        String message = body.getString("message");
        assertTrue(message.startsWith("会话 " + THEIRS + "："), message);
        assertTrue(message.contains(REFUSAL_PART) && message.contains("联系管理员"), message);
        assertFalse(message.contains("丙") || message.contains("机器人"), message);
        assertEquals(before, Files.readString(file), "被拒的保存不能改动推送配置");
        assertEquals(403, trial(A, THEIRS).getStatus(), "被拒之后对这个群试发仍要被拒");

        var expected = shape(refused, THEIRS);
        for (var other : List.of(target("qq", 1, UNUSED_GROUP), target("qq", 0, UNUSED_FRIEND),
                target("qq", 1, BOT_ABSENT), target("qq", 1, MISSING), target("unknown-platform", 1, UNUSED_GROUP))) {
            long num = other.getLongValue("num");
            var response = add(MEMBER, A, other);
            assertEquals(expected, shape(response, num), other.toJSONString());
            assertEquals(403, trial(A, num).getStatus());
        }
        assertEquals(before, Files.readString(file));
        verifyNoInteractions(reports);
        verify(bot, never()).lookup(anyString(), any(), anyLong(), any());
    }

    @Test @DisplayName("成员用查号探出了机器人在不在某个群：在群里、不在群里、号码不存在与别人主播的群回应逐字段相同，且没有去问推送平台")
    void memberLookupRevealsWhetherBotIsInGroup() throws Exception {
        var inGroup = lookup(MEMBER, "qq", "group", String.valueOf(UNUSED_GROUP));
        var body = JSONObject.parseObject(inGroup.getContentAsString());
        assertEquals(200, inGroup.getStatus());
        assertFalse(body.getBooleanValue("found"));
        assertTrue(body.getString("message").contains(REFUSAL_PART), body.toJSONString());
        assertFalse(inGroup.getContentAsString().contains("机器人"), inGroup.getContentAsString());
        assertFalse(body.containsKey("name"), body.toJSONString());
        var expected = shape(inGroup, UNUSED_GROUP);
        assertEquals(expected, shape(lookup(MEMBER, "qq", "group", String.valueOf(BOT_ABSENT)), BOT_ABSENT));
        assertEquals(expected, shape(lookup(MEMBER, "qq", "group", String.valueOf(MISSING)), MISSING));
        assertEquals(expected, shape(lookup(MEMBER, "qq", "group", String.valueOf(THEIRS)), THEIRS));
        verify(bot, never()).lookup(anyString(), any(), anyLong(), any());

        var friend = shape(lookup(MEMBER, "qq", "friend", String.valueOf(UNUSED_FRIEND)), UNUSED_FRIEND);
        assertEquals("friend", ((JSONObject) friend.get("body")).put("type", "group"));
        assertEquals(expected, friend, "机器人的好友与群同一种回应");
        verify(bot, never()).lookup(anyString(), any(), anyLong(), any());

        // 管理员照旧：问到推送平台，回名称或机器人那边的原话
        assertEquals("会话" + UNUSED_GROUP, JSONObject.parseObject(lookup(ADMIN, "qq", "group",
                String.valueOf(UNUSED_GROUP)).getContentAsString()).getString("name"));
        assertEquals("机器人不在这个群", JSONObject.parseObject(lookup(ADMIN, "qq", "group",
                String.valueOf(BOT_ABSENT)).getContentAsString()).getString("message"));
    }

    @Test @DisplayName("成员查自己主播上已有的号被误拦：回的应与管理员查到的相同，含名称")
    void memberLookupOfOwnTargetStillAnswered() throws Exception {
        for (long num : List.of(MINE, MINE_ON_A2)) {
            var own = lookup(MEMBER, "qq", "group", String.valueOf(num));
            assertEquals(JSONObject.parseObject(lookup(ADMIN, "qq", "group", String.valueOf(num)).getContentAsString()),
                    JSONObject.parseObject(own.getContentAsString()));
            assertEquals("会话" + num, JSONObject.parseObject(own.getContentAsString()).getString("name"));
        }
        var friend = JSONObject.parseObject(lookup(MEMBER, "qq", "friend", String.valueOf(MY_FRIEND)).getContentAsString());
        assertTrue(friend.getBooleanValue("found"), "停用了的自己的好友通道也算自己的");
        verify(bot).lookup("qq", PushTargetType.GROUP, MINE, MEMBER);
        verify(bot).lookup("qq", PushTargetType.FRIEND, MY_FRIEND, MEMBER);
    }

    @Test @DisplayName("成员在名下两位主播之间互加被误拦；互加时照旧核机器人在不在群")
    void memberSharingGroupBetweenOwnStreamersWronglyRefused() throws Exception {
        var shared = add(MEMBER, A, target("qq", 1, MINE_ON_A2));
        assertEquals(200, shared.getStatus(), shared.getContentAsString());
        assertEquals(List.of(MINE, MY_FRIEND, MINE_ON_A2), nums(A));
        verify(bot).lookup("qq", PushTargetType.GROUP, MINE_ON_A2, MEMBER);

        var back = add(MEMBER, A2, target("qq", 0, MY_FRIEND));
        assertEquals(200, back.getStatus(), "停用主播、停用通道上的也算自己的：" + back.getContentAsString());
        assertEquals(List.of(MINE_ON_A2, 8008L, MY_FRIEND), nums(A2));

        // 自己的群，但机器人已经不在里面了：照旧由推送平台判，说的是机器人那边的原话
        reset(bot);
        when(bot.supports("qq")).thenReturn(true);
        when(bot.lookup(anyString(), any(), anyLong(), any())).thenReturn(new PushTargetLookup.Result(false, null, "机器人不在这个群"));
        String before = Files.readString(file);
        var gone = add(MEMBER, A2, target("qq", 1, MINE));
        assertEquals(400, gone.getStatus());
        assertEquals("会话 " + MINE + "：机器人不在这个群", JSONObject.parseObject(gone.getContentAsString()).getString("message"));
        assertEquals(before, Files.readString(file));

        // 自己的、但推送平台插件没装上：加不上，已有的照旧留着
        var unknown = add(MEMBER, A, target("gone", 1, 8008));
        assertEquals(400, unknown.getStatus());
        assertTrue(JSONObject.parseObject(unknown.getContentAsString()).getString("message").contains("推送平台"),
                unknown.getContentAsString());
        assertEquals(before, Files.readString(file));
        var kept = save(MEMBER, A2, targets -> targets.getJSONObject(0).put("enabled", false));
        assertEquals(200, kept.getStatus(), kept.getContentAsString());
        assertEquals(List.of(MINE_ON_A2, 8008L, MY_FRIEND), nums(A2));
    }

    @Test @DisplayName("成员调整、移除已有通道被误拦（通知开关、模板、@ 方式、启停、移除）")
    void memberAdjustingOrRemovingOwnChannelWronglyRefused() throws Exception {
        var adjusted = save(MEMBER, A, targets -> {
            var group = targets.getJSONObject(0);
            group.put("enabled", false);
            group.put("messages", JSONArray.of(JSONObject.of("handler", "live-on", "enabled", false,
                    "params", JSONObject.of("template", "开播啦", "atMode", "none"))));
            targets.remove(1);
        });
        assertEquals(200, adjusted.getStatus(), adjusted.getContentAsString());
        assertEquals(List.of(MINE), nums(A));
        var saved = JSONArray.parseArray(Files.readString(file)).getJSONObject(0).getJSONArray("targets").getJSONObject(0);
        assertFalse(saved.getBooleanValue("enabled"));
        assertEquals("开播啦", saved.getJSONArray("messages").getJSONObject(0).getJSONObject("params").getString("template"));
        verify(bot, never()).lookup(anyString(), any(), anyLong(), any());
    }

    @Test @DisplayName("成员借改已有通道的号码、类型、平台写法，或号码的别种写法，把不是自己的会话加了上去")
    void memberRewritesExistingChannelIntoForeignOne() throws Exception {
        String before = Files.readString(file);
        var renumbered = save(MEMBER, A, targets -> targets.getJSONObject(0).put("num", THEIRS));
        assertEquals(400, renumbered.getStatus());
        assertTrue(renumbered.getContentAsString().contains(REFUSAL_PART), renumbered.getContentAsString());
        var asFriend = save(MEMBER, A, targets -> targets.getJSONObject(0).put("type", 0));
        assertEquals(400, asFriend.getStatus(), "群换成同号的好友也是新加：" + asFriend.getContentAsString());
        assertTrue(asFriend.getContentAsString().contains(REFUSAL_PART), asFriend.getContentAsString());
        var upper = add(MEMBER, A2, target("QQ", 1, MINE));
        assertEquals(400, upper.getStatus(), upper.getContentAsString());
        assertTrue(upper.getContentAsString().contains(REFUSAL_PART), upper.getContentAsString());
        for (Object num : List.of(String.valueOf(UNUSED_GROUP), "0" + UNUSED_GROUP, " " + UNUSED_GROUP, "+" + UNUSED_GROUP,
                -UNUSED_GROUP, (double) UNUSED_GROUP, "12345678901234567890123", "4004abc")) {
            var response = add(MEMBER, A, target("qq", 1, num));
            assertFalse(JSONObject.parseObject(response.getContentAsString()).getBooleanValue("success"),
                    "号码写成 " + num + "：" + response.getContentAsString());
            assertEquals(before, Files.readString(file), "号码写成 " + num);
        }
        for (String num : List.of("0" + UNUSED_GROUP, String.valueOf(UNUSED_GROUP))) {
            var found = JSONObject.parseObject(lookup(MEMBER, "qq", "group", num).getContentAsString());
            assertFalse(found.getBooleanValue("found"), num);
            assertFalse(found.containsKey("name"), num);
        }
        assertFalse(JSONObject.parseObject(lookup(MEMBER, "qq", "friend", String.valueOf(MINE)).getContentAsString())
                .getBooleanValue("found"), "自己的群不能当成同号的好友查出来");
        assertFalse(JSONObject.parseObject(lookup(MEMBER, "QQ", "group", String.valueOf(MINE)).getContentAsString())
                .getBooleanValue("found"), "平台名换个大小写不算自己的");
        verify(bot, never()).lookup(anyString(), any(), anyLong(), any());
    }

    @Test @DisplayName("成员移除了名下唯一用着某个群的通道之后，还能把它加回来")
    void groupAddableAgainAfterMemberRemovedItsOnlyChannel() throws Exception {
        var removed = save(MEMBER, A2, targets -> targets.remove(0));
        assertEquals(200, removed.getStatus(), removed.getContentAsString());
        assertEquals(List.of(8008L), nums(A2));
        String before = Files.readString(file);
        for (long uid : List.of(A, A2)) {
            var again = add(MEMBER, uid, target("qq", 1, MINE_ON_A2));
            assertEquals(400, again.getStatus(), again.getContentAsString());
            assertTrue(again.getContentAsString().contains(REFUSAL_PART), again.getContentAsString());
        }
        assertEquals(before, Files.readString(file));
        verify(bot, never()).lookup(anyString(), any(), anyLong(), any());
    }

    @Test @DisplayName("成员以前加上的通道（哪怕是别人主播也在用的群）被当成别人的：调整不了、加不到自己另一位主播上")
    void earlierAddedChannelCountsAsOwn() throws Exception {
        // 早先放宽时成员把丙的群加到了甲上，这里由管理员写进去代替
        assertEquals(200, add(ADMIN, A, target("qq", 1, THEIRS)).getStatus());
        var adjusted = save(MEMBER, A, targets -> targets.getJSONObject(2).put("enabled", false));
        assertEquals(200, adjusted.getStatus(), adjusted.getContentAsString());
        var shared = add(MEMBER, A2, target("qq", 1, THEIRS));
        assertEquals(200, shared.getStatus(), shared.getContentAsString());
        assertEquals(List.of(MINE_ON_A2, 8008L, THEIRS), nums(A2));
        assertEquals(200, trial(A2, THEIRS).getStatus(), "已在自己主播上的通道照常能试发");
    }

    @Test @DisplayName("主播从成员名下移走后，成员还能查到、加上只因那位主播才算自己的群")
    void groupStillAddableAfterStreamerMovedOffMember() throws Exception {
        assertTrue(JSONObject.parseObject(lookup(MEMBER, "qq", "group", String.valueOf(MINE_ON_A2))
                .getContentAsString()).getBooleanValue("found"));
        // 管理员把乙从这位成员名下移走：下一次请求带上的就是改过的账号
        var narrowed = member("bilibili:" + A);
        String before = Files.readString(file);
        var refused = add(narrowed, A, target("qq", 1, MINE_ON_A2));
        assertEquals(400, refused.getStatus(), refused.getContentAsString());
        assertTrue(refused.getContentAsString().contains(REFUSAL_PART), refused.getContentAsString());
        assertEquals(before, Files.readString(file));
        assertEquals(shape(lookup(narrowed, "qq", "group", String.valueOf(MISSING)), MISSING),
                shape(lookup(narrowed, "qq", "group", String.valueOf(MINE_ON_A2)), MINE_ON_A2));
        verify(bot, times(1)).lookup(anyString(), any(), anyLong(), any());
    }

    @Test @DisplayName("管理员加通道、移除通道被新规矩误伤：谁也没挂过的群、别人主播的群照样加得上")
    void administratorStillAddsAnyGroup() throws Exception {
        for (long num : List.of(UNUSED_GROUP, THEIRS, BOT_ABSENT)) {
            var added = add(ADMIN, A, target("qq", 1, num));
            assertEquals(200, added.getStatus(), added.getContentAsString());
        }
        assertEquals(List.of(MINE, MY_FRIEND, UNUSED_GROUP, THEIRS, BOT_ABSENT), nums(A));
        var removed = save(ADMIN, A, targets -> targets.remove(0));
        assertEquals(200, removed.getStatus(), removed.getContentAsString());
        assertEquals(List.of(MY_FRIEND, UNUSED_GROUP, THEIRS, BOT_ABSENT), nums(A));
        verify(bot, never()).lookup(anyString(), any(), anyLong(), any());
    }
}
