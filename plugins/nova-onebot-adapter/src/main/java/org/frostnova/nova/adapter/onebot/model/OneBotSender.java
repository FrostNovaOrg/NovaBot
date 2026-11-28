package org.frostnova.nova.adapter.onebot.model;

import org.frostnova.nova.core.plugin.config.ConfigLevel;
import lombok.Getter;
import lombok.Setter;

/**
 * OneBot 推送平台信息
 */
@Getter
@Setter
public class OneBotSender {
    /**
     * 名称
     */
    private String name;

    /**
     * 开放推送接口地址，用于设置多机器人推送，例如：/send
     */
    private String api;

    /**
     * 本推送接口的访问 Token，调用方需通过 Authorization: Bearer &lt;token&gt; 请求头携带
     * <p>
     * 留空时 NovaBot 会在启动时自动生成一个高强度随机 Token 并注册给核心，
     * 默认的本机部署无需任何配置即可安全运行；需要由外部程序调用推送接口时，在此显式设置。
     */
    private String apiToken;

    /**
     * 是否启用 Websocket
     */
    private boolean websocket;

    /**
     * OneBot 地址
     */
    @ConfigLevel(ConfigLevel.Level.BASIC)
    private String oneBotAddress;

    /**
     * OneBot HTTP 端口号
     */
    @ConfigLevel(ConfigLevel.Level.BASIC)
    private int oneBotHttpPort;

    /**
     * OneBot Websocket 端口号
     */
    private int oneBotWebsocketPort;

    /**
     * OneBot HTTP Token
     */
    @ConfigLevel(ConfigLevel.Level.BASIC)
    private String oneBotHttpToken;

    /**
     * 与 JDK HttpClient 的头值校验同一套：只收制表符、空格、可见 ASCII（0x21-0x7E）与 0x80-0xFF；
     * 其余控制字符、DEL 与 0xFF 以上的字一律不收
     */
    public boolean httpTokenFitsInHeader() {
        String token = oneBotHttpToken;
        if (token == null) {
            return true;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean fits = c == '\t' || c == ' ' || (c >= 0x21 && c <= 0x7E) || (c >= 0x80 && c <= 0xFF);
            if (!fits) {
                return false;
            }
        }
        return true;
    }

    /**
     * OneBot Websocket Token
     */
    @ConfigLevel(ConfigLevel.Level.BASIC)
    private String oneBotWebsocketToken;

    /**
     * 消息发送间隔时间，单位：毫秒
     */
    private int delay = 0;

    /**
     * 请求信息 Debug 日志最大输出长度，设置为 0 不限制长度
     */
    private int debugLogMaxLength = 1000;
}
