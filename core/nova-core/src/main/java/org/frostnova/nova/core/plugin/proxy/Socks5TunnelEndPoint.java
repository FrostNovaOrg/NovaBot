package org.frostnova.nova.core.plugin.proxy;

import lombok.experimental.Delegate;
import org.eclipse.jetty.client.Origin;
import org.eclipse.jetty.io.Connection;
import org.eclipse.jetty.io.EndPoint;
import org.eclipse.jetty.io.ssl.SslConnection;
import org.eclipse.jetty.util.Callback;
import org.eclipse.jetty.util.Promise;
import org.frostnova.nova.core.plugin.proxy.Socks5ConnectException.Stage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.function.IntConsumer;

/** 记录这条隧道的协商环节，并在代理 CONNECT 帧中保留 IPv4 映射 IPv6 字面量。 */
final class Socks5TunnelEndPoint implements EndPoint, EndPoint.Wrapper {
    @Delegate
    private final EndPoint delegate;
    private final boolean mappedAddressWorkaround;
    private final Promise.Completable<?> result;
    private final IntConsumer authenticationReply;
    private volatile boolean awaitingPasswordReply;
    private volatile Stage stage = Stage.PROXY_AUTHENTICATION;
    private volatile boolean negotiating = true;

    Socks5TunnelEndPoint(EndPoint delegate, Origin origin, Promise.Completable<?> result, IntConsumer authenticationReply) {
        this.delegate = delegate;
        this.result = result;
        this.authenticationReply = authenticationReply;
        boolean websocket = "ws".equals(origin.getScheme()) || "wss".equals(origin.getScheme());
        mappedAddressWorkaround = websocket && origin.getAddress().getHost().startsWith("[");
    }

    Stage stage() {
        return stage;
    }

    @Override
    public EndPoint unwrap() {
        return delegate;
    }

    @Override
    public void fillInterested(Callback callback) {
        delegate.fillInterested(trackHandshakeRead(callback));
    }

    @Override
    public boolean tryFillInterested(Callback callback) {
        return delegate.tryFillInterested(trackHandshakeRead(callback));
    }

    private Callback trackHandshakeRead(Callback callback) {
        if (result.isDone()) return callback;
        // 读就绪前被重置时，Jetty 的缺省回调只关端点，仍需唤醒等待建连的请求。
        return Callback.from(callback, failure -> {
            if (failure != null) result.failed(failure);
        });
    }

    @Override
    public int fill(ByteBuffer buffer) throws IOException {
        int read = delegate.fill(buffer);
        // Jetty 将分段到达的 RFC 1929 应答追加到同一个两字节缓冲区。
        if (awaitingPasswordReply && read > 0 && buffer.remaining() == 2) {
            awaitingPasswordReply = false;
            if (buffer.get(buffer.position()) == 1) authenticationReply.accept(buffer.get(buffer.position() + 1));
        }
        return read;
    }

    @Override
    public void write(Callback callback, ByteBuffer... buffers) {
        if (negotiating && buffers.length == 1) {
            var frame = buffers[0];
            if (frame.hasRemaining() && frame.get(frame.position()) == 1) awaitingPasswordReply = true;
            if (frame.remaining() >= 7 && frame.getShort(frame.position()) == 0x0501) {
                stage = Stage.TARGET_CONNECT;
            }
            // Jetty 12.1.12 遇到映射地址时仍发送 IPv6 类型，但 JDK 只给了四个地址字节。
            // 只补这种短 CONNECT 帧的 ::ffff: 前缀，保留原端口。
            if (mappedAddressWorkaround && frame.remaining() == 10 && frame.getInt(frame.position()) == 0x05010004) {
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
        if (connection instanceof SslConnection) stage = Stage.TARGET_TLS;
        delegate.upgrade(connection);
    }
}
