package org.frostnova.nova.core.config;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpResponse;

import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/** 与直连模板一样，按响应头流式解码 gzip / deflate 并移除压缩长度。 */
final class DecompressedResponse implements ClientHttpResponse {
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
