package org.frostnova.nova.core.config.ui;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider;
import org.frostnova.nova.core.plugin.console.ConfigUiOperationProvider.Operation;
import org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider;
import org.frostnova.nova.core.plugin.console.ConfigUiPermissionProvider.Permission;
import org.frostnova.nova.core.plugin.console.Subject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 第三方插件申报的操作：旧写法只记动作，加了 withTarget() 的与核心条目同样记下对象 */
class ConfigUiOperationProviderTest {
    private static final String BODY = """
            {"platform":"bilibili","uid":123,"type":1,"num":456,"command":"问","className":"org.example.LiveHandler",
             "targets":[{"platform":"qq-onebot","type":1,"num":457}]}""";
    @TempDir Path directory;

    @RestController static class Endpoints {
        @PostMapping({"/config/api/sample/{platform}/{uid}/send", "/config/api/datasource/users/{platform}/{uid}",
                "/config/api/sample/subscription"})
        JSONObject handle(@RequestBody(required = false) JSONObject body) {
            return JSONObject.of("success", true);
        }
    }

    private MockMvc mvc(List<Operation> operations, ConfigUiPermissions permissions) {
        var properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(directory.resolve("live.json").toString());
        ConfigUiOperationProvider provider = () -> operations;
        return MockMvcBuilders.standaloneSetup(new Endpoints())
                .setControllerAdvice(new ConfigUiOperationAdvice(permissions))
                .addFilters(new ConfigUiOperationFilter(new ConfigUiOperationStore(properties), List.of(provider))).build();
    }

    private JSONObject send(MockMvc mvc, String path, String body) throws Exception {
        mvc.perform(post(URI.create(path + "?pushPlatform=qq-onebot&type=0&num=458"))
                        .requestAttr(ConfigUiAccess.ACCOUNT, ConfigUiAccount.local(Instant.EPOCH))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        List<JSONObject> rows = new ArrayList<>();
        try (var files = Files.list(directory.resolve("console-audit"))) {
            for (Path file : files.toList()) for (String line : Files.readAllLines(file)) rows.add(JSONObject.parseObject(line));
        }
        return rows.get(rows.size() - 1);
    }

    @Test @DisplayName("按旧接口写的申报被当成要记对象：照旧只记动作与结果，路径、查询参数、请求体里的主播与通道都不记")
    void legacyDeclarationStaysActionOnly() throws Exception {
        // 照旧接口编译的插件调用的是四个参数的构造器：反射去找它，没了就红在这里，而不是红在编译上
        var legacy = Operation.class.getConstructor(String.class, String.class, String.class, String.class)
                .newInstance("POST", "sample/{platform}/{uid}/send", "SAMPLE_SEND", "试发一条样例");
        var row = send(mvc(List.of(legacy), ConfigUiPermissions.core()), "/config/api/sample/bilibili/123/send", BODY);
        assertEquals("SAMPLE_SEND", row.getString("action"));
        assertEquals("试发一条样例", row.getString("description"));
        assertEquals("SUCCESS", row.getString("result"));
        assertEquals(new JSONObject(), row.getJSONObject("target"));
    }

    @Test @DisplayName("新写法申报的操作记不下对象：与核心条目同样从路径（含转义）、查询参数与请求体取主播、通道、命令与模板")
    void targetedDeclarationRecordsLikeACoreEntry() throws Exception {
        var targeted = new Operation("POST", "sample/{platform}/{uid}/send", "SAMPLE_SEND", "试发一条样例").withTarget();
        var mvc = mvc(List.of(targeted), ConfigUiPermissions.core());
        // 路径里的 %2D 是「-」：核心条目取的是 MVC 解析后的值
        var plugin = send(mvc, "/config/api/sample/bili%2Dbili/123/send", BODY);
        var core = send(mvc, "/config/api/datasource/users/bili%2Dbili/123", BODY);
        assertEquals("SAMPLE_SEND", plugin.getString("action"));
        assertEquals("STREAMER_SAVE", core.getString("action"));
        var target = plugin.getJSONObject("target");
        assertEquals(core.getJSONObject("target"), target);
        assertTrue(target.getJSONArray("streamers").contains(JSONObject.of("platform", "bili-bili", "uid", "123")), target.toJSONString());
        assertTrue(target.getJSONArray("streamers").contains(JSONObject.of("platform", "bilibili", "uid", "123")), target.toJSONString());
        for (var channel : List.of(JSONObject.of("platform", "bilibili", "type", "1", "num", "456"),
                JSONObject.of("platform", "qq-onebot", "type", "1", "num", "457"),
                JSONObject.of("platform", "qq-onebot", "type", "0", "num", "458")))
            assertTrue(target.getJSONArray("channels").contains(channel), target.toJSONString());
        assertEquals(List.of("问"), target.getJSONArray("commands"));
        assertEquals("org.example.LiveHandler", target.getString("template"));
    }

    @Test @DisplayName("清空订阅名单后看不出是哪个群：权限申报说请求体是订阅名单的接口，群按群记，名单种类不当通道种类")
    void subscriptionBodyFollowsThePermissionDeclaration() throws Exception {
        var targeted = new Operation("POST", "sample/subscription", "SAMPLE_UNSUBSCRIBE", "移除样例订阅").withTarget();
        ConfigUiPermissionProvider declared = () -> List.of(
                Permission.streamer("POST", "/config/api/sample/subscription", Subject.SUBSCRIPTION));
        var row = send(mvc(List.of(targeted), ConfigUiPermissions.merge(List.of(declared))), "/config/api/sample/subscription",
                "{\"platform\":\"qq-onebot\",\"num\":456,\"streamerUid\":123,\"type\":\"dynamic\",\"userUid\":789}");
        var target = row.getJSONObject("target");
        assertEquals(JSONObject.of("platform", "qq-onebot", "type", "1", "num", "456"), target.getJSONArray("channels").getJSONObject(0));
        assertEquals("dynamic", target.getString("subscriptionType"));
        assertEquals("789", target.getString("userUid"));
    }
}
