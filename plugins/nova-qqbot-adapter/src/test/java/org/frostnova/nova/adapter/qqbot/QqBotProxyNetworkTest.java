package org.frostnova.nova.adapter.qqbot;

import com.alibaba.fastjson2.JSONObject;
import com.sun.net.httpserver.HttpServer;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.plugin.health.HealthStatus;
import org.frostnova.nova.core.plugin.proxy.MemorySocks5Peer;
import org.frostnova.nova.core.plugin.proxy.Socks5ConnectException;
import org.frostnova.nova.core.plugin.proxy.Socks5RestTemplate;
import org.frostnova.nova.core.secret.SecretStore;
import org.frostnova.nova.core.service.push.NovaSenderService;
import org.frostnova.nova.core.util.MessageImageAddressPolicy;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

/**
 * 去 QQ 开放平台的连接按设置走 SOCKS5 代理。
 * <p>
 * 插件按正式装配起来，设置经配置绑定读入。代理那一侧不占端口：要么把代理客户端解析代理主机那一步换成直接报错，
 * 要么换成内存里的 SOCKS5 对端（核心测试件），由用例决定握手在哪一环失败。
 */
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("QQ 官方机器人按设置走 SOCKS5 代理")
class QqBotProxyNetworkTest {
    private static final String PASSWORD = "example-qqbot-proxy-pass";
    private static final String APP_ID = "12345678";
    private static final String SECRET = "fixture-qqbot-secret";
    private static final String TOKEN = "fixture-qqbot-token";
    private static final URI GATEWAY = URI.create("wss://api.sgroup.qq.com/websocket");
    private static final String PREFIX = QqBotProxyProperties.PREFIX + ".";

    @TempDir
    Path dataDirectory;

    private ApplicationContextRunner runner(String... properties) throws IOException {
        Path directory = dataDirectory.resolve("qqbot");
        new SecretStore(directory, "app-secret").save(SECRET);
        Files.writeString(directory.resolve("settings.json"), JSONObject.of("appId", APP_ID).toJSONString());
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ConfigurationPropertiesAutoConfiguration.class))
                .withUserConfiguration(QqBotPluginAutoConfiguration.class)
                .withPropertyValues(properties)
                .withBean("qqBotSettings", QqBotSettings.class, () -> new QqBotSettings(dataDirectory))
                .withBean(NovaSenderService.class, () -> new NovaSenderService(new NovaCoreProperties()))
                .withBean(QqBotGatewayScheduler.class, QqBotGatewayTest.ManualScheduler::new,
                        definition -> definition.setPrimary(true));
    }

    private static String[] proxy(String host, String port, String username, String password) {
        return new String[]{PREFIX + "enabled=true", PREFIX + "host=" + host, PREFIX + "port=" + port,
                PREFIX + "username=" + username, PREFIX + "password=" + password};
    }

    private static void ready(AssertableApplicationContext context) {
        context.publishEvent(new ApplicationReadyEvent(new SpringApplication(), new String[0],
                context.getSourceApplicationContext(), Duration.ZERO));
    }

    private static List<Object> users(AssertableApplicationContext context) {
        return List.of(context.getBean(QqBotTokenService.class), context.getBean(QqBotApiClient.class),
                context.getBean(QqBotMultipartUpload.class), context.getBean(QqBotGateway.class));
    }

    @Test
    @DisplayName("没启用（缺省）：四个使用方拿到同一个直连传输，不建代理传输，不打代理日志")
    void disabledKeepsDirectTransport(CapturedOutput output) throws Exception {
        runner().run(context -> {
            assertNull(context.getStartupFailure());
            var network = context.getBean(QqBotNetwork.class);
            assertEquals(1, context.getBeansOfType(QqBotHttpTransport.class).size());
            assertEquals(1, context.getBeansOfType(QqBotWebSocketTransport.class).size());
            var direct = assertInstanceOf(JdkQqBotHttpTransport.class, ReflectionTestUtils.getField(network, "http"));
            assertSame(direct, ReflectionTestUtils.getField(network, "gateway"));
            assertNull(ReflectionTestUtils.getField(network, "proxy"), "没启用时不该建代理传输");
            assertNull(network.configurationProblem());
            assertNull(network.proxyProblem());
            for (Object user : users(context)) {
                assertSame(network, ReflectionTestUtils.getField(user, "transport"), user.getClass().getSimpleName());
            }
        });
        assertFalse(output.getAll().contains("SOCKS5"));

        var network = new QqBotNetwork(new QqBotProxyProperties(), proxy -> fail("没启用时不该建代理传输"));
        network.close();
    }

    @Test
    @DisplayName("没启用（缺省）：连接状态与自检照原样，不加代理的说法")
    void disabledLeavesHealthUnchanged() {
        var network = new QqBotNetwork(new QqBotProxyProperties(), proxy -> fail("没启用时不该建代理传输"));
        var gateway = mock(QqBotGateway.class);
        var probe = new QqBotHealthProbe(mock(QqBotTokenService.class), gateway, mock(QqBotDirectory.class),
                Optional.empty(), network);
        for (var health : List.of(HealthStatus.ok("已连接 · 机器人"),
                HealthStatus.degraded("连接断开，正在重连（第 2 次）", "请检查本机网络，连接会自动重试"),
                HealthStatus.down("连不上 QQ 开放平台，请检查本机网络", "检查网络能否访问 QQ 开放平台，恢复后再试", "unreachable"))) {
            when(gateway.health()).thenReturn(health);
            when(gateway.connectionState()).thenReturn(new QqBotGateway.ConnectionState(health, "机器人"));
            assertEquals(health, probe.check());
            assertEquals(health, probe.connectionState().health());
        }
    }

    @Test
    @DisplayName("启用代理：取令牌、接口、分片上传和网关长连接都只经代理；代理连不上时照原节奏重试，不改为直连")
    void enabledRoutesEveryConnectionThroughProxy(CapturedOutput output) throws Exception {
        runner(proxy("127.0.0.1", "1", "sample", PASSWORD)).run(context -> {
            assertNull(context.getStartupFailure());
            var network = context.getBean(QqBotNetwork.class);
            var proxy = assertInstanceOf(Socks5QqBotTransport.class, ReflectionTestUtils.getField(network, "proxy"));
            assertSame(proxy, ReflectionTestUtils.getField(network, "http"), "启用代理时不该持有直连传输");
            assertSame(proxy, ReflectionTestUtils.getField(network, "gateway"));
            for (Object user : users(context)) {
                assertSame(network, ReflectionTestUtils.getField(user, "transport"), user.getClass().getSimpleName());
            }
            // 限时与直连一致：建连 10 秒，整次请求与握手 20 秒。
            Object directRequest = ReflectionTestUtils.getField(JdkQqBotHttpTransport.class, "REQUEST_TIMEOUT");
            assertEquals(Duration.ofSeconds(10), ReflectionTestUtils.getField(proxy, "connectTimeout"));
            assertEquals(directRequest, ReflectionTestUtils.getField(proxy, "requestTimeout"));
            assertEquals(directRequest, ReflectionTestUtils.getField(proxy, "handshakeTimeout"));

            var apiLookups = new CopyOnWriteArrayList<String>();
            MemorySocks5Peer.resolveWith(apiClient(proxy), (host, port, ignored, result) -> {
                apiLookups.add(host + ":" + port);
                result.failed(new ConnectException("proxy offline"));
            });
            ready(context);
            assertEquals(List.of("127.0.0.1:1"), apiLookups, "取令牌应先连代理");
            var probe = context.getBean(QqBotHealthProbe.class);
            HealthStatus health = probe.check();
            assertEquals(HealthStatus.Level.DOWN, health.level());
            assertEquals("连不上代理 127.0.0.1:1", health.summary());
            assertTrue(health.advice().contains("代理主机和端口"), health::advice);
            assertEquals(health, probe.connectionState().health());

            // 网关照原有节奏重试：1 秒、2 秒、4 秒后各取一次令牌，每次都只连代理。
            var scheduler = (QqBotGatewayTest.ManualScheduler) context.getBean(QqBotGatewayScheduler.class);
            scheduler.advance(999);
            assertEquals(1, apiLookups.size());
            scheduler.advance(1);
            assertEquals(2, apiLookups.size());
            scheduler.advance(1_999);
            assertEquals(2, apiLookups.size());
            scheduler.advance(1);
            assertEquals(3, apiLookups.size());
            scheduler.advance(4_000);
            assertEquals(List.of("127.0.0.1:1", "127.0.0.1:1", "127.0.0.1:1", "127.0.0.1:1"), apiLookups);
            assertSame(proxy, ReflectionTestUtils.getField(network, "http"), "失败后也不能换成直连");

            // 接口请求：没发出，不当作可能已送达。
            QqBotHttpTransport tokenEndpoint = (method, uri, headers, body) -> new QqBotHttpTransport.Response(200,
                    JSONObject.of("access_token", TOKEN, "expires_in", 7200).toJSONString());
            var api = new QqBotApiClient(network, new QqBotTokenService(context.getBean(QqBotSettings.class), tokenEndpoint));
            var sent = assertThrows(QqBotApiException.class, () -> api.request("POST",
                    "/v2/groups/FIXTURE_GROUP/messages", JSONObject.of("content", "开播提醒", "msg_type", 0)));
            assertFalse(sent.deliveryUnknown(), "没发出的消息被当成可能已送达，就不会再补发");
            assertEquals(5, apiLookups.size());

            // 分片上传每次新建模板，这里让它真去连本机 1 号端口上的「代理」。
            var upload = HttpRequest.newBuilder(URI.create("https://upload.example.invalid/part?sign=a%2Fb"))
                    .timeout(Duration.ofSeconds(5)).PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[]{1, 2, 3}))
                    .build();
            var put = assertThrows(IOException.class, () -> network.send(upload));
            assertEquals(Socks5ConnectException.Stage.PROXY_CONNECT,
                    assertInstanceOf(Socks5ConnectException.class, put).getStage());

            var socketLookups = new CopyOnWriteArrayList<String>();
            MemorySocks5Peer.resolveWith(gatewayClient(proxy), (host, port, ignored, result) -> {
                socketLookups.add(host + ":" + port);
                result.failed(new ConnectException("proxy offline"));
            });
            var handshake = assertThrows(IOException.class, () -> network.connect(GATEWAY, new Silent()));
            assertNotNull(causeOf(handshake, Socks5ConnectException.class), "握手失败应能看出是代理环节");
            assertEquals(List.of("127.0.0.1:1"), socketLookups);
            assertEquals("连不上代理 127.0.0.1:1", network.proxyProblem().summary());
            for (Throwable error : List.of(sent, put, handshake)) {
                assertFalse(trace(error).contains(PASSWORD));
            }
        });
        assertTrue(output.getAll().contains("QQ 官方机器人经 SOCKS5 代理 127.0.0.1:1 访问开放平台（使用账号认证）"),
                "启用时应在启动日志里写明经哪个代理");
        assertFalse(output.getAll().contains(PASSWORD), "代理口令进了日志");
    }

    @Test
    void proxyConnectFailureNeverCallsDirectTransport() throws Exception {
        try (var direct = mockConstruction(JdkQqBotHttpTransport.class)) {
            runner(proxy("gateway", "1080", "", "")).run(context -> {
                var network = context.getBean(QqBotNetwork.class);
                var proxy = (Socks5QqBotTransport) ReflectionTestUtils.getField(network, "proxy");
                var stage = Socks5ConnectException.Stage.PROXY_CONNECT;
                failConnection(apiClient(proxy), stage, QqBotHttpTransport.ORIGIN.getHost(), () -> assertAll(
                        () -> assertEquals(stage, assertThrows(Socks5ConnectException.class,
                                () -> network.send("GET", QqBotHttpTransport.ORIGIN, Map.of(), null)).getStage()),
                        () -> {
                            int directCalls = direct.constructed().stream()
                                    .mapToInt(transport -> mockingDetails(transport).getInvocations().size()).sum();
                            assertEquals(0, directCalls, "代理连接失败后调用了直连传输");
                        }));
            });
        }
    }

    @Test
    @DisplayName("启用代理且免认证：启动日志写明免认证")
    void startupLogNamesProxyWithoutCredentials(CapturedOutput output) throws Exception {
        runner(proxy("proxy_service", "1080", "", "")).run(context -> assertNull(context.getStartupFailure()));
        assertTrue(output.getAll().contains("QQ 官方机器人经 SOCKS5 代理 proxy_service:1080 访问开放平台（免认证）"));
    }

    @ParameterizedTest
    @CsvSource({"PROXY_CONNECT,连不上代理 gateway:1080", "PROXY_AUTHENTICATION,代理拒绝了用户名或口令",
            "TARGET_CONNECT,代理连不上 QQ 开放平台"})
    @DisplayName("代理连不上、认证被拒、代理连不上开放平台：自检说明是哪一环并给建议，经代理请求成功后不再显示")
    void healthExplainsFailedStage(Socks5ConnectException.Stage stage, String summary, CapturedOutput output)
            throws Exception {
        runner(proxy("gateway", "1080", "sample", PASSWORD)).run(context -> {
            var network = context.getBean(QqBotNetwork.class);
            var proxy = (Socks5QqBotTransport) ReflectionTestUtils.getField(network, "proxy");
            var tokens = context.getBean(QqBotTokenService.class);
            var probe = context.getBean(QqBotHealthProbe.class);

            failConnection(apiClient(proxy), stage, "api.bot.qq.com", tokens::verifyConfigured);
            HealthStatus observed = probe.check();
            assertEquals(HealthStatus.Level.DOWN, observed.level());
            assertTrue(observed.summary().startsWith(summary), observed::summary);
            assertFalse(observed.advice().isBlank());
            assertEquals("unreachable", observed.reason());

            Runnable openGateway = () -> assertThrows(IOException.class, () -> network.connect(GATEWAY, new Silent()));
            if (stage == Socks5ConnectException.Stage.PROXY_AUTHENTICATION) {
                MemorySocks5Peer.assertAuthenticationCooling(gatewayClient(proxy), openGateway);
            } else {
                failConnection(gatewayClient(proxy), stage, GATEWAY.getHost(), openGateway);
            }
            assertEquals(observed, network.proxyProblem(), "长连接握手的代理故障说法应与接口一致");

            // 网关在重连时，自检写明正在重连和代理的哪一环。
            var gateway = mock(QqBotGateway.class);
            var reconnecting = HealthStatus.degraded("连接断开，正在重连（第 2 次）", "请检查本机网络，连接会自动重试");
            when(gateway.health()).thenReturn(reconnecting);
            var combined = new QqBotHealthProbe(tokens, gateway, mock(QqBotDirectory.class), Optional.empty(), network)
                    .check();
            assertEquals(HealthStatus.Level.DEGRADED, combined.level());
            assertEquals(reconnecting.summary() + "，" + observed.summary(), combined.summary());
            assertEquals(observed.advice(), combined.advice());

            // 经代理的请求成功后，代理故障的说明消失。
            var peer = new MemorySocks5Peer();
            peer.install(apiClient(proxy));
            var uri = URI.create("http://origin.invalid/check");
            var reply = CompletableFuture.supplyAsync(() -> {
                try {
                    return network.send("GET", uri, Map.of(), null);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            authenticate(peer);
            peer.assertDomain("origin.invalid", 80);
            peer.connectReply(0);
            assertTrue(peer.httpRequest("").startsWith("GET /check HTTP/1.1"));
            byte[] body = "{}".getBytes(US_ASCII);
            peer.addInput("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length
                    + "\r\nConnection: close\r\n\r\n");
            peer.addInput(ByteBuffer.wrap(body));
            assertEquals(200, reply.get(10, TimeUnit.SECONDS).status());
            assertNull(network.proxyProblem());
        });
        assertFalse(output.getAll().contains(PASSWORD), "代理口令进了日志");
    }

    @ParameterizedTest
    @CsvSource({"'',1080,'',''", "socks5://gateway,1080,'',''", "user@gateway,1080,'',''", "gateway,0,'',''",
            "gateway,65536,'',''", "gateway,x,'',''", "gateway,1080,sample,''",
            "gateway,1080,''," + PASSWORD})
    @DisplayName("启用但设置不完整或不合法：照常启动，不取令牌、不连网关、不发消息，也不直连；自检说明去「服务」改、改后重启")
    void invalidSettingsKeepQqBotOffline(String host, String port, String username, String password,
                                         CapturedOutput output) throws Exception {
        runner(proxy(host, port, username, password)).run(context -> {
            assertNull(context.getStartupFailure(), "代理设置有误不能拖垮启动");
            var network = context.getBean(QqBotNetwork.class);
            assertNull(ReflectionTestUtils.getField(network, "http"), "设置有误时不能留着直连");
            assertNull(ReflectionTestUtils.getField(network, "gateway"));
            assertNull(ReflectionTestUtils.getField(network, "proxy"));
            assertSame(QqBotNetwork.INVALID, network.configurationProblem());

            ready(context);
            ((QqBotGatewayTest.ManualScheduler) context.getBean(QqBotGatewayScheduler.class)).advance(600_000);
            var tokens = context.getBean(QqBotTokenService.class);
            assertTrue(tokens.health().summary().contains("尚待验证"), "设置有误时不该去取令牌");

            var probe = context.getBean(QqBotHealthProbe.class);
            HealthStatus health = probe.check();
            assertEquals(HealthStatus.Level.DOWN, health.level());
            assertEquals("QQ 官方机器人代理设置不完整或不合法", health.summary());
            assertTrue(health.advice().contains("「服务」") && health.advice().contains("重启"), health::advice);
            assertEquals(health, probe.connectionState().health());

            var error = assertThrows(QqBotApiException.class, () -> context.getBean(QqBotApiClient.class)
                    .request("POST", "/v2/groups/FIXTURE_GROUP/messages", JSONObject.of("content", "开播提醒")));
            assertFalse(error.deliveryUnknown());
            assertThrows(ConnectException.class, () -> network.send("POST",
                    QqBotHttpTransport.ORIGIN.resolve("/v2/groups/FIXTURE_GROUP/messages"), Map.of(), "{}"));
            assertThrows(ConnectException.class, () -> network.send(HttpRequest.newBuilder(
                    URI.create("https://upload.example.invalid/part")).timeout(Duration.ofSeconds(5)).build()));
            assertThrows(IOException.class, () -> network.connect(GATEWAY, new Silent()));
            assertEquals(health, probe.check(), "失败的请求不能把设置问题盖掉");
        });
        assertTrue(output.getAll().contains("QQ 官方机器人代理设置不完整或不合法"));
        assertFalse(output.getAll().contains(PASSWORD), "代理口令进了日志");
    }

    @Test
    @DisplayName("停机时关闭代理传输：长连接客户端和接口连接池停下，之后的请求不再发出")
    void shutdownClosesProxyTransport() throws Exception {
        var held = new AtomicReference<Socks5QqBotTransport>();
        var socket = new AtomicReference<org.eclipse.jetty.websocket.client.WebSocketClient>();
        var pool = new AtomicReference<org.eclipse.jetty.client.HttpClient>();
        runner(proxy("gateway", "1080", "sample", PASSWORD)).run(context -> {
            var proxy = (Socks5QqBotTransport) ReflectionTestUtils.getField(context.getBean(QqBotNetwork.class), "proxy");
            held.set(proxy);
            socket.set((org.eclipse.jetty.websocket.client.WebSocketClient) ReflectionTestUtils.getField(
                    ReflectionTestUtils.getField(proxy, "gateway"), "client"));
            pool.set(apiClient(proxy));
            assertTrue(socket.get().isStarted(), "启用后长连接客户端应已启动");
        });
        assertTrue(socket.get().isStopped(), "停机后代理的长连接客户端仍在运行");
        assertTrue(pool.get().isStopped(), "停机后代理的接口连接池仍在运行");
        assertThrows(ConnectException.class, () -> held.get().send("GET", QqBotHttpTransport.ORIGIN, Map.of(), null));
    }

    @Test
    @DisplayName("启用代理后，发图前下载图片仍用自己的直连客户端：不经代理、不跟随跳转、限时不变")
    void imageDownloaderKeepsItsOwnDirectClient() throws Exception {
        runner(proxy("127.0.0.1", "1", "sample", PASSWORD)).run(context -> {
            HttpClient client = context.getBean(QqBotImageDownloader.class).client();
            assertTrue(client.proxy().isEmpty(), "下载图片的客户端不该带代理");
            assertEquals(HttpClient.Redirect.NEVER, client.followRedirects(), "每一跳都要先过地址检查");
            assertEquals(Optional.of(Duration.ofSeconds(15)), client.connectTimeout());
        });
    }

    @Test
    @DisplayName("代理不通时，发图前下载图片照常直连本机服务下得到")
    void imageDownloadWorksWhileProxyIsDown() throws Exception {
        runner(proxy("127.0.0.1", "1", "sample", PASSWORD))
                .withBean(MessageImageAddressPolicy.class, () -> new MessageImageAddressPolicy(List.of("127.0.0.1/32"),
                        host -> {
                            throw new UnknownHostException(host);
                        }))
                .run(context -> {
                    var downloader = context.getBean(QqBotImageDownloader.class);
                    HttpServer server = loopbackServer();
                    try {
                        byte[] image = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};
                        server.createContext("/image.png", exchange -> {
                            exchange.sendResponseHeaders(200, image.length);
                            try (OutputStream out = exchange.getResponseBody()) {
                                out.write(image);
                            }
                        });
                        server.start();
                        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/image.png";
                        assertArrayEquals(image, downloader.download(url), "代理不通时下载图片应照常直连");
                    } finally {
                        server.stop(0);
                    }
                });
    }

    /** 本机回环端口不可用时跳过：沙箱等受限环境不许绑定端口。 */
    private static HttpServer loopbackServer() throws IOException {
        try {
            return HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127, 0, 0, 1}), 0), 0);
        } catch (IOException | SecurityException e) {
            Assumptions.assumeFalse(permissionDenied(e), "当前环境不许用本机回环端口，跳过真下载；不受限的环境里照常跑");
            throw e;
        }
    }

    private static boolean permissionDenied(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof SecurityException) return true;
            String message = current.getMessage();
            if (message != null) {
                String text = message.toLowerCase(Locale.ROOT);
                if (text.contains("operation not permitted") || text.contains("permission denied")) return true;
            }
        }
        return false;
    }

    private static org.eclipse.jetty.client.HttpClient apiClient(Socks5QqBotTransport proxy) {
        var template = (Socks5RestTemplate) ReflectionTestUtils.getField(proxy, "api");
        return (org.eclipse.jetty.client.HttpClient) ReflectionTestUtils.getField(template, "client");
    }

    private static org.eclipse.jetty.client.HttpClient gatewayClient(Socks5QqBotTransport proxy) {
        return (org.eclipse.jetty.client.HttpClient) ReflectionTestUtils.getField(
                ReflectionTestUtils.getField(proxy, "gateway"), "http");
    }

    /** 让一次请求在给定环节失败。代理主机统一为 gateway:1080，带账号认证。 */
    private static void failConnection(org.eclipse.jetty.client.HttpClient client, Socks5ConnectException.Stage stage,
                                       String target, Runnable request) throws Exception {
        if (stage == Socks5ConnectException.Stage.PROXY_CONNECT) {
            MemorySocks5Peer.resolveWith(client, (name, port, context, result) -> {
                assertEquals("gateway", name);
                result.failed(new ConnectException("proxy offline"));
            });
            request.run();
            return;
        }
        var peer = new MemorySocks5Peer();
        peer.install(client);
        var result = CompletableFuture.runAsync(request);
        if (stage == Socks5ConnectException.Stage.PROXY_AUTHENTICATION) {
            assertArrayEquals(new byte[]{5, 1, 2}, peer.frame());
            peer.reply((byte) 5, (byte) 2);
            assertEquals(1, peer.frame()[0]);
            peer.reply((byte) 1, (byte) 1);
        } else {
            authenticate(peer);
            peer.assertDomain(target, 443);
            peer.connectReply(4);
        }
        result.get(10, TimeUnit.SECONDS);
        assertEquals(List.of("gateway:1080"), peer.requestedAddresses());
    }

    /** 代理要求账号认证，用户名 sample。 */
    private static void authenticate(MemorySocks5Peer peer) throws InterruptedException {
        assertArrayEquals(new byte[]{5, 1, 2}, peer.frame());
        peer.reply((byte) 5, (byte) 2);
        byte[] login = peer.frame();
        assertEquals(1, login[0]);
        assertEquals("sample", new String(login, 2, login[1], US_ASCII));
        peer.reply((byte) 1, (byte) 0);
    }

    private static <T extends Throwable> T causeOf(Throwable error, Class<T> type) {
        var seen = new ArrayList<Throwable>();
        for (Throwable t = error; t != null && !seen.contains(t); t = t.getCause()) {
            seen.add(t);
            if (type.isInstance(t)) return type.cast(t);
        }
        return null;
    }

    private static String trace(Throwable error) {
        var text = new StringWriter();
        error.printStackTrace(new PrintWriter(text));
        return text.toString();
    }

    private static final class Silent implements QqBotWebSocketTransport.Listener {
        @Override
        public void onText(String text) {
        }

        @Override
        public void onClose(int code) {
        }

        @Override
        public void onFailure() {
        }
    }
}
