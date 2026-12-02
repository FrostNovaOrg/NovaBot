package org.frostnova.nova.core.config;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.StreamingHttpOutputMessage;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JettyClientHttpRequestFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;

/** Spring 的 Jetty 请求体只能写一次。重定向时用拦截器拿到的原始字节重发，整趟共用读限时。 */
final class ProxyRedirects implements ClientHttpRequestInterceptor {
    private static final int MAX_ATTEMPTS = 5;
    private final Socks5HttpClient client;
    private final Duration readTimeout;

    ProxyRedirects(Socks5HttpClient client, Duration readTimeout) {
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
        for (int attempt = 1; attempt < MAX_ATTEMPTS; attempt++) {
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
            response = next.execute();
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
}
