package org.frostnova.nova.core.plugin.proxy;

import org.frostnova.nova.core.config.RestTemplateConfig;
import org.frostnova.nova.core.properties.LogProperties;
import org.frostnova.nova.core.util.HttpUtil;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class Socks5RestTemplateTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(4);
    private static final String PASSWORD = "test-proxy-password";

    @Test
    void validatesEndpointAndCredentialPairWithoutPrintingPassword() {
        for (String host : new String[]{null, "", "  ", "host:1080", "http://host", "user@host"}) {
            assertInvalid(host, 1080, "alice", PASSWORD);
        }
        assertInvalid("localhost", 0, "alice", PASSWORD);
        assertInvalid("localhost", 65536, "alice", PASSWORD);
        assertInvalid("localhost", 1080, null, PASSWORD);
        assertInvalid("localhost", 1080, "alice", "");
        assertInvalid("localhost", 1080, "名".repeat(86), PASSWORD);
        assertInvalid("localhost", 1080, "alice", PASSWORD.repeat(16));
        assertDoesNotThrow(() -> new Socks5ProxySettings("::1", 65535, "名".repeat(85), PASSWORD));
        assertDoesNotThrow(() -> new Socks5ProxySettings("localhost", 1, "", null));
        assertFalse(new Socks5ProxySettings("localhost", 1080, "alice", PASSWORD).toString().contains(PASSWORD));
    }

    @Test
    void proxyHostAcceptsServiceNamesButNotUrlParts() {
        for (String host : new String[]{"socks_proxy", "proxy-1.internal", "_socks._tcp.Example.", "127.0.0.1",
                "::1", "[::1]", "2001:db8::1", "[2001:db8::1]"}) {
            assertEquals(host, new Socks5ProxySettings(host, 1080, null, null).host());
        }
        for (String host : new String[]{" socks_proxy", "socks_proxy ", "socks proxy", "socks_proxy\n", "socks\u0000proxy",
                "socks5://socks_proxy", "socks_proxy:1080", "[::1]:1080", "socks_proxy/path", "alice@socks_proxy",
                "alice:pw@socks_proxy", "socks_proxy?x", "socks_proxy#x", "代理.example", "xn--bcher-kva.exämple",
                "-proxy", "proxy-", "proxy..internal", ".proxy", "1080", "127.1", "256.0.0.1"}) {
            assertInvalid(host, 1080, null, null);
        }
        assertDoesNotThrow(() -> new Socks5ProxySettings("xn--bcher-kva.example", 1080, null, null));
    }

    private void assertInvalid(String host, int port, String user, String password) {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> new Socks5ProxySettings(host, port, user, password));
        assertFalse(failure.toString().contains(PASSWORD));
    }

    @Test
    void passesCallerEncodingAndDecodesBothFormats() throws Exception {
        try (var client = Socks5RestTemplate.buildProxyTemplate(
                new Socks5ProxySettings("localhost", 1080, null, ""), TIMEOUT, TIMEOUT)) {
            var server = MockRestServiceServer.bindTo(client).build();
            var headers = new HttpHeaders();
            headers.set(HttpHeaders.ACCEPT_ENCODING, "deflate");
            for (String encoding : new String[]{"gzip", "deflate"}) {
                byte[] bytes = compressed(encoding);
                server.expect(requestTo("http://origin.invalid/" + encoding))
                        .andExpect(header(HttpHeaders.ACCEPT_ENCODING, encoding.equals("gzip") ? "gzip, deflate" : "deflate"))
                        .andRespond(withSuccess().body(bytes).header(HttpHeaders.CONTENT_ENCODING, encoding)
                                .header(HttpHeaders.CONTENT_LENGTH, Integer.toString(bytes.length)));
            }
            for (String encoding : new String[]{"gzip", "deflate"}) {
                var response = client.exchange("http://origin.invalid/" + encoding, HttpMethod.GET,
                        encoding.equals("gzip") ? HttpEntity.EMPTY : new HttpEntity<>(headers), String.class);
                assertEquals("proxied", response.getBody());
                assertFalse(response.getHeaders().containsHeader(HttpHeaders.CONTENT_ENCODING));
                assertEquals(-1, response.getHeaders().getContentLength());
            }
            server.verify();
        }
    }

    static byte[] compressed(String encoding) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (var stream = encoding.equals("gzip") ? new GZIPOutputStream(bytes) : new DeflaterOutputStream(bytes)) {
            stream.write("proxied".getBytes(UTF_8));
        }
        return bytes.toByteArray();
    }

    @Test
    void timedHttpUtilReadsUseTheOwnedProxyPool() throws Exception {
        var settings = new Socks5ProxySettings("localhost", 1080, null, null);
        var root = Socks5RestTemplate.buildProxyTemplate(settings, TIMEOUT, TIMEOUT);
        Duration shorter = Duration.ofSeconds(1);
        var timed = root.withTimeout(shorter);
        try (root) {
            assertInstanceOf(Socks5RestTemplate.class, timed);
            assertSame(timed, root.withTimeout(shorter));
            var server = MockRestServiceServer.bindTo(timed).build();
            var http = new HttpUtil(null, root, new LogProperties());
            String url = "http://origin.invalid/image";
            byte[] bytes = {1, 2, 3};
            for (int i = 0; i < 2; i++) {
                server.expect(requestTo(url)).andRespond(withSuccess(bytes, MediaType.IMAGE_PNG));
            }
            assertArrayEquals(bytes, http.getBytes(url, Map.of(), shorter));
            assertArrayEquals(bytes, http.getImageBytes(url, Map.of(), shorter, 10).orElseThrow().bytes());
            server.verify();
        }
        assertThrows(IllegalStateException.class, () -> root.withTimeout(shorter));
        assertThrows(IllegalStateException.class, () -> ((Socks5RestTemplate) timed).withTimeout(shorter));
        var failure = assertThrows(ResourceAccessException.class,
                () -> root.getForObject("http://origin.invalid", String.class));
        assertTrue(failure.getMessage().contains("closed"));
    }

    @Test
    void originalFactoryStillUsesJdkClient() {
        assertInstanceOf(JdkClientHttpRequestFactory.class,
                RestTemplateConfig.buildTemplate(TIMEOUT, TIMEOUT).getRequestFactory());
    }
}
