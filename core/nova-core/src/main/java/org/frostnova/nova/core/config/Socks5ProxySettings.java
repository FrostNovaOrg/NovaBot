package org.frostnova.nova.core.config;

import java.net.URI;
import java.nio.charset.StandardCharsets;

/** 一条 SOCKS5 路线。用户名与口令均为 null 或空串时使用免认证。 */
public record Socks5ProxySettings(String host, int port, String username, String password) {
    public Socks5ProxySettings {
        if (!validHost(host)) {
            throw new IllegalArgumentException("Invalid SOCKS5 proxy host");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid SOCKS5 proxy port");
        }
        username = emptyToNull(username);
        password = emptyToNull(password);
        if ((username == null) != (password == null)) {
            throw new IllegalArgumentException("SOCKS5 username and password must be supplied together");
        }
        // RFC 1929 中两个长度字段各占一个字节。
        if (username != null && (username.getBytes(StandardCharsets.UTF_8).length > 255
                || password.getBytes(StandardCharsets.UTF_8).length > 255)) {
            throw new IllegalArgumentException("SOCKS5 credentials must each fit in 255 bytes");
        }
    }

    private static boolean validHost(String host) {
        if (host == null || host.isBlank()) return false;
        String authority = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        try {
            return authority.equals(URI.create("http://" + authority).getHost());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    @Override
    public String toString() {
        return "Socks5ProxySettings[host=" + host + ", port=" + port + "]";
    }
}
