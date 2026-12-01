package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.frostnova.nova.core.service.push.NovaEventHandlerService;
import org.frostnova.nova.core.service.push.NovaSenderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 成员保存自己的主播时，报错里只能有他自己那一条的事
 * <p>
 * 保存时校验器会核整份文件里每一位主播的身份，超员也是数整份文件里启用了几位。
 * 管理员看到这些照旧；成员只管分给自己的主播，别人的条目在第几位、uid 是多少、
 * 整台机器启用了几位主播，都不该从他的保存报错里漏出来。
 */
@DisplayName("成员保存主播配置时的报错范围")
class MemberSaveErrorScopeTest {
    private static final ConfigUiAccount MEMBER = new ConfigUiAccount("member", ConfigUiAccount.Role.MEMBER,
            ConfigUiAccount.Status.ENABLED, "Member", null, null, null, List.of("bilibili:1"), Instant.EPOCH, null, true);
    private static final ConfigUiAccount ADMIN = ConfigUiAccount.local(Instant.EPOCH);

    @TempDir Path dir;
    private Path datasource;
    private ConfigUiDatasourceController controller;
    private MockMvc mvc;

    @BeforeEach void setUp() {
        datasource = dir.resolve("datasource.json");
        var properties = new NovaCoreProperties();
        properties.getDatasource().setJsonPath(datasource.toString());
        var senders = mock(NovaSenderService.class);
        when(senders.getSenderNames()).thenReturn(Set.of());
        var source = mock(AbstractDataSource.class);
        when(source.getAllUsers()).thenReturn(List.of());
        var handlers = mock(NovaEventHandlerService.class);
        controller = ConfigUiControllerFixture.builder(properties)
                .dataSource(source)
                .validator(new ConfigurationValidator(handlers))
                .senderService(senders)
                .handlerService(handlers)
                .buildDatasource();
        var platforms = mock(DataSourceServiceRegistry.class);
        when(platforms.platforms()).thenReturn(List.of("bilibili"));
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(new ConfigUiApiInterceptor(mock(ConfigUiAuthService.class), null, platforms)).build();
    }

    // 抓的问题：成员启用自己的主播超了上限，提示里写着整台机器这次一共启用了几位
    @Test void memberOverLimitMessageCarriesTheInstanceWideStreamerCount() throws Exception {
        var users = new JSONArray();
        users.add(user(1, false));
        for (int uid = 101; uid <= 116; uid++) users.add(user(uid, true));
        write(users);

        var member = enableOwn(MEMBER);
        assertEquals(400, member.status, member.body.toJSONString());
        String message = member.body.getString("message");
        assertTrue(message.contains("最多同时监控 16 位主播"), message);
        assertFalse(message.contains("17"), "全实例启用数不该出现: " + message);
        assertFalse(message.contains("本次提交"), message);

        var admin = enableOwn(ADMIN);
        assertEquals(400, admin.status);
        String adminMessage = admin.body.getString("message");
        assertTrue(adminMessage.contains("最多同时监控 16 位主播"), adminMessage);
        assertTrue(adminMessage.contains("本次提交 17 位"), adminMessage);
    }

    // 抓的问题：别人的条目本来就缺 uid 或重复，成员保存自己的主播时报错里点出了那几条的位置和 uid
    @Test void memberSaveErrorNamesAnotherEntrysPositionAndUid() throws Exception {
        var users = new JSONArray();
        users.add(user(1, true));
        users.add(JSONObject.of("platform", "bilibili", "enabled", true, "targets", new JSONArray()));
        users.add(user(72002, true));
        users.add(user(72002, true));
        write(users);
        byte[] before = Files.readAllBytes(datasource);

        var member = enableOwn(MEMBER);
        assertEquals(400, member.status, member.body.toJSONString());
        assertEquals("推送配置有误，已拒绝保存", member.body.getString("message"));
        List<String> issues = member.body.getList("issues", String.class);
        assertEquals(1, issues.size(), issues.toString());
        assertTrue(issues.get(0).contains("别的条目") && issues.get(0).contains("管理员"), issues.toString());
        String text = member.body.toJSONString();
        for (String leak : List.of("72002", "第 2 个", "第 3 个", "第 4 个")) assertFalse(text.contains(leak), leak + " 漏出: " + text);
        assertArrayEquals(before, Files.readAllBytes(datasource), "存不了就不能写盘");

        var admin = enableOwn(ADMIN);
        assertEquals(400, admin.status);
        assertEquals(List.of("第 2 个主播缺少 uid，或 uid 不是数字",
                "第 4 个主播（uid 72002）重复配置，同一平台下的同一 uid 只能出现一次"),
                admin.body.getList("issues", String.class), "管理员看到的逐条说明不变");
    }

    // 抓的问题（防修过头）：成员自己这一条有问题时，说明被换成了一句笼统的话，或与管理员看到的不一样
    @Test void memberOwnEntryProblemIsNoLongerExplained() throws Exception {
        write(JSONArray.of(user(1, true), user(72002, true)));
        var member = saveOwn(MEMBER, own -> own.put("wordCloudExcludeUids", List.of("abc")));
        var admin = saveOwn(ADMIN, own -> own.put("wordCloudExcludeUids", List.of("abc")));
        assertEquals(400, member.status);
        assertEquals(admin.body, member.body, "成员自己的问题照旧逐条说明");
        String issues = member.body.getJSONArray("issues").toString();
        assertTrue(issues.contains("uid 1") && issues.contains("wordCloudExcludeUids"), issues);

        // 别人的条目也坏着时：自己的那条照旧说清，别人的只说一句
        var users = JSONArray.of(user(1, true), JSONObject.of("platform", "bilibili", "targets", new JSONArray()));
        write(users);
        var both = saveOwn(MEMBER, own -> own.put("wordCloudExcludeUids", List.of("abc")));
        List<String> listed = both.body.getList("issues", String.class);
        assertTrue(listed.stream().anyMatch(item -> item.contains("别的条目") && item.contains("管理员")), listed.toString());
        assertTrue(listed.stream().anyMatch(item -> item.contains("uid 1") && item.contains("wordCloudExcludeUids")), listed.toString());
        assertFalse(listed.stream().anyMatch(item -> item.contains("第 2 个")), listed.toString());
    }

    // 抓的问题（防修过头）：成员正常保存自己的主播被误拦
    @Test void memberCannotSaveOwnStreamerWhenEverythingIsFine() throws Exception {
        write(JSONArray.of(user(1, false), user(72002, true)));
        var member = enableOwn(MEMBER);
        assertEquals(200, member.status, member.body.toJSONString());
        assertTrue(member.body.getBooleanValue("success"), member.body.toJSONString());
        assertTrue(controller.datasourceUser("bilibili", "1").getJSONObject("user").getBooleanValue("enabled"));
    }

    // 抓的问题：别人条目的 uid 被手改成非数字字符串，成员的保存报错里带出了那个原值
    @Test void memberSaveErrorCarriesRawValueFromAnotherEntry() throws Exception {
        var users = JSONArray.of(user(1, false), JSONObject.of("platform", "bilibili", "uid", "abc72005", "targets", new JSONArray()));
        write(users);
        byte[] before = Files.readAllBytes(datasource);

        var member = enableOwn(MEMBER);
        assertEquals(400, member.status, member.body.toJSONString());
        String text = member.body.toJSONString();
        for (String leak : List.of("abc72005", "For input string", "第 2 个")) assertFalse(text.contains(leak), leak + " 漏出: " + text);
        assertEquals(List.of(ConfigurationValidator.OTHER_ENTRIES), member.body.getList("issues", String.class));
        assertArrayEquals(before, Files.readAllBytes(datasource), "存不了就不能写盘");

        // 管理员看到的是指明哪一条的说明，不是异常原文
        var admin = enableOwn(ADMIN);
        assertEquals(400, admin.status, admin.body.toJSONString());
        assertEquals(List.of("第 2 个主播缺少 uid，或 uid 不是数字"), admin.body.getList("issues", String.class));
        assertFalse(admin.body.toJSONString().contains("For input string"), admin.body.toJSONString());

        // 成员自己这一条的 uid 写坏时，照「自己这一条有问题」逐条说明
        var validator = new ConfigurationValidator(mock(NovaEventHandlerService.class));
        String own = JSONArray.of(JSONObject.of("platform", "bilibili", "uid", "abc", "targets", new JSONArray())).toJSONString();
        assertEquals(List.of("第 1 个主播缺少 uid，或 uid 不是数字"), validator.validateMemberDatasource(own, Set.of(), Set.of("bilibili:abc")));
    }

    private record Reply(int status, JSONObject body) { }

    private Reply enableOwn(ConfigUiAccount account) throws Exception {
        return saveOwn(account, own -> own.put("enabled", true));
    }

    private Reply saveOwn(ConfigUiAccount account, java.util.function.Consumer<JSONObject> change) throws Exception {
        var read = controller.datasourceUser("bilibili", "1");
        var user = read.getJSONObject("user");
        change.accept(user);
        var response = mvc.perform(post("/config/api/datasource/users/bilibili/1").requestAttr(ConfigUiAccess.ACCOUNT, account)
                .contentType("application/json").content(JSONObject.of("version", read.getString("version"), "user", user).toJSONString()))
                .andReturn().getResponse();
        return new Reply(response.getStatus(), JSONObject.parseObject(response.getContentAsString(StandardCharsets.UTF_8)));
    }

    private void write(JSONArray users) throws Exception {
        Files.writeString(datasource, users.toJSONString(), StandardCharsets.UTF_8);
    }

    private static JSONObject user(long uid, boolean enabled) {
        return JSONObject.of("platform", "bilibili", "uid", uid, "enabled", enabled, "targets", new JSONArray());
    }
}
