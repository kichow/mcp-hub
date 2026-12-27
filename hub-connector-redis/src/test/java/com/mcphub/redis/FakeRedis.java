package com.mcphub.redis;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 测试用的假 Redis：按 key 返回构造好的 RESP 回复，用来模拟真实 Redis 造不出来的超大数组头。
 * LRANGE 的 key 决定回复：hdr:N 只发数组头 *N 后断开；empty:N 发 N 个空串；nested:N 发嵌套超大数组；
 * small:x 发一个元素 x。MEMORY USAGE 返回 100，其余命令回 +OK。
 */
final class FakeRedis implements AutoCloseable {

    private final ServerSocket server;
    // 收到的命令名（大写）
    final List<String> commands = new CopyOnWriteArrayList<>();

    FakeRedis() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread acceptor = new Thread(() -> {
            try {
                while (true) {
                    Socket s = server.accept();
                    Thread t = new Thread(() -> serve(s), "fake-redis");
                    t.setDaemon(true);
                    t.start();
                }
            } catch (IOException ignored) {
                // 关闭
            }
        }, "fake-redis-accept");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    int port() {
        return server.getLocalPort();
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0) {
                throw new EOFException();
            }
            if (c != '\r') {
                sb.append((char) c);
            }
        }
        return sb.toString();
    }

    private static List<String> readCommand(InputStream in) throws IOException {
        int n = Integer.parseInt(line(in).substring(1));
        List<String> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int len = Integer.parseInt(line(in).substring(1));
            byte[] b = in.readNBytes(len + 2);
            out.add(new String(b, 0, len, StandardCharsets.UTF_8));
        }
        return out;
    }

    private void serve(Socket s) {
        try (s; InputStream in = new BufferedInputStream(s.getInputStream());
             OutputStream out = new BufferedOutputStream(s.getOutputStream(), 1 << 16)) {
            while (true) {
                List<String> cmd = readCommand(in);
                String name = cmd.getFirst().toUpperCase();
                commands.add(name);
                String key = cmd.size() > 1 ? cmd.get(1) : "";
                switch (name) {
                    case "PING" -> out.write("+PONG\r\n".getBytes(StandardCharsets.US_ASCII));
                    case "MEMORY" -> out.write(":100\r\n".getBytes(StandardCharsets.US_ASCII));
                    case "LRANGE" -> lrange(out, key);
                    default -> out.write("+OK\r\n".getBytes(StandardCharsets.US_ASCII));
                }
                out.flush();
                if (key.startsWith("hdr:")) {
                    return;
                }
            }
        } catch (IOException ignored) {
            // 客户端断开
        }
    }

    private static void lrange(OutputStream out, String key) throws IOException {
        if (key.startsWith("hdr:")) {
            out.write(("*" + key.substring(4) + "\r\n").getBytes(StandardCharsets.US_ASCII));
        } else if (key.startsWith("empty:")) {
            int n = Integer.parseInt(key.substring(6));
            out.write(("*" + n + "\r\n").getBytes(StandardCharsets.US_ASCII));
            byte[] e = "$0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < n; i++) {
                out.write(e);
            }
        } else if (key.startsWith("nested:")) {
            int n = Integer.parseInt(key.substring(7));
            out.write(("*2\r\n*" + n + "\r\n").getBytes(StandardCharsets.US_ASCII));
            byte[] e = "*2\r\n$1\r\nx\r\n:1\r\n".getBytes(StandardCharsets.US_ASCII);
            for (int i = 0; i < n; i++) {
                out.write(e);
            }
            out.write("$4\r\ntail\r\n".getBytes(StandardCharsets.US_ASCII));
        } else if (key.startsWith("small:")) {
            out.write(("*1\r\n$" + key.length() + "\r\n" + key + "\r\n").getBytes(StandardCharsets.US_ASCII));
        } else {
            out.write("*0\r\n".getBytes(StandardCharsets.US_ASCII));
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
