package org.frostnova.nova.adapter.qqbot;

import lombok.Getter;
import lombok.Setter;
import org.frostnova.nova.core.plugin.NovaComponent;
import org.frostnova.nova.core.plugin.config.ConfigEffect;
import org.frostnova.nova.core.plugin.config.ConfigLabel;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * QQ 官方机器人去开放平台的 SOCKS5 代理。启动时读取一次，见 {@link QqBotNetwork}。
 */
@Getter
@Setter
@NovaComponent
@ConfigurationProperties(prefix = QqBotProxyProperties.PREFIX)
public class QqBotProxyProperties {
    public static final String PREFIX = "novabot.adapter.qqbot.proxy";

    /** 仅将去 QQ 开放平台的连接交给 SOCKS5 代理，发图前下载图片不经代理。代理不通时不会改为直连。修改后重启生效。 */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("QQ 官方机器人代理 · 启用 SOCKS5")
    private boolean enabled;

    /** 代理主机可填域名、容器服务名或 IP。中文域名请写成 punycode，不要加协议、端口或路径。 */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("QQ 官方机器人代理 · 主机")
    private String host = "";

    /** SOCKS5 代理监听的端口，可填 1 到 65535。 */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("QQ 官方机器人代理 · 端口")
    // 保留文本到插件初始化时再解析，手改文件写错端口也能启动控制台修正。
    private String port = "1080";

    /** 代理需要认证时填写用户名和口令。两项都留空表示代理不需要认证。 */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("QQ 官方机器人代理 · 用户名")
    private String username = "";

    /** 与代理用户名配套的口令。免认证时请将用户名和口令都留空。 */
    @ConfigEffect(ConfigEffect.Effect.RESTART)
    @ConfigLabel("QQ 官方机器人代理 · 口令")
    private String password = "";

    @Override
    public String toString() {
        return "QqBotProxyProperties[enabled=" + enabled + "]";
    }
}
