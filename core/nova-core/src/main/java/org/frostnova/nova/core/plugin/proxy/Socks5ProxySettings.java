package org.frostnova.nova.core.plugin.proxy;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** 一条 SOCKS5 路线。用户名与口令均为 null 或空串时使用免认证。 */
public record Socks5ProxySettings(String host, int port, String username, String password) {
    /** ASCII 主机名，标签内允许下划线（容器服务名常用），不含端口、路径或账号。 */
    private static final Pattern HOST_NAME = Pattern.compile(
            "(?=.{1,253}\\.?\\z)[A-Za-z0-9_](?:[A-Za-z0-9_-]{0,61}[A-Za-z0-9_])?"
                    + "(?:\\.[A-Za-z0-9_](?:[A-Za-z0-9_-]{0,61}[A-Za-z0-9_])?)*\\.?");
    private static final Pattern IPV4 = Pattern.compile("(?:(?:25[0-5]|2[0-4]\\d|[01]?\\d?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|[01]?\\d?\\d)");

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
        if (host.contains(":") || host.startsWith("[")) return ipv6Literal(host);
        if (!HOST_NAME.matcher(host).matches()) return false;
        // 只由数字和点组成时只认四段式 IPv4，"1080"、"127.1" 会被解析成意料之外的地址。
        return host.chars().anyMatch(c -> c != '.' && (c < '0' || c > '9')) || IPV4.matcher(host).matches();
    }

    /** IPv6 字面量（可带方括号）交给 URI 的语法判断。 */
    private static boolean ipv6Literal(String host) {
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
