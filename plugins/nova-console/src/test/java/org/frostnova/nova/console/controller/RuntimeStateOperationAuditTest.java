package org.frostnova.nova.console.controller;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.console.ConsolePluginOperations;
import org.frostnova.nova.console.ConsolePluginPermissions;
import org.frostnova.nova.core.command.CommandDispatcher;
import org.frostnova.nova.core.command.CommandSettingsService;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.ui.*;
import org.frostnova.nova.core.config.ui.auth.ConfigUiAuthService;
import org.frostnova.nova.core.plugin.console.ConfigUiAccount;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.datasource.DataSourceServiceRegistry;
import org.frostnova.nova.core.sender.PushGate;
import org.frostnova.nova.core.service.live.LiveSessionArchive;
import org.frostnova.nova.core.service.state.AtSubscriptionService;
import org.frostnova.nova.core.service.state.NovaStateStore;
import org.frostnova.nova.core.service.state.RevenueVisibilityService;
import org.frostnova.nova.core.service.state.SessionQuietHoursService;
import org.frostnova.nova.core.service.streamer.StreamerNames;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.nio.file.*;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RuntimeStateOperationAuditTest {
    private static final String BODY = "{\"platform\":\"qq-onebot\",\"num\":456,\"streamerUid\":123,\"type\":\"live\"}";
    @TempDir Path directory;
    AtSubscriptionService subscriptions;

    /** 照运行中的装法：过滤器带本插件的操作申报，请求体切面与权限核查读合上本插件申报的权限表 */
    private MockMvc mvc() {
        var properties = new NovaCoreProperties();
        properties.getLive().setLiveDataPath(directory.resolve("live.json").toString());
        var state = new NovaStateStore(properties);
        subscriptions = new AtSubscriptionService(state);
        subscriptions.subscribe("qq-onebot", 456L, 123L, "live", 789L);
        var source = mock(AbstractDataSource.class);
        when(source.getAllUsers()).thenReturn(List.of());
        var quiet = new SessionQuietHoursService(state);
        var controller = new RuntimeStateController(mock(CommandDispatcher.class), new CommandSettingsService(state),
                subscriptions, state, source, new RevenueVisibilityService(state),
                new StreamerNames(new LiveSessionArchive(properties)), quiet, new PushGate(properties, quiet));
        var permissions = ConfigUiPermissions.merge(List.of(new ConsolePluginPermissions()));
        var platforms = mock(DataSourceServiceRegistry.class);
        when(platforms.platforms()).thenReturn(List.of("bilibili"));
        return MockMvcBuilders.standaloneSetup(controller)
                .addInterceptors(new ConfigUiApiInterceptor(mock(ConfigUiAuthService.class), null, platforms, permissions))
                .setControllerAdvice(new ConfigUiOperationAdvice(permissions), new ConfigUiMemberBodyAdvice(platforms, permissions))
                .addFilters(new ConfigUiOperationFilter(new ConfigUiOperationStore(properties),
                        List.of(new ConsolePluginOperations()))).build();
    }

    private JSONObject onlyRow() throws Exception {
        try (var files = Files.list(directory.resolve("console-audit"))) {
            var lines = Files.readAllLines(files.findFirst().orElseThrow());
            assertEquals(1, lines.size());
            return JSONObject.parseObject(lines.get(0));
        }
    }

    @Test @DisplayName("清空订阅后无法定位主播与群：记录真实主播平台及群通道代码，不把订阅类型当通道种类")
    void subscriptionRemovalIdentifiesStreamerAndChannel() throws Exception {
        mvc().perform(post("/config/api/state/subscription")
                .requestAttr(ConfigUiAccess.ACCOUNT, ConfigUiAccount.local(Instant.EPOCH))
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY))
                .andExpect(jsonPath("$.success").value(true));
        assertTrue(subscriptions.all().isEmpty());
        var row = onlyRow();
        assertEquals("SUBSCRIPTION_REMOVE", row.getString("action"));
        var target = row.getJSONObject("target");
        assertEquals(JSONObject.of("platform", "bilibili", "uid", "123"), target.getJSONArray("streamers").getJSONObject(0));
        assertEquals(JSONObject.of("platform", "qq-onebot", "type", "1", "num", "456"), target.getJSONArray("channels").getJSONObject(0));
        assertEquals("live", target.getString("subscriptionType"));
    }

    // 成员清别人群里的名单，在请求体归属核查那一步就被拒，处理请求的控制器根本没跑：被拒的这一行也要看得出是哪个群、哪份名单
    @Test @DisplayName("成员越权清订阅被拒后查不到是哪个群：拒绝行照样记下群通道与名单种类")
    void refusedSubscriptionRemovalStillNamesTheGroup() throws Exception {
        var stranger = new ConfigUiAccount("member-9", ConfigUiAccount.Role.MEMBER, ConfigUiAccount.Status.ENABLED, "小红",
                null, null, null, List.of("bilibili:999"), Instant.EPOCH, null, true);
        mvc().perform(post("/config/api/state/subscription")
                .requestAttr(ConfigUiAccess.ACCOUNT, stranger)
                .contentType(MediaType.APPLICATION_JSON)
                .content(BODY))
                .andExpect(status().isNotFound());
        assertFalse(subscriptions.all().isEmpty(), "被拒的请求不能动名单");
        var row = onlyRow();
        assertEquals("SUBSCRIPTION_REMOVE", row.getString("action"));
        assertEquals("REJECTED", row.getString("result"));
        assertEquals(ConfigUiMemberBodyAdvice.MISSING_STREAMER, row.getString("reason"));
        var target = row.getJSONObject("target");
        assertEquals(JSONObject.of("platform", "qq-onebot", "type", "1", "num", "456"), target.getJSONArray("channels").getJSONObject(0));
        assertEquals("live", target.getString("subscriptionType"));
    }
}
