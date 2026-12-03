package org.frostnova.nova.core.plugin.proxy;

import org.eclipse.jetty.util.ExceptionUtil;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.StreamingHttpOutputMessage;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JettyClientHttpRequestFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** Spring 的 Jetty 请求体只能写一次。重定向时用拦截器拿到的原始字节重发，整趟共用读限时。 */
final class ProxyRedirects implements ClientHttpRequestInterceptor {
    private static final int MAX_ATTEMPTS = 5;
    private final Socks5HttpClient client;
    private final Duration readTimeout;
    private final boolean followRedirects;

    ProxyRedirects(Socks5HttpClient client, Duration readTimeout, boolean followRedirects) {
        this.followRedirects = followRedirects;
        this.client = client;
        this.readTimeout = readTimeout;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        long start = System.nanoTime();
        URI uri = request.getURI();
        HttpMethod method = request.getMethod();
        request.getHeaders().putIfAbsent(HttpHeaders.ACCEPT_ENCODING, List.of("gzip, deflate"));
        HttpHeaders headers = request.getHeaders();
        var response = execution.execute(request, body);
        for (int attempt = 1; followRedirects && attempt < MAX_ATTEMPTS; attempt++) {
            URI target;
            int status;
            try {
                status = response.getStatusCode().value();
                target = redirectTarget(uri, status, response.getHeaders().getFirst(HttpHeaders.LOCATION));
                if (target == null) break;
            } catch (IOException | RuntimeException e) {
                response.close();
                throw e;
            }
            response.close();
            if (attempt == 1) headers = HttpHeaders.copyOf(headers);
            if (!sameOrigin(uri, target)) {
                headers.remove(HttpHeaders.AUTHORIZATION);
                headers.remove(HttpHeaders.PROXY_AUTHORIZATION);
                headers.remove(HttpHeaders.COOKIE);
                headers.remove(HttpHeaders.HOST);
            }
            if (status == 303 || ((status == 301 || status == 302) && HttpMethod.POST.equals(method))) {
                method = HttpMethod.GET;
                body = new byte[0];
                headers.remove(HttpHeaders.CONTENT_LENGTH);
                headers.remove(HttpHeaders.CONTENT_TYPE);
            }
            uri = target;
            long remaining = readTimeout.minusNanos(System.nanoTime() - start).toMillis();
            if (remaining <= 0) throw new HttpTimeoutException("Request timed out during redirect");
            var factory = new JettyClientHttpRequestFactory(client);
            factory.setReadTimeout(remaining);
            var next = factory.createRequest(uri, method);
            next.getHeaders().addAll(headers);
            if (body.length > 0) ((StreamingHttpOutputMessage) next).setBody(body);
            try {
                response = next.execute();
            } catch (IOException failure) {
                if (!ExceptionUtil.hasAssociated(failure, Socks5ConnectException.class)) throw failure;
                // 首跳已有响应，下一跳的建连错误不能让整次调用被当作未发送。
                throw new IOException("Connection failed during redirect: " + failure.getMessage());
            }
        }
        return DecompressedResponse.decode(response);
    }

    static URI redirectTarget(URI from, int status, String location) {
        if (location == null || !(status == 301 || status == 302 || status == 303 || status == 307 || status == 308)) {
            return null;
        }
        URI target = from.resolve(location);
        String scheme = target.getScheme();
        return ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme)
                && "http".equalsIgnoreCase(from.getScheme())) ? target : null;
    }

    private static boolean sameOrigin(URI from, URI to) {
        return from.getScheme().equalsIgnoreCase(to.getScheme()) && from.getHost().equalsIgnoreCase(to.getHost())
                && effectivePort(from) == effectivePort(to);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() != -1) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    /** 与直连模板一样，按响应头流式解码 gzip / deflate 并移除压缩长度。 */
    private static final class DecompressedResponse implements ClientHttpResponse {
        private final ClientHttpResponse response;
        private final HttpHeaders headers;
        private final boolean gzip;
        private InputStream decoded;

        static ClientHttpResponse decode(ClientHttpResponse response) {
            String encoding = response.getHeaders().getFirst(HttpHeaders.CONTENT_ENCODING);
            if ("gzip".equalsIgnoreCase(encoding)) return new DecompressedResponse(response, true);
            if ("deflate".equalsIgnoreCase(encoding)) return new DecompressedResponse(response, false);
            return response;
        }

        private DecompressedResponse(ClientHttpResponse response, boolean gzip) {
            this.response = response;
            this.gzip = gzip;
            this.headers = HttpHeaders.copyOf(response.getHeaders());
            headers.remove(HttpHeaders.CONTENT_ENCODING);
            headers.remove(HttpHeaders.CONTENT_LENGTH);
        }

        @Override
        public InputStream getBody() throws IOException {
            if (decoded == null) {
                var source = new PushbackInputStream(response.getBody());
                int first = source.read();
                if (first < 0) {
                    decoded = source;
                } else {
                    source.unread(first);
                    decoded = gzip ? new GZIPInputStream(source) : new InflaterInputStream(source);
                }
            }
            return decoded;
        }

        @Override
        public HttpStatusCode getStatusCode() throws IOException {
            return response.getStatusCode();
        }

        @Override
        public String getStatusText() throws IOException {
            return response.getStatusText();
        }

        @Override
        public HttpHeaders getHeaders() {
            return headers;
        }

        @Override
        public void close() {
            try {
                if (decoded != null) decoded.close();
            } catch (IOException ignored) {
                // 响应已交还，继续释放底层连接。
            } finally {
                response.close();
            }
        }
    }
}
