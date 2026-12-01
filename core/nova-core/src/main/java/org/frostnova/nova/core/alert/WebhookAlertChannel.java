package org.frostnova.nova.core.alert;

import org.frostnova.nova.core.plugin.health.AlertChannel;
import com.alibaba.fastjson2.JSONObject;
import org.frostnova.nova.core.config.AlertProperties;
import org.frostnova.nova.core.config.NovaCoreProperties;
import org.frostnova.nova.core.util.HttpUtil;
import org.frostnova.nova.core.util.UrlRedactor;
import org.frostnova.nova.core.lang.StringUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

import javax.net.ssl.SSLException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;

/**
 * Webhook 告警通道
 * <p>
 * QQ 告警复用机器人自身的推送链路，因此 OneBot 掉线、QQ 掉登录时告警也一并失效——
 * 而那恰恰是最需要收到通知的时刻。本通道只依赖一个外部地址，不经过机器人链路，
 * 是这类故障下唯一还能把消息送出去的出口。
 * <p>
 * 字段名与请求方式均可配置，以适配 Bark、Server 酱、钉钉、飞书、Telegram 等不同约定。
 */
@Slf4j
@Component
public class WebhookAlertChannel implements AlertChannel {
    private final NovaCoreProperties properties;

    private final HttpUtil http;

    @Autowired
    public WebhookAlertChannel(NovaCoreProperties properties, HttpUtil http) {
        this.properties = properties;
        this.http = http;
    }

    @Override
    public String id() {
        return "webhook";
    }

    @Override
    public String name() {
        return "Webhook";
    }

    @Override
    public boolean isAvailable() {
        return StringUtil.isNotBlank(properties.getAlert().getWebhookUrl());
    }

    @Override
    public void send(String subject, String content) {
        AlertProperties alert = properties.getAlert();
        String url = alert.getWebhookUrl();
        // 请求方式与两个字段名保存即生效，可能在同一次保存里一起改：这一条从头到尾用同一组
        AlertProperties.WebhookFormat format = alert.webhookFormat();
        String host = UrlRedactor.hostOf(url);

        // GET 一支在解析地址之前先看有没有空白：URI.create 抛出的原文带着整条地址，而剥地址
        // 的正则碰到空白就停，空格后面那段原样留在工程日志里——空格要是落在推送密钥前面，
        // 密钥就从那里漏。不去解析，直接按失败交出去，异常从外到内都不写这条地址。
        // 这一步必须在 try 之外抛：进了 try 会被出口收口换成「发送失败（异常名）」，
        // 「地址里有空格」这一句就到不了使用者眼前
        if (format.get() && hasWhitespace(url)) {
            throw new IllegalStateException(report(reportedHost(url), "地址里有空格"),
                    new IllegalArgumentException("Webhook GET 地址里混进了空白字符"));
        }

        Map<String, String> headers = new LinkedHashMap<>(alert.getWebhookHeaders());

        // 请求头的值发送前先查一遍：值里混进回车换行或别的控制字符时 HTTP 客户端会拒发，
        // 而拒发的报错原文里带着整串头值——Authorization 一类的头，值本身就是密钥。
        // 判法与 JDK 对请求头值的拒收对齐（实测这一版 java.net.http 的取舍，见 helper）。
        // 与地址那两道检查同理放在网络 try 之外抛：进了 try 会被出口收口换成
        // 「发送失败（异常名）」，「哪个头写得不对」这一句就到不了使用者眼前。
        // 往外那句写头名不写值：头名不是凭据，值是
        for (Map.Entry<String, String> header : headers.entrySet()) {
            if (hasRejectedHeaderValueChar(header.getValue())) {
                throw new IllegalStateException(
                        report(reportedHost(url), "请求头 " + header.getKey() + " 的值里有换行或控制字符"),
                        new IllegalArgumentException("Webhook 请求头的值里混进了换行或控制字符"));
            }
        }

        // GET 的地址先单独拼好、单独解析：地址里混进 "、<> 这类 URI 不收的字符时 URI.create 会抛，
        // 报错原文带着整条地址，而剥地址的正则（UrlRedactor）同样在这几个字符上停——
        // 字符后面那段（正是推送密钥待的地方）会原样留在工程日志里。
        // 解析抛了就不发，按失败交出去；与空白那条同理放在网络 try 之外抛，
        // 别被出口收口换成「发送失败（异常名）」，「地址写法不对」这一句就到不了使用者眼前
        URI getRequestUri = format.get()
                ? parseGetUri(url, format, subject, content)
                : null;

        int status;
        // 这一次真正用到的地址：失败原文里出现的就是它。剥起因链时按字面换成主机名，
        // 免得剥地址的正则在 ' ( 全角， 这类字符上停住、把密钥留在字符后面那段里。
        // GET 另带 getRequestUri 的两形：地址里的非 ASCII 字符进 URI 后有两种写法
        String[] knownAddresses = getRequestUri == null
                ? new String[]{url}
                : new String[]{url, getRequestUri.toString(), getRequestUri.toASCIIString()};
        try {
            if (getRequestUri != null) {
                // 必须以 URI 传入：传字符串会被 RestTemplate 当作模板再编码一次，
                // 接收方收到的就是一串字面的百分号转义而非中文
                //
                // 两处都报「这条地址本身是凭据」：推送密钥拼在路径里，网络日志
                // （默认关、排障时才开）只记主机名，不把密钥随日志落盘
                status = http.getForStatus(getRequestUri, headers, HttpUtil.AddressIsCredential.YES);
            } else {
                JSONObject body = new JSONObject();
                body.put(format.titleField(), subject);
                body.put(format.contentField(), content);

                // HttpUtil#postForStatus 自身已设置 JSON 的 Content-Type，此处不再重复指定
                status = http.postForStatus(url, headers, body, HttpUtil.AddressIsCredential.YES);
            }
        } catch (AlertBlockedException e) {
            // 被总开关拦下是预期内的情形，类型与原文一并原样交回：
            // 告警服务认这个类型决定「不重投」，换掉就变成一次要补发的故障
            throw e;
        } catch (Exception e) {
            // 出口收口：往外交的报错只留主机与失败原因。Bark、Server 酱把推送密钥拼在
            // 地址路径里，异常原文带着整条地址——测试回话、时间线详情、工程日志三处
            // 都会照原样交出去，密钥就从那里露。起因链也逐层换过：工程日志会打出整条链，
            // 起因里带地址也算漏。带上这一次用到的地址：正则在 ' ( 全角， 这类字符上会停，
            // 停下那段里的密钥只能靠按字面换掉整条地址拿掉。
            // 请求头的值一并按字面换掉：值本身就是密钥，而失败原文未必只有地址会带它
            // （客户端拒收头值时报错原文里带着整串值）。发送前那一查挡的是拒发那一支，
            // 这里是第二道保险，防将来别的失败把头值带进原文
            throw new IllegalStateException(report(host, reasonOf(e)),
                    UrlRedactor.redact(e, knownAddresses, headers.values()));
        }
        check(status, host);
    }

    /**
     * 成败只看 HTTP 状态码，响应体一概不解析
     * <p>
     * <b>这里踩过一次</b>：原先走的是把响应体转成 {@code String} 的重载，于是一个
     * 返回 200 但<b>不带 {@code Content-Type}</b> 的接收端（自建接口很常见）会让
     * RestTemplate 抛「无法提取响应」——告警明明送到了，却被判为失败。
     * 配上重投之后这个误判更贵：同一条告警会被反复补发，接收端收到一串重复。
     * @param status HTTP 状态码
     * @param host 接收方主机名（报错只报到主机名为止，路径与查询串不外带）
     */
    private void check(int status, String host) {
        if (status < 200 || status >= 300) {
            throw new IllegalStateException(report(host, "回了状态 " + status));
        }
    }

    /**
     * 往外交的报错那一句：主机名加失败原因，别的不带
     */
    private static String report(String host, String reason) {
        return "Webhook 主机 " + host + " " + reason;
    }

    /**
     * 失败原因：连不上、超时、加密握手失败、对方回了什么状态码
     * <p>
     * <b>不抄异常原文</b>：原文里裹着整条地址（路径里可能正是推送密钥），而且真栈的原文
     * 常常根本说不出原因——JDK 的连接失败会把消息弄成一个字面的 {@code null}。
     * 原文不丢，它在起因链里跟着工程日志走。
     * @param e 失败
     * @return 原因那一句
     */
    private static String reasonOf(Exception e) {
        RestClientResponseException responseError = findCause(e, RestClientResponseException.class);
        if (responseError != null) {
            return "回了状态 " + responseError.getStatusCode().value();
        }
        if (findCause(e, SSLException.class) != null) {
            return "加密握手失败";
        }
        // 超时要排在连不上前面：连接超时（ConnectTimeoutException）是它俩的交叉地带，
        // 使用者等不到消息时最关心的是「还在等」而不是「根本没连上」
        if (findCause(e, SocketTimeoutException.class) != null
                || findCause(e, TimeoutException.class) != null
                || findCause(e, HttpTimeoutException.class) != null) {
            return "超时";
        }
        if (findCause(e, ConnectException.class) != null
                || findCause(e, UnknownHostException.class) != null
                || findCause(e, NoRouteToHostException.class) != null) {
            return "连不上";
        }
        // 起因链可能成环（A 的起因是 B、B 的起因又是 A）：走过的每一层按对象身份记下，
        // 最深一层停在环上最后一个没走过的那一层
        Throwable deepest = e;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        seen.add(deepest);
        while (deepest.getCause() != null && seen.add(deepest.getCause())) {
            deepest = deepest.getCause();
        }
        return "发送失败（" + deepest.getClass().getSimpleName() + "）";
    }

    private static <T extends Throwable> T findCause(Throwable e, Class<T> type) {
        // 起因链可能成环（A 的起因是 B、B 的起因又是 A）：走过的每一层按对象身份记下，
        // 走到走过的就停——原来只挡「自己指自己」，两层以上互为起因时就绕着环出不来
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable current = e; current != null && seen.add(current); current = current.getCause()) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
        }
        return null;
    }

    /**
     * 把标题与内容拼进查询串
     * <p>
     * 地址中可能已带查询参数（如 Bark 的分组、铃声设置），因此需要判断用 ? 还是 &amp; 连接。
     */
    private String appendQuery(String url, String titleField, String subject, String contentField, String content) {
        return url
                + (url.contains("?") ? "&" : "?")
                + encode(titleField) + "=" + encode(subject)
                + "&" + encode(contentField) + "=" + encode(content);
    }

    /**
     * 把 GET 的完整地址拼好并解析成 URI。解析不过就不发，按失败交出去：
     * 往外那句只带主机名、写「地址写法不对」，起因不带地址原文——
     * URI.create 的报错原文带着整条地址，路径里可能正是推送密钥。
     */
    private URI parseGetUri(String url, AlertProperties.WebhookFormat format, String subject, String content) {
        String full = appendQuery(url, format.titleField(), subject, format.contentField(), content);
        try {
            return URI.create(full);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(report(reportedHost(url), "地址写法不对"),
                    new IllegalArgumentException("Webhook GET 地址含 URI 不收的字符，解析没过"));
        }
    }

    private String encode(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    /**
     * 地址里有没有空白字符。URI 对空白一律拒收，而 URI.create 的报错原文会把整条地址带出来
     */
    private static boolean hasWhitespace(String url) {
        for (int i = 0; i < url.length(); i++) {
            if (Character.isWhitespace(url.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 请求头的值里有没有 HTTP 客户端不收的字符
     * <p>
     * 判法与 JDK 对请求头值的拒收对齐（实测这一版 {@code java.net.http} 的取舍）：
     * 制表符、0x20–0x7E 与 Latin-1 的 0x80–0xFF 收；其余控制字符（含回车、换行）、
     * 0x7F 与超出 Latin-1 的一律拒。客户端拒收时报错原文里带着整串值，
     * 所以不收的那几类要在发送前就地拦下；值本身一个字不往外带
     */
    private static boolean hasRejectedHeaderValueChar(String value) {
        if (value == null) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\t') {
                continue;
            }
            if (c < 0x20 || c == 0x7f || c > 0xff) {
                return true;
            }
        }
        return false;
    }

    /**
     * 混进空白的地址往外只报主机名，且主机名自身再按空白截短一道：
     * {@link UrlRedactor#hostOf} 只切 {@code /?#} 与 {@code @}，地址没写到路径就先撞上空白时
     * （如 {@code https://主机 密钥}），空格后面那段会整段被当主机名带回——那正是密钥可能待的地方
     */
    private static String reportedHost(String url) {
        String host = UrlRedactor.hostOf(url);
        for (int i = 0; i < host.length(); i++) {
            if (Character.isWhitespace(host.charAt(i))) {
                return host.substring(0, i);
            }
        }
        return host;
    }
}
