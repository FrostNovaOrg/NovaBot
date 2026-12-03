package org.frostnova.nova.bilibili.service;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.bilibili.config.BilibiliNetworkClients;
import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.bilibili.health.BilibiliLoginHealthProbe;
import org.frostnova.nova.bilibili.health.BilibiliRiskHealthProbe;
import org.frostnova.nova.bilibili.health.BilibiliRiskMetrics;
import org.frostnova.nova.bilibili.model.Cookies;
import org.frostnova.nova.bilibili.util.BilibiliApiUtil;
import org.frostnova.nova.core.event.live.common.LiveOnEvent;
import org.frostnova.nova.core.model.LiveStreamerInfo;
import org.frostnova.nova.core.plugin.config.NetworkTimeouts;
import org.frostnova.nova.core.plugin.data.LiveDataService;
import org.frostnova.nova.core.plugin.health.HealthStatus;
import org.frostnova.nova.core.plugin.proxy.Socks5ConnectException;
import org.frostnova.nova.core.service.live.LiveRoomInfoHistory;
import org.frostnova.nova.core.util.HttpUtil;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

import java.awt.image.BufferedImage;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Optional;

import static org.frostnova.nova.bilibili.health.BilibiliRiskMetrics.Kind.LOGIN_UID_FAILURE;
import static org.frostnova.nova.bilibili.health.BilibiliRiskMetrics.Kind.SNAPSHOT_MISSING;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class BilibiliProxyHealthTest {
    private static final String MY_INFO = "https://api.bilibili.com/x/space/v2/myinfo";
    private static final String FANS = "https://api.live.bilibili.com/live_user/v1/Master/info?uid=7";
    private static final Duration MINUTE = Duration.ofMinutes(1);

    private final HttpUtil http = mock(HttpUtil.class);
    private final BilibiliRiskMetrics metrics = new BilibiliRiskMetrics();
    private final NovaBilibiliProperties properties = new NovaBilibiliProperties();

    BilibiliProxyHealthTest() {
        properties.getNetwork().setApiRetryMaxTimes(1);
        properties.getAccount().setAutoRefreshCookie(false);
    }

    @Test
    void loginUidCountsNetworkErrorsExceptSocks5Failures() {
        BilibiliApiUtil api = spy(new BilibiliApiUtil(http, properties, metrics));
        doNothing().when(api).init();

        for (Socks5ConnectException.Stage stage : Socks5ConnectException.Stage.values()) {
            doThrow(proxyFailure(stage)).when(http).getJson(eq(MY_INFO), any());
            assertNull(api.getLoginUid());
        }
        long afterLookup = metrics.count(LOGIN_UID_FAILURE, MINUTE);
        assertEquals(BilibiliAccountService.SavedLogin.UNVERIFIED, account(api).restoreSaved());
        long afterRestore = metrics.count(LOGIN_UID_FAILURE, MINUTE);

        doThrow(networkFailure()).when(http).getJson(eq(MY_INFO), any());
        assertNull(api.getLoginUid());
        long afterNetworkLookup = metrics.count(LOGIN_UID_FAILURE, MINUTE);
        assertEquals(BilibiliAccountService.SavedLogin.UNVERIFIED, account(api).restoreSaved());
        long afterNetworkRestore = metrics.count(LOGIN_UID_FAILURE, MINUTE);

        assertAll(
                () -> assertEquals(0, afterLookup, "代理故障时获取 uid"),
                () -> assertEquals(0, afterRestore - afterLookup, "代理故障时恢复凭据"),
                () -> assertEquals(1, afterNetworkLookup - afterRestore, "普通网络故障时获取 uid"),
                () -> assertEquals(1, afterNetworkRestore - afterNetworkLookup, "普通网络故障时恢复凭据"));
    }

    @Test
    void proxyMissesDoNotDegradeSnapshotHealth() {
        BilibiliApiUtil api = new BilibiliApiUtil(http, properties, metrics);
        BilibiliRoomStatsSnapshotter snapshotter = new BilibiliRoomStatsSnapshotter(
                mock(LiveDataService.class), api, mock(LiveRoomInfoHistory.class), metrics);
        BilibiliRiskHealthProbe probe = new BilibiliRiskHealthProbe(metrics);
        LiveOnEvent event = new LiveOnEvent("bilibili", new LiveStreamerInfo(7L, "测试主播", 8L));

        doThrow(proxyFailure(Socks5ConnectException.Stage.TARGET_CONNECT)).when(http).getJson(anyString(), any());
        snapshotter.onLiveOn(event);
        long proxyMisses = metrics.count(SNAPSHOT_MISSING, MINUTE);
        HealthStatus proxyHealth = probe.check();

        doThrow(networkFailure()).when(http).getJson(eq(FANS), any());
        snapshotter.onLiveOn(event);
        long mixedMisses = metrics.count(SNAPSHOT_MISSING, MINUTE);
        HealthStatus mixedHealth = probe.check();
        String detail = metrics.lastDetail(SNAPSHOT_MISSING).orElseThrow();

        assertAll(
                () -> assertEquals(0, proxyMisses, "代理故障时的快照缺项"),
                () -> assertEquals(HealthStatus.Level.OK, proxyHealth.level(), proxyHealth.advice()),
                () -> assertEquals(1, mixedMisses - proxyMisses, "同场普通网络故障"),
                () -> assertEquals(HealthStatus.Level.DEGRADED, mixedHealth.level()),
                () -> assertTrue(detail.contains("缺 粉丝数") && !detail.contains("粉丝团") && !detail.contains("大航海"), detail));
    }

    @Test
    void listenerApiSuccessClearsLoginProxyProblem() throws Exception {
        var proxy = properties.getNetwork().getProxy();
        proxy.setEnabled(true);
        proxy.setHost("proxy.example.invalid");
        proxy.setPort("1080");
        var timeouts = mock(NetworkTimeouts.class);
        when(timeouts.getConnectTimeout()).thenReturn(10);
        when(timeouts.getReadTimeout()).thenReturn(60);
        var direct = mock(HttpUtil.class);
        when(direct.withRestTemplate(any())).thenReturn(http);
        var network = new BilibiliNetworkClients(properties, timeouts, direct);
        try {
            BilibiliApiUtil listener = new BilibiliApiUtil(properties, metrics, network);
            BilibiliApiUtil speaker = new BilibiliApiUtil(properties, new BilibiliRiskMetrics(), network);
            speaker.setCookies(new Cookies("speaker-session", "speaker-token", "speaker-device"));
            BilibiliAccountService account = account(listener);
            BilibiliLoginHealthProbe probe = new BilibiliLoginHealthProbe(account, properties);

            doReturn(response(JSONObject.of("profile", JSONObject.of("mid", 7)))).when(http).getJson(eq(MY_INFO), any());
            assertTrue(account.verify());
            doThrow(proxyFailure(Socks5ConnectException.Stage.PROXY_CONNECT)).when(http).getJson(eq(MY_INFO), any());
            assertTrue(account.verify());
            HealthStatus proxyHealth = probe.check();
            assertEquals(HealthStatus.Level.DOWN, proxyHealth.level());
            assertTrue(proxyHealth.summary().contains("连不上代理"), proxyHealth.summary());

            String imageUrl = "https://i0.hdslb.com/example.png";
            when(http.getBufferedImage(eq(imageUrl), any())).thenReturn(Optional.of(new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB)));
            assertTrue(listener.getBilibiliImage(imageUrl).isPresent());
            assertEquals(proxyHealth, probe.check());

            doReturn(response(JSONObject.of("follower_num", 42))).when(http).getJson(eq(FANS), any());
            assertEquals(Optional.of(42L), speaker.getFansCount(7L));
            assertEquals(proxyHealth, probe.check());

            assertEquals(Optional.of(42L), listener.getFansCount(7L));
            HealthStatus recovered = probe.check();
            assertEquals(HealthStatus.Level.OK, recovered.level(), recovered.summary());
        } finally {
            network.close();
        }
    }

    private BilibiliAccountService account(BilibiliApiUtil api) {
        BilibiliCredentialStore store = mock(BilibiliCredentialStore.class);
        when(store.load()).thenReturn(Optional.of(new Cookies("session", "token", "device")));
        return new BilibiliAccountService(api, store, properties.getAccount(), BilibiliAccountService.Profile.LISTENER);
    }

    private static ResourceAccessException proxyFailure(Socks5ConnectException.Stage stage) {
        Socks5ConnectException cause = mock(Socks5ConnectException.class);
        when(cause.getStage()).thenReturn(stage);
        return new ResourceAccessException("SOCKS5 连接失败", cause);
    }

    private static ResourceAccessException networkFailure() {
        return new ResourceAccessException("读取超时", new SocketTimeoutException());
    }

    private static JSONObject response(JSONObject data) {
        return JSONObject.of("code", 0, "data", data);
    }
}
