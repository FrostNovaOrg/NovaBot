package org.frostnova.nova.core.plugin.proxy;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.concurrent.TimeoutException;

/** 经 SOCKS5 建立新连接失败，尚未向目标发送 HTTP 请求或 WebSocket 升级请求。 */
public final class Socks5ConnectException extends ConnectException {
    public enum Stage {
        /** 解析代理主机或建立到代理的 TCP 连接。 */
        PROXY_CONNECT,
        /** 选择认证方式或验证代理账号。 */
        PROXY_AUTHENTICATION,
        /** 请求代理建立到目标的隧道。 */
        TARGET_CONNECT,
        /** 在隧道内与目标进行 TLS 握手。 */
        TARGET_TLS,
        /** 请求仍在队列中，当前没有可唯一确定的建连环节。 */
        WAITING_FOR_CONNECTION
    }

    private final Stage stage;
    private final boolean timedOut;

    Socks5ConnectException(Stage stage, Socks5ProxySettings proxy, Throwable failure) {
        this(stage, proxy, safeCause(proxy, failure), isTimeout(failure));
    }

    private Socks5ConnectException(Stage stage, Socks5ProxySettings proxy, Throwable cause, boolean timedOut) {
        super(switch (stage) {
            case PROXY_CONNECT -> "Cannot connect to SOCKS5 proxy ";
            case PROXY_AUTHENTICATION -> "SOCKS5 authentication via ";
            case TARGET_CONNECT -> "SOCKS5 tunnel via ";
            case TARGET_TLS -> "Target TLS handshake via SOCKS5 proxy ";
            case WAITING_FOR_CONNECTION -> "Waiting for a connection via SOCKS5 proxy ";
        } + proxy.host() + ":" + proxy.port() + (timedOut ? " timed out" : "")
                + (cause == null ? "" : ": " + cause));
        this.stage = stage;
        this.timedOut = timedOut;
        initCause(cause);
    }

    public Stage getStage() {
        return stage;
    }

    /** 本地等待超时。代理返回的 SOCKS5 失败码仍属于代理报告的目标连接失败。 */
    public boolean isTimedOut() {
        return timedOut;
    }

    static boolean isTimeout(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof TimeoutException || t instanceof SocketTimeoutException) return true;
        }
        return false;
    }

    private static Throwable safeCause(Socks5ProxySettings proxy, Throwable failure) {
        if (proxy.password() == null) return failure;
        var pending = new ArrayDeque<Throwable>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        pending.add(failure);
        while (!pending.isEmpty()) {
            Throwable t = pending.remove();
            if (!seen.add(t)) continue;
            if (t.toString().contains(proxy.password())) return null;
            if (t.getCause() != null) pending.add(t.getCause());
            Collections.addAll(pending, t.getSuppressed());
        }
        return failure;
    }
}
