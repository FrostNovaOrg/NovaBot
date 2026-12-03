package org.frostnova.nova.core.plugin.proxy;

import com.sun.net.httpserver.HttpServer;
import org.frostnova.nova.core.alert.LoopbackPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.frostnova.nova.core.plugin.proxy.WebSocketTestPeer.*;
import static org.junit.jupiter.api.Assertions.*;

class Socks5WebSocketLoopbackTest {
    @Test
    @DisplayName("代理拒绝目标时，可直达的真实监听端口收到零次请求")
    void deniedTargetGetsNoDirectRequestAtReachableOrigin() throws Exception {
        LoopbackPort.assumeAllowed();
        var requests = new AtomicInteger();
        var origin = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.sendResponseHeaders(400, -1);
            }
        });
        origin.start();
        try (var proxy = new FakeSocks5Proxy(origin.getAddress(), Map.of(), 4);
             var client = new Socks5WebSocketClient(
                     new Socks5ProxySettings("127.0.0.1", proxy.port(), null, null), TIMEOUT)) {
            var result = client.execute(new Handler(), "ws://127.0.0.1:" + origin.getAddress().getPort());
            assertTrue(failure(result).contains("SOCKS5 host unreachable"));
            assertEquals(1, proxy.targets.size());
            assertEquals(0, requests.get());
        } finally {
            origin.stop(0);
        }
    }

    @Test
    @DisplayName("公开入口能在真实 TCP 隧道认证、升级并通知断线")
    void publicClientReachesRemoteOnlyGatewayThroughAuthenticatedProxy() throws Exception {
        LoopbackPort.assumeAllowed();
        try (var origin = new ServerSocket()) {
            origin.bind(new InetSocketAddress("127.0.0.1", 0));
            origin.setSoTimeout(6000);
            var settings = Map.of("alice", "test-proxy-secret");
            try (var proxy = new FakeSocks5Proxy((InetSocketAddress) origin.getLocalSocketAddress(), settings, 0);
                 var client = new Socks5WebSocketClient(
                         new Socks5ProxySettings("127.0.0.1", proxy.port(), "alice", settings.get("alice")), TIMEOUT)) {
                var handler = new Handler();
                var opening = client.execute(handler, null, URI_WS);
                try (var socket = origin.accept()) {
                    socket.setSoTimeout(6000);
                    String request = readHeaders(socket.getInputStream());
                    socket.getOutputStream().write(switchingProtocols(request).getBytes(US_ASCII));
                    var session = opening.get(6, SECONDS);
                    assertEquals(1024 * 1024, session.getBinaryMessageSizeLimit());
                    assertEquals(1024 * 1024, session.getTextMessageSizeLimit());
                    socket.getOutputStream().write(new byte[]{(byte) 0x81, 2, 'o', 'k'});
                    assertEquals("ok", handler.message().getPayload());
                }
                assertEquals(1006, handler.closed.get(6, SECONDS).getCode());
                assertEquals(List.of("alice"), List.copyOf(proxy.users));
                assertEquals(List.of(new FakeSocks5Proxy.Target(3, DOMAIN, 80)), List.copyOf(proxy.targets));
            }
        }
    }
}
