package com.mcphub.rocketmq;

import com.mcphub.core.BrokerAddress;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.apache.rocketmq.acl.common.AclClientRPCHook;
import org.apache.rocketmq.common.MQVersion;
import org.apache.rocketmq.remoting.exception.RemotingCommandException;
import org.apache.rocketmq.remoting.protocol.RemotingCommand;

/**
 * 使用官方协议编码和 ACL 签名。一次工具调用只复用当前节点的连接，不启动生产者、消费者或后台心跳。
 * 在分配响应内存前限制帧长度，TLS 同时校验证书和主机名。
 */
final class RocketMQTransport implements AutoCloseable {
    private static final int MAX_FRAME = 16 * 1024 * 1024;
    private static final int MAX_TOTAL = 32 * 1024 * 1024;
    private final boolean tls;
    private final AclClientRPCHook acl;
    private final int timeoutSeconds;
    private final Set<Socket> active = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    RocketMQTransport(boolean tls, AclClientRPCHook acl, int timeoutSeconds) {
        this.tls = tls;
        this.acl = acl;
        this.timeoutSeconds = timeoutSeconds;
    }

    @Override
    public void close() {
        closed = true;
        active.forEach(this::release);
    }

    private void release(Socket socket) {
        active.remove(socket);
        try {
            socket.close();
        } catch (IOException ignored) {
            // 不向调用方传播带有连接地址的清理错误。
        }
    }

    final class Connection implements AutoCloseable {
        private final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        private int remaining = MAX_TOTAL;
        private Socket socket;
        private BrokerAddress connected;

        private int timeout(long until) throws SocketTimeoutException {
            long nanos = until - System.nanoTime();
            if (nanos <= 0 || Thread.currentThread().isInterrupted()) {
                throw new SocketTimeoutException();
            }
            return (int) Math.clamp(TimeUnit.NANOSECONDS.toMillis(nanos), 1, Integer.MAX_VALUE);
        }

        private void connect(BrokerAddress address, long until) throws IOException {
            if (address.equals(connected)) {
                return;
            }
            close();
            socket = new Socket();
            active.add(socket);
            if (closed) {
                throw new IOException();
            }
            var endpoint = new InetSocketAddress(address.host(), address.port());
            socket.connect(endpoint, timeout(until));
            if (tls) {
                var factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                var secure = (SSLSocket) factory.createSocket(socket, address.host(), address.port(), true);
                var params = secure.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                secure.setSSLParameters(params);
                active.add(secure);
                active.remove(socket);
                socket = secure;
                if (closed) {
                    throw new IOException();
                }
                secure.setSoTimeout(timeout(until));
                secure.startHandshake();
            }
            connected = address;
        }

        RemotingCommand exchange(BrokerAddress address, RemotingCommand request, int attempts) throws IOException {
            // 连接、握手、帧头和正文共用本次尝试的时限，给后面的 NameServer 留出重试时间。
            long now = System.nanoTime();
            long until = now + (deadline - now) / attempts;
            try {
                connect(address, until);
                request.setVersion(MQVersion.CURRENT_VERSION);
                if (acl != null) {
                    acl.doBeforeRequest(address.authority(), request);
                }
                timeout(until);
                socket.getOutputStream().write(request.encode().array());
                var input = socket.getInputStream();
                int size = ByteBuffer.wrap(read(input, Integer.BYTES, until)).getInt();
                if (size < Integer.BYTES || size > MAX_FRAME || size > remaining) {
                    throw new IllegalStateException("RocketMQ 响应长度无效或超过读取上限，请缩小查询范围");
                }
                remaining -= size;
                var reply = RemotingCommand.decode(read(input, size, until));
                if (!reply.isResponseType() || reply.getOpaque() != request.getOpaque()) {
                    throw new IOException();
                }
                return reply;
            } catch (RemotingCommandException e) {
                throw new IOException();
            } catch (IOException e) {
                close();
                throw e;
            }
        }

        private byte[] read(InputStream input, int size, long until) throws IOException {
            var bytes = new byte[size];
            int pos = 0;
            while (pos < size) {
                socket.setSoTimeout(timeout(until));
                int count = input.read(bytes, pos, size - pos);
                if (count < 0) {
                    throw new EOFException();
                }
                pos += count;
            }
            return bytes;
        }

        @Override
        public void close() {
            if (socket != null) {
                release(socket);
                socket = null;
                connected = null;
            }
        }
    }
}
