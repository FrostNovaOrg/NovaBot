package org.frostnova.nova.core.config;

import lombok.experimental.Delegate;
import org.eclipse.jetty.client.Origin;
import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.util.Callback;

import java.nio.ByteBuffer;

/** 在 WebSocket 代理协商期间保留 IPv4 映射 IPv6 字面量的完整 16 字节地址。 */
final class Socks5Ipv6EndPoint implements EndPoint, EndPoint.Wrapper {
    @Delegate
    private final EndPoint delegate;
    private volatile boolean negotiating = true;

    private Socks5Ipv6EndPoint(EndPoint delegate) {
        this.delegate = delegate;
    }

    static EndPoint forTarget(EndPoint endPoint, Origin origin) {
        boolean websocket = "ws".equals(origin.getScheme()) || "wss".equals(origin.getScheme());
        return websocket && origin.getAddress().getHost().startsWith("[") ? new Socks5Ipv6EndPoint(endPoint) : endPoint;
    }

    @Override
    public EndPoint unwrap() {
        return delegate;
    }

    @Override
    public void write(Callback callback, ByteBuffer... buffers) {
        if (negotiating && buffers.length == 1) {
            var frame = buffers[0];
            // Jetty 12.1.12 遇到映射地址时仍发送 IPv6 类型，但 JDK 只给了四个地址字节。
            // 只补这种短 CONNECT 帧的 ::ffff: 前缀，保留原端口。
            if (frame.remaining() == 10 && frame.getInt(frame.position()) == 0x05010004) {
                var connect = ByteBuffer.allocate(22).putInt(frame.getInt()).putLong(0).putInt(0xffff).put(frame);
                delegate.write(callback, connect.flip());
                return;
            }
        }
        delegate.write(callback, buffers);
    }

    @Override
    public void upgrade(Connection connection) {
        negotiating = false;
        delegate.upgrade(connection);
    }
}
