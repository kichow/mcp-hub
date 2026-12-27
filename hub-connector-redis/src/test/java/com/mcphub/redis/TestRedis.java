package com.mcphub.redis;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * 集成测试共用的 Redis 容器和测试数据，同一个 JVM 里只启动一次，由 Testcontainers 在退出时清理。
 */
final class TestRedis {

    static final DockerImageName IMAGE = DockerImageName.parse("redis:7.4-alpine");

    static final GenericContainer<?> CONTAINER = new GenericContainer<>(IMAGE).withExposedPorts(6379);

    // 带密码的实例，用来验证密码错误时的行为
    static final GenericContainer<?> SECURED = new GenericContainer<>(IMAGE).withExposedPorts(6379)
            .withCommand("redis-server", "--requirepass", "right-pass");

    static final GuardDefaults DEFAULTS = new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024,
            List.of(), 8L * 1024 * 1024, null);

    static {
        CONTAINER.start();
        SECURED.start();
        cli("SET", "k", "v");
        cli("HSET", "h", "a", "1", "b", "2", "c", "3");
        cli("RPUSH", "l", "x", "y", "z");
        cli("SADD", "s", "m1", "m2");
        cli("ZADD", "z", "1", "one", "2", "two");
        cli("XADD", "st", "*", "f", "v");
    }

    private TestRedis() {
    }

    // 往测试实例写数据
    static void cli(String... args) {
        cliOutput(args);
    }

    // 在测试实例上执行 redis-cli，返回标准输出
    static String cliOutput(String... args) {
        String[] cmd = new String[args.length + 1];
        cmd[0] = "redis-cli";
        System.arraycopy(args, 0, cmd, 1, args.length);
        try {
            return CONTAINER.execInContainer(cmd).getStdout();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static DatasourceDef def() {
        return new DatasourceDef(1, "it", "it", "redis", Env.TEST, null,
                Map.of("mode", "standalone", "nodes", CONTAINER.getHost() + ":" + CONTAINER.getMappedPort(6379)),
                Map.of(), GuardOverrides.none(), true, false, 1);
    }

    static DatasourceDef securedDef(String password) {
        return new DatasourceDef(3, "secured", "secured", "redis", Env.TEST, null,
                Map.of("nodes", SECURED.getHost() + ":" + SECURED.getMappedPort(6379)),
                Map.of("password", password), GuardOverrides.none(), true, false, 1);
    }

    // 不可达的数据源：端口是关闭的
    static DatasourceDef unreachableDef() {
        return new DatasourceDef(2, "down", "down", "redis", Env.TEST, null,
                Map.of("nodes", "127.0.0.1:1"), Map.of("password", "x"), GuardOverrides.none(), true, false, 1);
    }

    static GuardPolicy policy(DatasourceDef def) {
        return GuardPolicy.resolve(DEFAULTS, GuardOverrides.none(), def.env(), "redis");
    }
}
