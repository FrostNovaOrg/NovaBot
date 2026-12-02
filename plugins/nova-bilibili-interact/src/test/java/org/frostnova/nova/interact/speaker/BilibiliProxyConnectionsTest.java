package org.frostnova.nova.interact.speaker;

import com.sun.net.httpserver.HttpServer;
import org.frostnova.nova.bilibili.config.BilibiliNetworkClients;
import org.frostnova.nova.bilibili.config.NovaBilibiliProperties;
import org.frostnova.nova.bilibili.health.BilibiliDisconnectDigest;
import org.frostnova.nova.bilibili.health.BilibiliLiveRoomHealthProbe;
import org.frostnova.nova.bilibili.health.BilibiliLoginHealthProbe;
import org.frostnova.nova.bilibili.health.BilibiliRiskMetrics;
import org.frostnova.nova.bilibili.listener.BilibiliStartupListener;
import org.frostnova.nova.bilibili.model.ConnectAddress;
import org.frostnova.nova.bilibili.model.ConnectInfo;
import org.frostnova.nova.bilibili.service.BilibiliAccountService;
import org.frostnova.nova.bilibili.service.BilibiliBackupLivePushService;
import org.frostnova.nova.bilibili.service.BilibiliConnectGate;
import org.frostnova.nova.bilibili.service.BilibiliCredentialStore;
import org.frostnova.nova.bilibili.service.BilibiliDynamicService;
import org.frostnova.nova.bilibili.service.BilibiliEventParser;
import org.frostnova.nova.bilibili.service.BilibiliLiveRoomService;
import org.frostnova.nova.bilibili.service.BilibiliLiveStateGate;
import org.frostnova.nova.bilibili.service.BilibiliStreamerSnapshotService;
import org.frostnova.nova.bilibili.util.BilibiliApiUtil;
import org.frostnova.nova.core.alert.LoopbackPort;
import org.frostnova.nova.core.config.FakeSocks5Proxy;
import org.frostnova.nova.core.config.MemorySocks5Peer;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.config.RestTemplateConfig;
import org.frostnova.nova.core.config.Socks5ConnectException;
import org.frostnova.nova.core.config.Socks5RestTemplate;
import org.frostnova.nova.core.config.Socks5WebSocketClient;
import org.frostnova.nova.core.datasource.AbstractDataSource;
import org.frostnova.nova.core.model.PushUser;
import org.frostnova.nova.core.plugin.data.LiveDataService;
import org.frostnova.nova.core.properties.NetworkProperties;
import org.frostnova.nova.core.util.HttpUtil;
import org.frostnova.nova.interact.config.InteractProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

@ExtendWith(OutputCaptureExtension.class)
class BilibiliProxyConnectionsTest {
    private static final String PASSWORD = "example-proxy-pass";
    private static final String URL = "http://origin.invalid/check";

    private static NovaBilibiliProperties configured(String host, String port, String username, String password) {
        var properties = new NovaBilibiliProperties();
        properties.getNetwork().setApiRetryMaxTimes(1);
        var proxy = properties.getNetwork().getProxy();
        proxy.setEnabled(true);
        proxy.setHost(host);
        proxy.setPort(port);
        proxy.setUsername(username);
        proxy.setPassword(password);
        return properties;
    }

    private static AnnotationConfigApplicationContext start(NovaBilibiliProperties properties) {
        var context = new AnnotationConfigApplicationContext();
        var core = new NovaCoreProperties();
        var network = new NetworkProperties();
        network.setConnectTimeout(3);
        network.setReadTimeout(8);
        var beans = context.getBeanFactory();
        beans.registerSingleton("coreProperties", core);
        beans.registerSingleton("network", network);
        beans.registerSingleton("logProperties", core.getLog());
        beans.registerSingleton("bilibili", properties);
        beans.registerSingleton("interact", new InteractProperties());
        beans.registerSingleton("listener", mock(BilibiliAccountService.class));
        context.registerBean("networkThreadPool", ThreadPoolTaskExecutor.class);
        context.register(RestTemplateConfig.class, HttpUtil.class, BilibiliRiskMetrics.class,
                BilibiliNetworkClients.class, BilibiliApiUtil.class, BilibiliSpeakerAccount.class);
        context.refresh();
        return context;
    }

    @Test
    @DisplayName("旧部署未启用代理，监听和发言仍使用全局模板，直播间共用标准客户端")
    void disabledKeepsExistingClients() {
        try (var context = start(new NovaBilibiliProperties())) {
            var clients = context.getBean(BilibiliNetworkClients.class);
            assertSame(context.getBean(HttpUtil.class), clients.http());
            assertInstanceOf(StandardWebSocketClient.class, clients.webSocket());
            assertSame(clients.webSocket(), clients.webSocket());
            assertNull(ReflectionTestUtils.getField(clients, "proxyTemplate"));
            assertNull(ReflectionTestUtils.getField(clients, "proxySocket"));
            var direct = MockRestServiceServer.bindTo(context.getBean(RestTemplate.class)).build();
            direct.expect(requestTo(URL)).andRespond(withSuccess("{\"code\":0,\"data\":{\"id\":1}}", null));
            direct.expect(requestTo(URL)).andRespond(withSuccess("{\"code\":0}", null));
            assertEquals(1, context.getBean(BilibiliApiUtil.class).requestBilibiliApi(URL).getIntValue("id"));
            assertEquals(0, context.getBean(BilibiliSpeakerAccount.class).api().postFormOnce(URL, null).getIntValue("code"));
            direct.verify();
        }
    }

    @ParameterizedTest
    @CsvSource(value = {"'',1080,'',''", "gateway,0,'',''", "gateway,65536,'',''", "gateway,bad,'',''",
            "user@example,1080,'',''", "gateway,1080,user,''", "gateway,1080,'',example-proxy-pass"})
    @DisplayName("错误设置仍可启动，两账号、普通和限时取图、长连接都不能借道直连")
    void invalidSettingsBlockEveryTransport(String host, String port, String username, String password,
                                            CapturedOutput output) {
        var config = configured(host, port, username, password);
        try (var context = start(config)) {
            var directRequests = new AtomicInteger();
            ClientHttpRequestFactory direct = (uri, method) -> {
                directRequests.incrementAndGet();
                throw new IOException("意外的直连请求");
            };
            context.getBean(RestTemplate.class).setRequestFactory(direct);
            RestTemplate timed = ReflectionTestUtils.invokeMethod(context.getBean(HttpUtil.class),
                    "timedTemplate", Duration.ofSeconds(5));
            timed.setRequestFactory(direct);
            var clients = context.getBean(BilibiliNetworkClients.class);
            var listener = context.getBean(BilibiliApiUtil.class);
            var speaker = context.getBean(BilibiliSpeakerAccount.class).api();
            for (var api : List.of(listener, speaker)) {
                assertBlocked(() -> api.requestBilibiliApi(URL));
                assertBlocked(() -> api.postFormOnce(URL, null));
                assertBlocked(() -> api.getTvQrCodeLoginInfo());
                assertBlocked(() -> api.fetchBilibiliImage(URL));
                assertTrue(api.getBilibiliImage(URL).isEmpty());
                assertTrue(api.asyncGetBilibiliImage(URL).join().isEmpty());
                assertTrue(api.getBilibiliImageBytes(URL, 1000).isEmpty());
            }
            assertBlocked(clients::webSocket);
            assertTrue(new BilibiliLoginHealthProbe(account(listener, config), config).check().summary().contains("设置不完整"));
            assertTrue(new BilibiliLiveRoomHealthProbe(rooms(listener, config, clients), config).check()
                    .summary().contains("设置不完整"));
            assertEquals(0, directRequests.get(), "代理设置不完整时，普通和限时模板都不该发起直连");
        }
        assertFalse(output.getAll().contains(PASSWORD));
    }

    private static void assertBlocked(org.junit.jupiter.api.function.Executable request) {
        var error = assertThrows(RuntimeException.class, request);
        assertTrue(error.getMessage().contains("设置不完整"), error::getMessage);
        assertFalse(trace(error).contains(PASSWORD));
    }

    @Test
    @DisplayName("代理设置错误时启动事件正常返回，不启动需要联网的采集任务")
    void invalidProxySkipsNetworkJobsOnStartup() {
        var config = configured("", "1080", "", "");
        try (var context = start(config)) {
            var account = account(context.getBean(BilibiliApiUtil.class), config);
            var rooms = mock(BilibiliLiveRoomService.class);
            var backup = mock(BilibiliBackupLivePushService.class);
            var dynamic = mock(BilibiliDynamicService.class);
            var snapshots = mock(BilibiliStreamerSnapshotService.class);
            var scheduler = mock(TaskScheduler.class);
            when(scheduler.schedule(any(Runnable.class), any(Instant.class))).thenAnswer(invocation -> {
                invocation.<Runnable>getArgument(0).run();
                return null;
            });
            var listener = new BilibiliStartupListener(account, rooms, backup, dynamic, snapshots,
                    mock(AbstractDataSource.class), scheduler, config);
            listener.onApplicationReadyEvent();
            listener.onDataSourceChangeEvent();
            verifyNoInteractions(rooms, backup, dynamic, snapshots);
            assertTrue(account.loginProxyProblem().summary().contains("设置不完整"));
        }
    }

    @Test
    @DisplayName("启用后仅 B 站持有代理客户端，关机释放普通池、限时池和长连接")
    void privateClientsUseGlobalTimeoutsAndClose(CapturedOutput output) {
        var config = configured("gateway", "1080", "user", PASSWORD);
        var context = start(config);
        Socks5RestTemplate template;
        Socks5RestTemplate timed;
        org.eclipse.jetty.websocket.client.WebSocketClient socket;
        try (context) {
            var clients = context.getBean(BilibiliNetworkClients.class);
            assertEquals(1, context.getBeansOfType(HttpUtil.class).size());
            assertEquals(1, context.getBeansOfType(RestTemplate.class).size());
            assertNotSame(context.getBean(HttpUtil.class), clients.http());
            template = (Socks5RestTemplate) ReflectionTestUtils.getField(clients.http(), "restTemplate");
            timed = (Socks5RestTemplate) template.withTimeout(Duration.ofSeconds(5));
            var transport = (org.eclipse.jetty.client.HttpClient) ReflectionTestUtils.getField(template, "client");
            assertEquals(3000L, transport.getConnectTimeout());
            assertEquals(8000L, ReflectionTestUtils.getField(transport, "requestTimeoutMillis"));
            var ws = assertInstanceOf(Socks5WebSocketClient.class, clients.webSocket());
            assertEquals(3000L, ReflectionTestUtils.getField(ws, "timeoutMillis"));
            socket = (org.eclipse.jetty.websocket.client.WebSocketClient) ReflectionTestUtils.getField(ws, "client");
            assertEquals(1024 * 1024, socket.getMaxBinaryMessageSize());
            assertTrue(socket.isStarted());
        }
        assertThrows(IllegalStateException.class, () -> template.withTimeout(Duration.ofSeconds(1)));
        assertThrows(IllegalStateException.class, () -> timed.withTimeout(Duration.ofSeconds(1)));
        assertTrue(socket.isStopped());
        assertTrue(output.getAll().contains("B 站经 SOCKS5 代理 gateway:1080（使用账号认证）"));
        assertFalse(output.getAll().contains(PASSWORD));
    }

    @Test
    @DisplayName("不能在本机解析的接口、一次性发送和图片域名都交给代理，发言账号同路")
    void proxyCarriesBothAccountsAndImages(CapturedOutput output) throws Exception {
        LoopbackPort.assumeAllowed();
        var origin = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB), "png", png);
        var requests = new CopyOnWriteArrayList<String>();
        origin.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                requests.add(exchange.getRequestMethod() + " " + path);
                boolean image = path.equals("/image");
                byte[] body = image ? png.toByteArray() : "{\"code\":0,\"data\":{\"via\":\"proxy\"}}".getBytes(UTF_8);
                exchange.getResponseHeaders().set("Content-Type", image ? "image/png" : "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        origin.start();
        try (var proxy = new FakeSocks5Proxy(origin.getAddress(), Map.of(), 0);
             var context = start(configured("127.0.0.1", String.valueOf(proxy.port()), "", ""))) {
            var api = context.getBean(BilibiliApiUtil.class);
            var speaker = context.getBean(BilibiliSpeakerAccount.class).api();
            assertEquals("proxy", api.requestBilibiliApi(URL).getString("via"));
            assertEquals("proxy", api.postFormOnce("http://once.invalid/once", Map.of()).getJSONObject("data").getString("via"));
            assertEquals("proxy", speaker.postFormOnce("http://speaker.invalid/send", Map.of()).getJSONObject("data").getString("via"));
            String image = "http://image.invalid/image";
            assertEquals(2, api.getBilibiliImage(image).orElseThrow().getWidth());
            assertEquals(2, api.fetchBilibiliImage(image).orElseThrow().getWidth());
            assertArrayEquals(png.toByteArray(), api.getBilibiliImageBytes(image, 4096).orElseThrow().bytes());
            assertEquals(2, api.asyncGetBilibiliImage(image).join().orElseThrow().getWidth());
            assertEquals(List.of("GET /check", "POST /once", "POST /send", "GET /image", "GET /image",
                    "GET /image", "GET /image"), requests);
            var targets = proxy.requestedTargets();
            for (String host : List.of("origin.invalid", "once.invalid", "speaker.invalid", "image.invalid")) {
                assertTrue(targets.contains(new FakeSocks5Proxy.Target(3, host, 80)), targets::toString);
            }
            assertTrue(output.getAll().contains("（免认证）"));
        } finally {
            origin.stop(0);
        }
    }

    @Test
    @DisplayName("接口、一次性发送、两种取图和发言账号分别向代理提交原域名并收到响应")
    void eachHttpEntryUsesTheProxyPool() throws Exception {
        try (var context = start(configured("gateway", "1080", "", ""))) {
            MockRestServiceServer.bindTo(context.getBean(RestTemplate.class)).build();
            var clients = context.getBean(BilibiliNetworkClients.class);
            var template = (Socks5RestTemplate) ReflectionTestUtils.getField(clients.http(), "restTemplate");
            var imageTemplate = template.withTimeout(Duration.ofSeconds(5));
            var api = context.getBean(BilibiliApiUtil.class);
            var speaker = context.getBean(BilibiliSpeakerAccount.class).api();
            var png = new ByteArrayOutputStream();
            ImageIO.write(new BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB), "png", png);
            var json = "{\"code\":0,\"data\":{\"id\":7}}".getBytes(UTF_8);
            assertEquals(7, exchange(template, URL, "GET", json,
                    () -> api.requestBilibiliApi(URL)).getIntValue("id"));
            String once = "http://once.invalid/once";
            assertEquals(7, exchange(template, once, "POST", json,
                    () -> api.postFormOnce(once, null)).getJSONObject("data").getIntValue("id"));
            String send = "http://speaker.invalid/send";
            assertEquals(7, exchange(template, send, "POST", json,
                    () -> speaker.postFormOnce(send, null)).getJSONObject("data").getIntValue("id"));
            String image = "http://image.invalid/image";
            assertEquals(2, exchange(template, image, "GET", png.toByteArray(),
                    () -> api.getBilibiliImage(image)).orElseThrow().getWidth());
            assertEquals(2, exchange(imageTemplate, image, "GET", png.toByteArray(),
                    () -> api.fetchBilibiliImage(image)).orElseThrow().getWidth());
            String avatar = "http://avatar.invalid/image";
            assertArrayEquals(png.toByteArray(), exchange(imageTemplate, avatar, "GET", png.toByteArray(),
                    () -> api.getBilibiliImageBytes(avatar, 4096)).orElseThrow().bytes());
            String async = "http://async.invalid/image";
            assertEquals(2, exchange(template, async, "GET", png.toByteArray(),
                    () -> api.asyncGetBilibiliImage(async).join()).orElseThrow().getWidth());
        }
    }

    @Test
    @DisplayName("监听与发言的扫码和续期、直播观看心跳使用代理解析平台域名")
    void loginMaintenanceAndHeartbeatReachProxy() throws Exception {
        var config = configured("gateway", "1080", "user", PASSWORD);
        try (var context = start(config)) {
            MockRestServiceServer.bindTo(context.getBean(RestTemplate.class)).build();
            var clients = context.getBean(BilibiliNetworkClients.class);
            var template = (RestTemplate) ReflectionTestUtils.getField(clients.http(), "restTemplate");
            var transport = transport(template, "client");
            var refused = Socks5ConnectException.Stage.TARGET_CONNECT;
            var listener = context.getBean(BilibiliApiUtil.class);
            var speaker = context.getBean(BilibiliSpeakerAccount.class).api();
            for (var api : List.of(listener, speaker)) {
                String passport = "passport.bilibili.com";
                failConnection(transport, refused, passport, () -> assertThrows(RuntimeException.class, api::getQrCodeLoginInfo));
                failConnection(transport, refused, passport, () -> assertFalse(api.getQrCodeLoginStatus("sample")));
                failConnection(transport, refused, passport, () -> assertFalse(api.getTvQrCodeLoginStatus("sample")));
                failConnection(transport, refused, passport, () -> assertThrows(RuntimeException.class, api::checkCookieRefresh));
                api.getCookies().setAccessToken("sample-access");
                api.getCookies().setRefreshToken("sample-refresh");
                failConnection(transport, refused, passport, () -> assertThrows(RuntimeException.class, api::refreshAppToken));
            }
            failConnection(transport, refused, "live-trace.bilibili.com", () -> listener.liveRoomHeartbeat(42L, 30));
            var speakerProbe = new BilibiliSpeakerLoginHealthProbe(context.getBean(BilibiliSpeakerAccount.class));
            assertTrue(speakerProbe.check().summary().contains("代理连不上 B 站目标"));
        }
    }

    private static <T> T exchange(RestTemplate template, String url, String method, byte[] response,
                                  Supplier<T> action) throws Exception {
        var peer = new MemorySocks5Peer();
        peer.install(transport(template, "client"));
        var future = CompletableFuture.supplyAsync(action);
        var uri = URI.create(url);
        MemorySocks5Peer.tunnel(peer, uri);
        assertEquals(List.of("gateway:1080"), peer.requestedAddresses());
        String request = peer.httpRequest("");
        assertTrue(request.startsWith(method + " " + uri.getPath() + " HTTP/1.1"));
        String type = uri.getPath().equals("/image") ? "image/png" : "application/json";
        peer.addInput("HTTP/1.1 200 OK\r\nContent-Type: " + type + "\r\nContent-Length: "
                + response.length + "\r\nConnection: close\r\n\r\n");
        peer.addInput(ByteBuffer.wrap(response));
        return future.get(10, TimeUnit.SECONDS);
    }

    private static org.eclipse.jetty.client.HttpClient transport(Object client, String field) {
        return (org.eclipse.jetty.client.HttpClient) ReflectionTestUtils.getField(client, field);
    }

    @ParameterizedTest
    @CsvSource({"PROXY_CONNECT,连不上代理", "PROXY_AUTHENTICATION,代理拒绝了用户名或口令", "TARGET_CONNECT,代理连不上 B 站目标"})
    @DisplayName("登录与弹幕握手的实际代理故障显示环节和处理建议，自检只读缓存")
    void healthExplainsFailedStage(Socks5ConnectException.Stage stage, String summary, CapturedOutput output) throws Exception {
        var config = configured("gateway", "1080", "user", PASSWORD);
        try (var context = start(config)) {
            MockRestServiceServer.bindTo(context.getBean(RestTemplate.class)).build();
            var clients = context.getBean(BilibiliNetworkClients.class);
            var api = context.getBean(BilibiliApiUtil.class);
            var loginProbe = new BilibiliLoginHealthProbe(account(api, config), config);
            var template = (RestTemplate) ReflectionTestUtils.getField(clients.http(), "restTemplate");
            failConnection(transport(template, "client"), stage, "passport.bilibili.com", () -> {
                var error = assertThrows(RuntimeException.class, api::getTvQrCodeLoginInfo);
                assertFalse(trace(error).contains(PASSWORD));
            });
            var observed = loginProbe.check();
            assertTrue(observed.summary().startsWith(summary), observed::summary);
            if (stage == Socks5ConnectException.Stage.PROXY_CONNECT) assertTrue(observed.summary().contains("gateway:1080"));
            assertFalse(observed.advice().isBlank());

            var roomApi = spy(api);
            doReturn(new ConnectInfo("sample", List.of(new ConnectAddress("room.invalid", 0, 443, 0)), 0L))
                    .when(roomApi).getLiveRoomConnectInfo(42L);
            var rooms = rooms(roomApi, config, clients);
            var probe = new BilibiliLiveRoomHealthProbe(rooms, config);
            var user = new PushUser();
            user.setUid(7L);
            user.setRoomId(42L);
            var data = mock(AbstractDataSource.class);
            when(data.getUsers("bilibili")).thenReturn(List.of(user));
            var socket = transport(clients.webSocket(), "http");
            if (stage == Socks5ConnectException.Stage.PROXY_AUTHENTICATION) {
                MemorySocks5Peer.assertAuthenticationCooling(socket, () -> rooms.sync(data));
            } else {
                failConnection(socket, stage, "room.invalid", () -> rooms.sync(data));
            }
            assertEquals(1, rooms.getManagedRoomCount());
            var roomProblem = probe.check();
            assertTrue(roomProblem.summary().contains("0/1 已连接"));
            assertTrue(roomProblem.summary().contains(observed.summary()));
            assertEquals(observed.advice(), roomProblem.advice());

            var recovered = MockRestServiceServer.bindTo(template).build();
            recovered.expect(requestTo("https://passport.bilibili.com/x/passport-tv-login/qrcode/auth_code"))
                    .andRespond(withSuccess("{\"code\":0,\"data\":{}}", null));
            assertEquals(observed, loginProbe.check());
            api.getTvQrCodeLoginInfo();
            recovered.verify();
            assertFalse(loginProbe.check().summary().contains(summary));
            assertEquals(roomProblem, probe.check(), "登录恢复不能抹掉房间的握手故障");
            rooms.disconnectAll();
            assertTrue(probe.check().summary().contains("暂无"));
        }
        assertFalse(output.getAll().contains(PASSWORD));
    }

    private static void failConnection(org.eclipse.jetty.client.HttpClient transport, Socks5ConnectException.Stage stage,
                                       String host, Runnable request) throws Exception {
        if (stage == Socks5ConnectException.Stage.PROXY_CONNECT) {
            MemorySocks5Peer.resolveWith(transport, (name, port, context, result) -> {
                assertEquals("gateway", name);
                result.failed(new ConnectException("proxy offline"));
            });
            request.run();
            return;
        }
        var peer = new MemorySocks5Peer();
        peer.install(transport);
        var result = CompletableFuture.runAsync(request);
        assertArrayEquals(new byte[]{5, 1, 2}, peer.frame());
        peer.reply((byte) 5, (byte) 2);
        assertEquals(1, peer.frame()[0]);
        if (stage == Socks5ConnectException.Stage.PROXY_AUTHENTICATION) {
            peer.reply((byte) 1, (byte) 1);
        } else {
            peer.reply((byte) 1, (byte) 0);
            peer.assertDomain(host, 443);
            peer.connectReply(4);
        }
        result.get(10, TimeUnit.SECONDS);
        assertEquals(List.of("gateway:1080"), peer.requestedAddresses());
    }

    private static BilibiliAccountService account(BilibiliApiUtil api, NovaBilibiliProperties properties) {
        return new BilibiliAccountService(api, mock(BilibiliCredentialStore.class), properties);
    }

    private static BilibiliLiveRoomService rooms(BilibiliApiUtil api, NovaBilibiliProperties config,
                                                  BilibiliNetworkClients clients) {
        var gate = mock(BilibiliConnectGate.class);
        when(gate.submit(any())).thenAnswer(invocation -> {
            invocation.<Runnable>getArgument(0).run();
            return java.time.Instant.now();
        });
        return new BilibiliLiveRoomService(api, mock(BilibiliEventParser.class), config, event -> {},
                mock(TaskScheduler.class), mock(BilibiliLiveStateGate.class), gate, new BilibiliRiskMetrics(),
                mock(BilibiliDisconnectDigest.class), mock(LiveDataService.class), null, clients);
    }

    private static String trace(Throwable error) {
        var text = new StringWriter();
        error.printStackTrace(new PrintWriter(text));
        return text.toString();
    }
}
