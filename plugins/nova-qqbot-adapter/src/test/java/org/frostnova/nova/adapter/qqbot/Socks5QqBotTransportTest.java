package org.frostnova.nova.adapter.qqbot;

import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.plugin.proxy.Socks5ConnectException;
import org.frostnova.nova.core.plugin.proxy.Socks5ProxySettings;
import org.frostnova.nova.core.plugin.proxy.Socks5RestTemplate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.mock.http.client.MockClientHttpResponse;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.WebSocketClient;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 走 SOCKS5 代理的 HTTP 传输。
 * <p>
 * 模板由正式代码经核心建好（不跟随跳转、照常回包），测试只把模板最底层经代理收发的那一层换成替身：
 * 替身记下交到这一层的请求，按 Spring 的 Jetty 请求在各种失败下抛出的形状回包或抛出。
 * 代理连不上的情形不占端口，直接对着连不上的代理真跑。
 */
class Socks5QqBotTransportTest {
    private static final String PROXY_PASSWORD = "fixture-proxy-pass";
    private static final Socks5ProxySettings PROXY =
            new Socks5ProxySettings("proxy.invalid", 1080, "fixture-proxy-user", PROXY_PASSWORD);
    /** 本机 1 号端口：连接被拒或被环境禁止，都发生在向代理发出任何字节之前。 */
    private static final Socks5ProxySettings UNREACHABLE_PROXY =
            new Socks5ProxySettings("127.0.0.1", 1, "fixture-proxy-user", PROXY_PASSWORD);
    private static final URI MESSAGES = URI.create("https://api.bot.qq.com/v2/groups/FIXTURE_GROUP/messages");
    private static final String APP_ID = "12345678";
    private static final String SECRET = "fixture-qqbot-secret";
    private static final String TOKEN = "fixture-qqbot-token";

    @TempDir
    Path dataDirectory;

    private final Wire wire = new Wire();
    private final List<Built> templates = new CopyOnWriteArrayList<>();
    private final ClosableGateway gateway = new ClosableGateway();

    private Socks5QqBotTransport transport() throws IOException {
        return new Socks5QqBotTransport(PROXY, Socks5QqBotTransport.CONNECT_TIMEOUT,
                Socks5QqBotTransport.REQUEST_TIMEOUT, Socks5QqBotTransport.HANDSHAKE_TIMEOUT, (template, timeout) -> {
            templates.add(new Built(template, timeout));
            template.setRequestFactory(wire);
        }, (proxy, handshake) -> gateway);
    }

    private QqBotApiClient api(QqBotHttpTransport transport) {
        var settings = new QqBotSettings(dataDirectory);
        settings.save(APP_ID, SECRET);
        QqBotHttpTransport tokenEndpoint = (method, uri, headers, body) -> new QqBotHttpTransport.Response(200,
                JSONObject.of("access_token", TOKEN, "expires_in", 7200).toJSONString());
        return new QqBotApiClient(transport, new QqBotTokenService(settings, tokenEndpoint));
    }

    private static JSONObject groupMessage() {
        return JSONObject.of("content", "开播提醒", "msg_type", 0);
    }

    // ---- 代理连不上 ----

    @Test
    @DisplayName("代理连不上：群消息判为没发出，不报成可能已送达")
    void unreachableProxyReportsGroupMessageAsNotSent() throws Exception {
        try (var transport = new Socks5QqBotTransport(UNREACHABLE_PROXY)) {
            var direct = assertThrows(IOException.class, () -> transport.send("POST", MESSAGES,
                    Map.of("Content-Type", "application/json"), groupMessage().toJSONString()));
            assertInstanceOf(Socks5ConnectException.class, direct, "上层只认抛出的异常本身是不是 ConnectException");
            assertFalse(trace(direct).contains(PROXY_PASSWORD));

            var error = assertThrows(QqBotApiException.class,
                    () -> api(transport).request("POST", "/v2/groups/FIXTURE_GROUP/messages", groupMessage()));
            assertFalse(error.deliveryUnknown(), "没发出的消息被当成可能已送达，就不会再补发");
            assertEquals(0, error.httpStatus());
        }
    }

    @Test
    @DisplayName("代理连不上：分片上传和网关长连接同样在建连阶段失败，口令不进报错")
    void unreachableProxyFailsUploadAndGatewayBeforeSending() throws Exception {
        try (var transport = new Socks5QqBotTransport(UNREACHABLE_PROXY)) {
            var upload = HttpRequest.newBuilder(URI.create("https://upload.example.invalid/part?sign=a%2Fb"))
                    .timeout(Duration.ofSeconds(5)).PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[]{1, 2, 3}))
                    .build();
            var put = assertThrows(IOException.class, () -> transport.send(upload));
            assertInstanceOf(Socks5ConnectException.class, put);
            assertFalse(trace(put).contains(PROXY_PASSWORD));

            var events = new CopyOnWriteArrayList<String>();
            var handshake = assertThrows(IOException.class, () -> transport.connect(
                    URI.create("wss://gateway.example.invalid/websocket"), new QqBotWebSocketTransport.Listener() {
                        @Override
                        public void onText(String text) {
                            events.add(text);
                        }

                        @Override
                        public void onClose(int code) {
                            events.add("close " + code);
                        }

                        @Override
                        public void onFailure() {
                            events.add("failure");
                        }
                    }));
            assertNotNull(causeOf(handshake, Socks5ConnectException.class), "代理环节的失败应留在 cause 里");
            assertFalse(trace(handshake).contains(PROXY_PASSWORD));
            assertEquals(List.of(), events, "握手没成功就不该有连接事件");
        }
    }

    // ---- 请求原样经代理发出，回包原样交回 ----

    @Test
    @DisplayName("接口请求：方法、地址、请求头和 UTF-8 正文原样交给代理那一层，回包读完按 UTF-8 交回")
    void apiRequestReachesProxyLayerUnchanged() throws Exception {
        String body = "{\"content\":\"开播啦 🎉 ü\",\"msg_type\":0}";
        wire.reply = request -> new MockClientHttpResponse("{\"id\":\"消息号\"}".getBytes(StandardCharsets.UTF_8), 200);
        try (var transport = transport()) {
            var response = transport.send("POST", MESSAGES, Map.of("Authorization", "QQBot " + TOKEN,
                    "Content-Type", "application/json", "X-Union-Appid", APP_ID), body);

            assertEquals(new QqBotHttpTransport.Response(200, "{\"id\":\"消息号\"}"), response);
            var sent = wire.only();
            assertEquals(HttpMethod.POST, sent.getMethod());
            assertEquals(MESSAGES, sent.getURI());
            assertEquals(List.of("QQBot " + TOKEN), sent.getHeaders().get("Authorization"));
            assertEquals(List.of("application/json"), sent.getHeaders().get("Content-Type"));
            assertEquals(List.of(APP_ID), sent.getHeaders().get("X-Union-Appid"));
            byte[] utf8 = body.getBytes(StandardCharsets.UTF_8);
            assertArrayEquals(utf8, sent.getBodyAsBytes());
            assertEquals(utf8.length, sent.getHeaders().getContentLength());
            assertEquals(Duration.ofSeconds(20), templates.get(0).timeout(), "整次限时与直连实现一致");
        }
    }

    @Test
    @DisplayName("没有正文的 GET 不带请求体")
    void requestWithoutBodySendsNoBytes() throws Exception {
        try (var transport = transport()) {
            assertEquals(200, transport.send("GET", URI.create("https://api.bot.qq.com/gateway/bot"),
                    Map.of("Authorization", "QQBot " + TOKEN), null).status());
            assertEquals(0, wire.only().getBodyAsBytes().length);
            assertEquals(HttpMethod.GET, wire.only().getMethod());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 302, 303, 307, 308})
    @DisplayName("开了代理也不跟随跳转：3xx 原样交回，授权头不会被带到跳转目标")
    void redirectIsReturnedAndNeverFollowed(int status) throws Exception {
        wire.reply = request -> {
            var moved = new MockClientHttpResponse("moved".getBytes(StandardCharsets.UTF_8), status);
            moved.getHeaders().setLocation(URI.create("https://elsewhere.example.invalid/collect"));
            return moved;
        };
        try (var transport = transport()) {
            var response = transport.send("POST", MESSAGES, Map.of("Authorization", "QQBot " + TOKEN), "{}");

            assertEquals(new QqBotHttpTransport.Response(status, "moved"), response);
            assertEquals(1, wire.requests.size(), "跟随跳转会把请求再发一次");
            assertEquals("api.bot.qq.com", wire.only().getURI().getHost());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 404, 429, 500, 503})
    @DisplayName("4xx、5xx 照常作为回包返回，不抛异常")
    void errorStatusIsAResponse(int status) throws Exception {
        wire.reply = request -> new MockClientHttpResponse("{\"code\":11241}".getBytes(StandardCharsets.UTF_8), status);
        try (var transport = transport()) {
            assertEquals(new QqBotHttpTransport.Response(status, "{\"code\":11241}"),
                    transport.send("POST", MESSAGES, Map.of(), "{}"));
        }
    }

    @Test
    @DisplayName("分片上传：地址、方法、请求头和字节体原样经代理发出，整次限时取请求自带的值")
    void multipartPutReachesProxyLayerUnchanged() throws Exception {
        byte[] file = new byte[96 * 1024];
        new Random(7).nextBytes(file);
        file[40_000] = (byte) 0xC3;
        file[40_001] = (byte) 0x28;  // 不是合法的 UTF-8，按字符串转一遍就会变样
        int offset = 32 * 1024;
        int size = 48 * 1024 + 5;
        URI part = URI.create("https://upload.example.invalid/bucket/part-2?sign=a%2Fb%3D&expires=1700000000");
        var request = HttpRequest.newBuilder(part).timeout(Duration.ofMillis(45_678))
                .header("X-Meta", "first").header("X-Meta", "second")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(file, offset, size)).build();
        wire.reply = sent -> new MockClientHttpResponse(new byte[0], 200);
        try (var transport = transport()) {
            assertEquals(new QqBotHttpTransport.Response(200, ""), transport.send(request));

            var sent = wire.only();
            assertEquals(HttpMethod.PUT, sent.getMethod());
            assertEquals(part, sent.getURI());
            assertEquals("sign=a%2Fb%3D&expires=1700000000", sent.getURI().getRawQuery());
            assertEquals(List.of("first", "second"), sent.getHeaders().get("X-Meta"));
            assertNull(sent.getHeaders().get(HttpHeaders.AUTHORIZATION), "预签名地址不该带上别的授权");
            assertNull(sent.getHeaders().get(HttpHeaders.CONTENT_TYPE));
            assertEquals(size, sent.getHeaders().getContentLength());
            byte[] expected = new byte[size];
            System.arraycopy(file, offset, expected, 0, size);
            assertArrayEquals(expected, sent.getBodyAsBytes());

            assertEquals(2, templates.size(), "分片上传按自己的限时另开模板");
            assertEquals(Duration.ofMillis(45_678), templates.get(1).timeout());
            assertClosed(templates.get(1).template(), "上传用的模板用完就关");
        }
    }

    @Test
    @DisplayName("分片上传的回包读完才返回，失败状态码照常交回")
    void multipartPutReturnsStatusAndBody() throws Exception {
        wire.reply = sent -> new MockClientHttpResponse("<Error>SignatureDoesNotMatch</Error>"
                .getBytes(StandardCharsets.UTF_8), 403);
        var request = HttpRequest.newBuilder(URI.create("https://upload.example.invalid/part"))
                .timeout(Duration.ofSeconds(60)).PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[]{9})).build();
        try (var transport = transport()) {
            assertEquals(new QqBotHttpTransport.Response(403, "<Error>SignatureDoesNotMatch</Error>"),
                    transport.send(request));
        }
    }

    // ---- 失败分类：没发出 / 可能已送达 ----

    @Test
    @DisplayName("建连失败的原异常被解开后直接抛出，上层判为没发出")
    void connectFailureIsThrownItself() throws Exception {
        Socks5ConnectException refused = realConnectFailure();
        assertFalse(refused.isTimedOut());
        wire.reply = request -> {
            throw refused;
        };
        try (var transport = transport()) {
            var thrown = assertThrows(Socks5ConnectException.class, () -> transport.send("POST", MESSAGES, Map.of(), "{}"));
            assertSame(refused, thrown);

            var error = assertThrows(QqBotApiException.class,
                    () -> api(transport).request("POST", "/v2/groups/FIXTURE_GROUP/messages", groupMessage()));
            assertFalse(error.deliveryUnknown());
        }
    }

    @Test
    @DisplayName("建连阶段超时（核心标为超时的建连失败）仍判为没发出，不当成已发出后的超时")
    void timedOutConnectFailureStaysNotSent() throws Exception {
        Socks5ConnectException stalled = timedOutConnectFailure();
        assertTrue(stalled.isTimedOut());
        wire.reply = request -> {
            throw stalled;
        };
        try (var transport = transport()) {
            var thrown = assertThrows(IOException.class, () -> transport.send("POST", MESSAGES, Map.of(), "{}"));
            assertSame(stalled, thrown, "超时的建连失败若被改成 HttpTimeoutException，上层会当成可能已送达");

            var outcome = new AtomicReference<QqBotApiClient.GroupQueryOutcome>();
            assertThrows(QqBotApiException.class, () -> api(transport).queryGroup(
                    "/v2/groups/FIXTURE_GROUP/members", APP_ID, outcome::set));
            assertEquals(QqBotApiClient.GroupQueryOutcome.UNREACHABLE, outcome.get());

            var upload = HttpRequest.newBuilder(URI.create("https://upload.example.invalid/part"))
                    .timeout(Duration.ofSeconds(1)).PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[]{1})).build();
            assertSame(stalled, assertThrows(IOException.class, () -> transport.send(upload)));
        }
    }

    @Test
    @DisplayName("请求发出后整次限时到：抛 HttpTimeoutException，上层判为可能已送达、不重发")
    void timeoutAfterSendingIsPossiblyDelivered() throws Exception {
        // Jetty 的整次限时以 TimeoutException 结束请求，Spring 把它包成普通 IOException。
        wire.reply = request -> {
            var elapsed = new TimeoutException("Total timeout 20000 ms elapsed");
            throw new IOException(elapsed.getMessage(), elapsed);
        };
        try (var transport = transport()) {
            assertInstanceOf(HttpTimeoutException.class,
                    assertThrows(IOException.class, () -> transport.send("POST", MESSAGES, Map.of(), "{}")));

            var error = assertThrows(QqBotApiException.class,
                    () -> api(transport).request("POST", "/v2/groups/FIXTURE_GROUP/messages", groupMessage()));
            assertTrue(error.deliveryUnknown(), "已发出的消息被报成没发出，上层补发就会重复");

            var outcome = new AtomicReference<QqBotApiClient.GroupQueryOutcome>();
            assertThrows(QqBotApiException.class, () -> api(transport).queryGroup(
                    "/v2/groups/FIXTURE_GROUP/members", APP_ID, outcome::set));
            assertEquals(QqBotApiClient.GroupQueryOutcome.TIMED_OUT, outcome.get());
        }
    }

    @Test
    @DisplayName("读回包时整次限时到：同样抛 HttpTimeoutException")
    void timeoutWhileReadingBodyIsPossiblyDelivered() throws Exception {
        wire.reply = request -> new MockClientHttpResponse(new InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException(new TimeoutException("Total timeout 20000 ms elapsed"));
            }
        }, 200);
        try (var transport = transport()) {
            assertInstanceOf(HttpTimeoutException.class,
                    assertThrows(IOException.class, () -> transport.send("POST", MESSAGES, Map.of(), "{}")));
        }
    }

    @Test
    @DisplayName("请求发出后连接中断：抛普通 IOException，不是 ConnectException，上层判为可能已送达")
    void connectionLostAfterSendingIsPossiblyDelivered() throws Exception {
        wire.reply = request -> {
            throw new EOFException("HttpConnectionOverHTTP closed");
        };
        try (var transport = transport()) {
            var thrown = assertThrows(IOException.class, () -> transport.send("POST", MESSAGES, Map.of(), "{}"));
            assertFalse(thrown instanceof ConnectException);
            assertFalse(thrown instanceof HttpTimeoutException);

            var error = assertThrows(QqBotApiException.class,
                    () -> api(transport).request("POST", "/v2/groups/FIXTURE_GROUP/messages", groupMessage()));
            assertTrue(error.deliveryUnknown());

            var outcome = new AtomicReference<QqBotApiClient.GroupQueryOutcome>();
            assertThrows(QqBotApiException.class, () -> api(transport).queryGroup(
                    "/v2/groups/FIXTURE_GROUP/members", APP_ID, outcome::set));
            assertEquals(QqBotApiClient.GroupQueryOutcome.NO_REPLY, outcome.get());
        }
    }

    @Test
    @DisplayName("分片上传发出后失败的报错不带签名地址")
    void uploadFailureDoesNotCarryPresignedAddress() throws Exception {
        wire.reply = request -> {
            throw new EOFException("HttpConnectionOverHTTP closed");
        };
        var request = HttpRequest.newBuilder(URI.create("https://upload.example.invalid/part?sign=fixture-signature"))
                .timeout(Duration.ofSeconds(60)).PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[]{1})).build();
        try (var transport = transport()) {
            var thrown = assertThrows(IOException.class, () -> transport.send(request));
            assertFalse(trace(thrown).contains("fixture-signature"));
        }
    }

    @Test
    @DisplayName("等待回包时被中断：抛 InterruptedException 并清掉中断标记")
    void interruptedWaitIsReportedAsInterruption() throws Exception {
        // Spring 在等待被中断时重新设置中断标记，再抛普通 IOException。
        wire.reply = request -> {
            Thread.currentThread().interrupt();
            throw new IOException("Request was interrupted: null", new InterruptedException());
        };
        try (var transport = transport()) {
            assertThrows(InterruptedException.class, () -> transport.send("POST", MESSAGES, Map.of(), "{}"));
            assertFalse(Thread.interrupted());
        }
    }

    @Test
    @DisplayName("口令出现在下层异常里时，抛出的异常不带这条异常链")
    void passwordNeverLeavesThroughThrownErrors() throws Exception {
        wire.reply = request -> {
            throw new IOException("relay refused credentials " + PROXY_PASSWORD);
        };
        try (var transport = transport()) {
            assertFalse(trace(assertThrows(IOException.class,
                    () -> transport.send("POST", MESSAGES, Map.of(), "{}"))).contains(PROXY_PASSWORD));
            assertFalse(transport.toString().contains(PROXY_PASSWORD));
            assertTrue(transport.toString().contains("proxy.invalid:1080"));
        }
    }

    // ---- 关闭 ----

    @Test
    @DisplayName("关闭后释放模板和长连接客户端，之后的请求判为没发出")
    void closeReleasesClientsAndLaterRequestsAreNotSent() throws Exception {
        var transport = transport();
        transport.close();
        transport.close();

        assertClosed(templates.get(0).template(), "关闭传输应释放 HTTP 模板");
        assertEquals(1, gateway.closes, "关闭传输应关闭长连接客户端，且只关一次");
        assertInstanceOf(ConnectException.class,
                assertThrows(IOException.class, () -> transport.send("POST", MESSAGES, Map.of(), "{}")));
        var upload = HttpRequest.newBuilder(URI.create("https://upload.example.invalid/part"))
                .timeout(Duration.ofSeconds(1)).PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[]{1})).build();
        assertInstanceOf(ConnectException.class, assertThrows(IOException.class, () -> transport.send(upload)));
        assertEquals(List.of(), wire.requests);
    }

    // ---- 夹具 ----

    private static Socks5ConnectException realConnectFailure() throws IOException {
        try (var transport = new Socks5QqBotTransport(UNREACHABLE_PROXY)) {
            return assertThrows(Socks5ConnectException.class, () -> transport.send("GET", MESSAGES, Map.of(), null));
        }
    }

    /** 核心只在代理迟迟不答时标记超时，造出这种代理要占本机端口；这里按核心的构造方式直接造。 */
    private static Socks5ConnectException timedOutConnectFailure() throws Exception {
        var constructor = Socks5ConnectException.class.getDeclaredConstructor(
                Socks5ConnectException.Stage.class, Socks5ProxySettings.class, Throwable.class);
        constructor.setAccessible(true);
        return constructor.newInstance(Socks5ConnectException.Stage.TARGET_CONNECT, PROXY,
                new TimeoutException("connection timed out"));
    }

    private static void assertClosed(Socks5RestTemplate template, String message) {
        assertThrows(IllegalStateException.class, () -> template.withTimeout(Duration.ofSeconds(1)), message);
    }

    private static <T extends Throwable> T causeOf(Throwable error, Class<T> type) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (type.isInstance(t)) return type.cast(t);
        }
        return null;
    }

    static String trace(Throwable error) {
        var text = new StringWriter();
        error.printStackTrace(new PrintWriter(text));
        return text.toString();
    }

    private record Built(Socks5RestTemplate template, Duration timeout) {
    }

    /** 顶替模板里经代理收发的那一层：记下交到这里的请求，按脚本回包或抛出。 */
    private static final class Wire implements ClientHttpRequestFactory {
        final List<MockClientHttpRequest> requests = new CopyOnWriteArrayList<>();
        volatile Reply reply = request -> new MockClientHttpResponse(new byte[0], 200);

        @Override
        public ClientHttpRequest createRequest(URI uri, HttpMethod method) {
            var request = new MockClientHttpRequest(method, uri) {
                @Override
                protected ClientHttpResponse executeInternal() throws IOException {
                    return reply.answer(this);
                }
            };
            requests.add(request);
            return request;
        }

        MockClientHttpRequest only() {
            assertEquals(1, requests.size());
            return requests.get(0);
        }
    }

    @FunctionalInterface
    private interface Reply {
        ClientHttpResponse answer(MockClientHttpRequest request) throws IOException;
    }

    /** HTTP 用例用不到长连接，只核对它随传输一起关闭。 */
    private static final class ClosableGateway implements WebSocketClient, AutoCloseable {
        volatile int closes;

        @Override
        public CompletableFuture<WebSocketSession> execute(WebSocketHandler handler, String uriTemplate,
                                                           Object... uriVariables) {
            throw new AssertionError("HTTP 用例不建长连接");
        }

        @Override
        public CompletableFuture<WebSocketSession> execute(WebSocketHandler handler, WebSocketHttpHeaders headers,
                                                           URI uri) {
            throw new AssertionError("HTTP 用例不建长连接");
        }

        @Override
        public synchronized void close() {
            closes++;
        }
    }
}
