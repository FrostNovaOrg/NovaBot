package org.frostnova.nova.core.config;

import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** 控制台导航中对所有登录用户可见的链接。 */
@Slf4j
public record ConfigUiNavLink(String name, String url) {
    public static final String KEY = "novabot.core.config-ui.nav-links";
    private static final int MAX_LINKS = 8;

    public static List<ConfigUiNavLink> fromConfig(List<String> rows) {
        return parseRows(rows, false, problem -> log.warn("配置项 {} 跳过{}", KEY, problem));
    }

    public static List<String> forSave(String value) {
        return parseRows(value.lines().toList(), true, problem -> { throw new IllegalArgumentException(problem); })
                .stream().map(link -> link.name + "|" + link.url).toList();
    }

    private static List<ConfigUiNavLink> parseRows(List<String> rows, boolean skipBlank, Consumer<String> report) {
        var links = new ArrayList<ConfigUiNavLink>();
        for (int i = 0; i < rows.size(); i++) {
            String row = rows.get(i);
            if (skipBlank && row.isBlank()) continue;
            try {
                ConfigUiNavLink link = parse(row);
                if (links.size() == MAX_LINKS) {
                    throw new IllegalArgumentException("最多可填写 " + MAX_LINKS + " 条链接");
                }
                links.add(link);
            } catch (IllegalArgumentException e) {
                report.accept("第 " + (i + 1) + " 行：" + e.getMessage());
            }
        }
        return List.copyOf(links);
    }

    private static ConfigUiNavLink parse(String row) {
        int separator = row == null ? -1 : row.indexOf('|');
        if (separator < 0) {
            throw new IllegalArgumentException("请按「名字|地址」填写");
        }
        String name = row.substring(0, separator).strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 16
                || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("名字须为 1 至 16 个字，且不能含控制字符");
        }
        String url = row.substring(separator + 1).strip();
        if (url.codePointCount(0, url.length()) > 512) {
            throw new IllegalArgumentException("地址不能超过 512 个字符");
        }
        try {
            URI uri = new URI(url);
            String authority = uri.getRawAuthority();
            if (authority != null && authority.indexOf('@') < 0
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                // IPv6 地址自身的冒号在方括号内。
                int colon = authority.lastIndexOf(':');
                boolean hasPort = colon > authority.lastIndexOf(']');
                String host = hasPort ? authority.substring(0, colon) : authority;
                if (host.chars().anyMatch(character -> character > 127)) {
                    throw new IllegalArgumentException("中文域名请填转换后的 xn-- 形式");
                }
                if (uri.getHost() != null) {
                    int port = uri.getPort();
                    if (hasPort && (port < 1 || port > 65535)) {
                        throw new IllegalArgumentException("端口须为 1 至 65535 的数字");
                    }
                    return new ConfigUiNavLink(name, url);
                }
            }
        } catch (URISyntaxException ignored) {
            // 与其他无效地址使用同一条说明。
        }
        throw new IllegalArgumentException("请填写以 https:// 或 http:// 开头的完整地址，地址不能含用户名或密码");
    }
}
