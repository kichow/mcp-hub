package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Env;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * B1：执行前估算一条命令会从 Redis 读入多少字节，超过 hub.guard.redis-max-read-bytes 就拒绝。
 */
class ReadSizeTest {

    private static final long MB = 1024 * 1024;

    private final RedisGuard guard = new RedisGuard();
    private final GuardPolicy policy = GuardPolicy.resolve(
            new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024, List.of(), 8 * MB, null),
            GuardOverrides.none(), Env.TEST, "redis");

    // 假的探测：内存、元素个数、字符串长度都按设定返回，并记下调用过的探测
    private static final class Fake implements RedisGuard.ReadProbe {
        long memory = 0;
        Map<String, Long> counts = Map.of();
        long strlen = 0;
        long hstrlen = 0;
        final List<String> calls = new ArrayList<>();

        @Override
        public long memoryUsage(String key, boolean exact) {
            calls.add("MEMORY USAGE " + key + (exact ? " SAMPLES 0" : ""));
            return memory;
        }

        @Override
        public long count(String sizeCommand, String key) {
            calls.add(sizeCommand + " " + key);
            return counts.getOrDefault(sizeCommand, 0L);
        }

        @Override
        public long strlenTotal(List<String> keys) {
            calls.add("STRLEN " + keys);
            return strlen * keys.size();
        }

        @Override
        public long hstrlenTotal(String key, List<String> fields) {
            calls.add("HSTRLEN " + key + " " + fields);
            return hstrlen * fields.size();
        }
    }

    private void check(Fake probe, String cmd, String... args) {
        var a = List.of(args);
        guard.checkReadBytes(guard.resolve(cmd, a), a, probe, policy);
    }

    private GuardRejectedException rejected(Fake probe, String cmd, String... args) {
        var e = assertThrows(GuardRejectedException.class, () -> check(probe, cmd, args));
        assertEquals("VALUE_TOO_LARGE", e.rule());
        return e;
    }

    @Test
    void b1LimitComesFromGuardDefaults() {
        assertEquals(8 * MB, policy.redisMaxReadBytes());
        assertEquals(GuardPolicy.DEFAULT_REDIS_MAX_READ_BYTES, 8 * MB);
    }

    @Test
    void b1HgetChecksFieldLength() {
        var p = new Fake();
        p.hstrlen = 9 * MB;
        var e = rejected(p, "HGET", "h", "f");
        assertTrue(e.getMessage().contains("HGET") && e.getMessage().contains("8388608"), e.getMessage());
        assertEquals(List.of("HSTRLEN h [f]"), p.calls);
        p.hstrlen = 1024;
        assertDoesNotThrow(() -> check(p, "HGET", "h", "f"));
    }

    @Test
    void b1MultiReadsSumTheirLengths() {
        var p = new Fake();
        p.strlen = 3 * MB;
        rejected(p, "MGET", "a", "b", "c");
        assertDoesNotThrow(() -> check(p, "MGET", "a", "b"));
        p.hstrlen = 5 * MB;
        rejected(p, "HMGET", "h", "f1", "f2");
        assertDoesNotThrow(() -> check(p, "HMGET", "h", "f1"));
    }

    @Test
    void b1WholeCollectionUsesMemoryUsage() {
        var p = new Fake();
        p.memory = 9 * MB;
        p.counts = Map.of("HLEN", 10L, "SCARD", 10L);
        var e = rejected(p, "HGETALL", "h");
        assertTrue(e.getMessage().contains("HSCAN"), e.getMessage());
        rejected(p, "SMEMBERS", "s");
        p.memory = MB;
        assertDoesNotThrow(() -> check(p, "HGETALL", "h"));
    }

    @Test
    void b1RangeReadsArePricedProportionally() {
        var p = new Fake();
        // 100 MB 的列表有 1000 个元素，取 10 个约 1 MB，取 100 个约 10 MB
        p.memory = 100 * MB;
        p.counts = Map.of("LLEN", 1000L, "ZCARD", 1000L, "XLEN", 1000L, "HLEN", 1000L);
        assertDoesNotThrow(() -> check(p, "LRANGE", "l", "0", "9"));
        rejected(p, "LRANGE", "l", "0", "99");
        rejected(p, "LRANGE", "l", "-100", "-1");
        assertDoesNotThrow(() -> check(p, "LINDEX", "l", "5"));
        rejected(p, "ZRANGE", "z", "0", "99");
        rejected(p, "ZRANGEBYSCORE", "z", "-inf", "+inf", "LIMIT", "0", "100");
        assertDoesNotThrow(() -> check(p, "ZRANGEBYSCORE", "z", "-inf", "+inf", "LIMIT", "0", "5"));
        rejected(p, "XRANGE", "s", "-", "+", "COUNT", "100");
        rejected(p, "HSCAN", "h", "0", "COUNT", "100");
        assertDoesNotThrow(() -> check(p, "HSCAN", "h", "0"));
        rejected(p, "HRANDFIELD", "h", "-100");
        // 只有一个 20 MB 元素的列表，LINDEX 也要拒绝
        p.memory = 20 * MB;
        p.counts = Map.of("LLEN", 1L);
        var e = rejected(p, "LINDEX", "l", "0");
        assertTrue(e.getMessage().contains("LINDEX"), e.getMessage());
    }

    @Test
    void b1MemoryUsageUnavailableFallsBackToElementCount() {
        var p = new Fake();
        p.memory = -1;
        p.counts = Map.of("HLEN", 10L, "LLEN", 1000L);
        // 取不到内存时只靠元素个数上限，不再按字节拒绝
        assertDoesNotThrow(() -> check(p, "HGETALL", "h"));
        assertDoesNotThrow(() -> check(p, "LRANGE", "l", "0", "99"));
    }

    @Test
    void b1GetrangeLimitedByWindow() {
        var p = new Fake();
        p.strlen = 200 * MB;
        var e = rejected(p, "GETRANGE", "k", "0", "-1");
        assertTrue(e.getMessage().contains("GETRANGE"), e.getMessage());
        // 两端非负且跨度在上限内，不必查长度
        assertDoesNotThrow(() -> check(p, "GETRANGE", "k", "0", "1023"));
        assertEquals(List.of("STRLEN [k]"), p.calls);
        rejected(p, "GETRANGE", "k", "0", String.valueOf(9 * MB));
    }

    @Test
    void b1SmallOrNonElementCommandsNotProbed() {
        var p = new Fake();
        p.memory = 100 * MB;
        for (var c : List.of(List.of("GET", "k"), List.of("STRLEN", "k"), List.of("TYPE", "k"),
                List.of("LPOS", "l", "v"), List.of("ZSCORE", "z", "m"), List.of("EXISTS", "a", "b"))) {
            assertDoesNotThrow(() -> check(p, c.getFirst(), c.subList(1, c.size()).toArray(new String[0])));
        }
        assertEquals(List.of(), p.calls);
    }

    @Test
    void b1ZeroMeansUnlimited() {
        var unlimited = GuardPolicy.resolve(
                new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024, List.of(), 0L, null),
                GuardOverrides.none(), Env.TEST, "redis");
        var p = new Fake();
        p.memory = 100 * MB;
        p.counts = Map.of("HLEN", 10L);
        var a = List.of("h");
        assertDoesNotThrow(() -> guard.checkReadBytes(guard.resolve("HGETALL", a), a, p, unlimited));
        assertEquals(List.of(), p.calls);
    }

    @Test
    void h5RandomDistinctCountIsCappedByLength() {
        var p = new Fake();
        // 4 MB 的集合只有 10 个元素：正数 count 最多返回全部 10 个，不按 1000 个估算
        p.memory = 4 * MB;
        p.counts = Map.of("SCARD", 10L, "HLEN", 10L, "ZCARD", 10L);
        assertDoesNotThrow(() -> check(p, "SRANDMEMBER", "s", "1000"));
        assertDoesNotThrow(() -> check(p, "HRANDFIELD", "h", "1000", "WITHVALUES"));
        assertDoesNotThrow(() -> check(p, "ZRANDMEMBER", "z", "1000"));
        // 负数 count 允许重复，按绝对值估算
        rejected(p, "SRANDMEMBER", "s", "-1000");
    }

    @Test
    void h5MissingConfigFallsBackToDefault() {
        // 配置里没有 redis-max-read-bytes 时取默认 8 MB，不能变成不限
        var src = new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(
                Map.of("hub.guard.default-rows", "200", "hub.guard.max-rows", "1000"));
        var bound = new org.springframework.boot.context.properties.bind.Binder(src)
                .bind("hub.guard", GuardDefaults.class).get();
        assertEquals(8 * MB, bound.redisMaxReadBytes());
        var explicitZero = new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(
                Map.of("hub.guard.default-rows", "200", "hub.guard.redis-max-read-bytes", "0"));
        assertEquals(0L, new org.springframework.boot.context.properties.bind.Binder(explicitZero)
                .bind("hub.guard", GuardDefaults.class).get().redisMaxReadBytes());
        assertEquals(8 * MB, new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024, List.of(), null, null)
                .redisMaxReadBytes());
    }

    @Test
    void h5WholeReadsCountEveryElementPartialReadsSample() {
        var p = new Fake();
        p.memory = MB;
        p.counts = Map.of("HLEN", 10L, "LLEN", 10L);
        check(p, "HGETALL", "h");
        check(p, "LRANGE", "l", "0", "-1");
        assertEquals(List.of("MEMORY USAGE h SAMPLES 0", "MEMORY USAGE l"), p.calls);
    }
}
