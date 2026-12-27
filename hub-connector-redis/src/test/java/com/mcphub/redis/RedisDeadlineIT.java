package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * B10：一次工具调用里的多条命令共用一个总截止时间。
 */
class RedisDeadlineIT {

    @Test
    void b10KeyInfoSharesOneDeadline() throws Exception {
        // 确保测试数据已写入
        TestRedis.cli("HSET", "h", "a", "1");
        try (var proxy = new SlowProxy(TestRedis.CONTAINER.getHost(), TestRedis.CONTAINER.getMappedPort(6379))) {
            var def = new DatasourceDef(9, "slow", "slow", "redis", Env.TEST, null,
                    Map.of("nodes", "127.0.0.1:" + proxy.port()), Map.of(), GuardOverrides.none(), true, false, 1);
            var policy = new GuardPolicy(200, 1000, 1, PrecheckMode.OFF, 100000L, 1000, 2000, 256 * 1024, true,
                    List.of());
            try (var h = (RedisHandle) new RedisConnector().open(def, policy)) {
                h.ping();
                // 每条命令 300 毫秒，单条不超过 1 秒，keyInfo 的五六条加起来超过
                proxy.delayMillis = 300;
                assertEquals("1", h.execute("HGET", List.of("h", "a")));
                long before = System.nanoTime();
                var e = assertThrows(ToolUserException.class, () -> h.keyInfo("h"));
                long ms = (System.nanoTime() - before) / 1_000_000;
                assertTrue(e.getMessage().contains("超时"), e.getMessage());
                assertTrue(ms < 1500, "耗时 " + ms + " 毫秒");
            }
        }
    }
}
