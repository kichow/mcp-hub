package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * H8：连接层读取上限按元素个数计入预算，超大数组头、大量空元素、嵌套超大数组都在解码前被拦下。
 * 用假 Redis 构造真实 Redis 造不出来的回复。
 */
class FakeRedisLimitTest {

    private static FakeRedis fake;
    private static RedisHandle handle;
    // 读取上限 1 MB，连接层阈值 1.25 MB
    private static final long LIMIT = 1024 * 1024;

    @BeforeAll
    static void open() throws Exception {
        fake = new FakeRedis();
        var def = new DatasourceDef(1, "fake", "fake", "redis", Env.TEST, null,
                Map.of("nodes", "127.0.0.1:" + fake.port()), Map.of(), GuardOverrides.none(), true, false, 1);
        var policy = new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, 2000, 256 * 1024, true, List.of(),
                LIMIT);
        handle = (RedisHandle) new RedisConnector().open(def, policy);
    }

    @AfterAll
    static void close() throws Exception {
        handle.close();
        fake.close();
    }

    private static long allocated() {
        var mx = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long total = 0;
        for (long a : mx.getThreadAllocatedBytes(mx.getAllThreadIds())) {
            total += Math.max(a, 0);
        }
        return total;
    }

    private static ToolUserException aborted(String key) {
        return assertThrows(ToolUserException.class, () -> handle.execute("LRANGE", List.of(key, "0", "9")));
    }

    @Test
    void h8ConnectionUsesResp2() {
        handle.ping();
        // RESP3 会先发 HELLO 3，连接层上限只认 RESP2
        assertFalse(fake.commands.contains("HELLO"), fake.commands.toString());
    }

    @Test
    void h8HugeArrayHeaderDoesNotAllocate() {
        long before = allocated();
        var e = aborted("hdr:100000000");
        long delta = allocated() - before;
        assertTrue(e.getMessage().contains("已中止"), e.getMessage());
        assertTrue(delta < 8L * 1024 * 1024, "堆分配 " + delta);
    }

    @Test
    void h8ManyEmptyElementsAreAborted() {
        long before = allocated();
        var e = aborted("empty:2000000");
        long delta = allocated() - before;
        assertTrue(e.getMessage().contains("已中止"), e.getMessage());
        assertTrue(delta < 16L * 1024 * 1024, "堆分配 " + delta);
        // 协议仍然对齐
        assertEquals(List.of("small:a"), handle.execute("LRANGE", List.of("small:a", "0", "9")));
    }

    @Test
    void h8NestedHugeArrayKeepsTheProtocolAligned() {
        aborted("nested:500000");
        assertEquals(List.of("small:b"), handle.execute("LRANGE", List.of("small:b", "0", "9")));
    }

    @Test
    void h8MessageShowsTheActualThreshold() {
        var e = aborted("empty:2000000");
        // 实际阈值是读取上限的 1.25 倍
        assertTrue(e.getMessage().contains(String.valueOf(RedisConnector.hardReadLimit(LIMIT))), e.getMessage());
        assertTrue(e.getMessage().contains("25%"), e.getMessage());
    }
}
