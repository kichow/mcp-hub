package com.mcphub.redis;

import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * 3 主 3 从的 Redis 集群：用官方镜像在一个容器里起 6 个实例，宣告地址 127.0.0.1，
 * 容器端口和宿主端口相同并只绑定在 127.0.0.1，客户端按宣告的地址就能连上每个节点。
 */
final class TestRedisCluster implements AutoCloseable {

    final int base;
    private final GenericContainer<?> container;

    @SuppressWarnings("resource")
    TestRedisCluster() {
        this.base = freeBase();
        StringBuilder script = new StringBuilder();
        StringBuilder nodes = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            int p = base + i;
            script.append("mkdir -p /data/").append(p).append(" && redis-server --port ").append(p)
                    .append(" --cluster-enabled yes --cluster-config-file nodes.conf --cluster-node-timeout 2000")
                    .append(" --cluster-announce-ip 127.0.0.1 --save '' --appendonly no --daemonize yes --dir /data/")
                    .append(p).append(" && ");
            nodes.append(" 127.0.0.1:").append(p);
        }
        script.append("sleep 1 && redis-cli --cluster create").append(nodes)
                .append(" --cluster-replicas 1 --cluster-yes && tail -f /dev/null");
        List<ExposedPort> exposed = new ArrayList<>();
        List<PortBinding> bindings = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            ExposedPort e = ExposedPort.tcp(base + i);
            exposed.add(e);
            bindings.add(new PortBinding(Ports.Binding.bindIpAndPort("127.0.0.1", base + i), e));
        }
        container = new GenericContainer<>(TestRedis.IMAGE)
                .withCommand("sh", "-c", script.toString())
                .withCreateContainerCmdModifier(cmd -> {
                    cmd.withExposedPorts(exposed);
                    HostConfig hc = cmd.getHostConfig() == null ? HostConfig.newHostConfig() : cmd.getHostConfig();
                    cmd.withHostConfig(hc.withPortBindings(bindings));
                })
                .waitingFor(Wait.forLogMessage(".*All 16384 slots covered.*", 1));
        container.start();
        // 等所有节点都认为集群状态正常
        for (int i = 0; i < 6; i++) {
            waitFor(base + i, "cluster_state:ok", "CLUSTER", "INFO");
        }
    }

    // 找 6 个连续的空闲端口
    private static int freeBase() {
        for (int attempt = 0; attempt < 50; attempt++) {
            int b = ThreadLocalRandom.current().nextInt(20000, 40000);
            boolean ok = true;
            for (int i = 0; i < 6 && ok; i++) {
                try (ServerSocket s = new ServerSocket(b + i, 1, InetAddress.getLoopbackAddress())) {
                    s.setReuseAddress(true);
                } catch (IOException e) {
                    ok = false;
                }
            }
            if (ok) {
                return b;
            }
        }
        throw new IllegalStateException("找不到空闲端口");
    }

    // 在指定节点上执行 redis-cli，-c 跟随重定向
    String cli(int port, String... args) {
        String[] cmd = new String[args.length + 4];
        cmd[0] = "redis-cli";
        cmd[1] = "-c";
        cmd[2] = "-p";
        cmd[3] = String.valueOf(port);
        System.arraycopy(args, 0, cmd, 4, args.length);
        try {
            return container.execInContainer(cmd).getStdout();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    void waitFor(int port, String expected, String... args) {
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (!cli(port, args).contains(expected)) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("等待集群状态超时：" + expected);
            }
            sleep(200);
        }
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    // 当前持有槽位的一个主节点端口
    int aMasterPort() {
        for (String line : cli(base, "CLUSTER", "NODES").split("\n")) {
            String[] f = line.trim().split(" ");
            if (f.length > 8 && f[2].contains("master") && !f[2].contains("fail")) {
                return Integer.parseInt(f[1].substring(f[1].indexOf(':') + 1, f[1].indexOf('@')));
            }
        }
        throw new IllegalStateException("没有主节点");
    }

    DatasourceDef def() {
        StringBuilder seeds = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            seeds.append(i == 0 ? "" : ",").append("127.0.0.1:").append(base + i);
        }
        return new DatasourceDef(30, "cluster", "cluster", "redis", Env.TEST, null,
                Map.of("mode", "cluster", "nodes", seeds.toString()), Map.of(), GuardOverrides.none(), true, false, 1);
    }

    @Override
    public void close() {
        container.stop();
    }
}
