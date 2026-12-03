package org.frostnova.nova.core.plugin.proxy;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 把成功的 CONNECT 转发给指定的测试 HTTP 服务。口令只用于核对。 */
public final class FakeSocks5Proxy implements AutoCloseable {
    public record Target(int addressType, String host, int port) {}

    final ConcurrentLinkedQueue<List<Integer>> greetings = new ConcurrentLinkedQueue<>();
    final ConcurrentLinkedQueue<String> users = new ConcurrentLinkedQueue<>();
    final ConcurrentLinkedQueue<Target> targets = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
    private final ServerSocket listener;
    private final ExecutorService workers = Executors.newCachedThreadPool();
    private final InetSocketAddress origin;
    private final Map<String, String> accounts;
    private final int connectReply;

    public FakeSocks5Proxy(InetSocketAddress origin, Map<String, String> accounts, int connectReply) throws IOException {
        this.origin = origin;
        this.accounts = accounts;
        this.connectReply = connectReply;
        listener = new ServerSocket();
        listener.bind(new InetSocketAddress("127.0.0.1", 0));
        workers.execute(this::accept);
    }

    private void accept() {
        try {
            while (!listener.isClosed()) {
                Socket client = listener.accept();
                workers.execute(() -> serve(client));
            }
        } catch (IOException e) {
            if (!listener.isClosed()) failures.add(e);
        }
    }

    public List<Target> requestedTargets() {
        return List.copyOf(targets);
    }

    public int port() {
        return listener.getLocalPort();
    }

    private void serve(Socket client) {
        try (client) {
            var in = new DataInputStream(client.getInputStream());
            var out = client.getOutputStream();
            expect(in, 5);
            var methods = new java.util.ArrayList<Integer>();
            for (int count = in.readUnsignedByte(); count > 0; --count) methods.add(in.readUnsignedByte());
            greetings.add(List.copyOf(methods));
            int method = accounts.isEmpty() ? 0 : 2;
            if (!methods.contains(method)) {
                out.write(new byte[]{5, (byte) 255});
                return;
            }
            out.write(new byte[]{5, (byte) method});
            if (method == 2) {
                expect(in, 1);
                String user = new String(readBytes(in, in.readUnsignedByte()), UTF_8);
                String password = new String(readBytes(in, in.readUnsignedByte()), UTF_8);
                users.add(user);
                boolean accepted = password.equals(accounts.get(user));
                out.write(new byte[]{1, (byte) (accepted ? 0 : 1)});
                if (!accepted) return;
            }

            expect(in, 5);
            expect(in, 1);
            expect(in, 0);
            int type = in.readUnsignedByte();
            String host = switch (type) {
                case 1 -> InetAddress.getByAddress(readBytes(in, 4)).getHostAddress();
                case 3 -> new String(readBytes(in, in.readUnsignedByte()), US_ASCII);
                case 4 -> InetAddress.getByAddress(readBytes(in, 16)).getHostAddress();
                default -> throw new IOException("unexpected address type " + type);
            };
            targets.add(new Target(type, host, in.readUnsignedShort()));
            out.write(new byte[]{5, (byte) connectReply, 0, 1, 127, 0, 0, 1, 0, 0});
            if (connectReply != 0) return;

            try (var upstream = new Socket()) {
                upstream.connect(origin);
                workers.execute(() -> relay(upstream, client));
                relay(client, upstream);
            }
        } catch (EOFException | SocketException ignored) {
            // 客户端可能在池里另一条连接空闲后，关闭已开始建立的备用连接。
        } catch (IOException e) {
            failures.add(e);
        }
    }

    private static void expect(DataInputStream in, int value) throws IOException {
        if (in.readUnsignedByte() != value) throw new IOException("unexpected SOCKS5 frame");
    }

    private static byte[] readBytes(DataInputStream in, int count) throws IOException {
        byte[] bytes = in.readNBytes(count);
        if (bytes.length != count) throw new EOFException();
        return bytes;
    }

    private void relay(Socket from, Socket to) {
        try {
            from.getInputStream().transferTo(to.getOutputStream());
            to.shutdownOutput();
        } catch (SocketException ignored) {
            // 任一端结束隧道也会唤醒另一方向正在等待读取的线程。
        } catch (IOException e) {
            failures.add(e);
        }
    }

    @Override
    public void close() throws Exception {
        listener.close();
        workers.shutdown();
        if (!workers.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)) {
            throw new AssertionError("proxy connections still open");
        }
        if (!failures.isEmpty()) throw new AssertionError("fake SOCKS5 proxy failed", failures.peek());
    }
}
