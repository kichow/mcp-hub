package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Env;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * B16：key 位置、集群单节点、选项解析都由命令描述表给出；B15：白名单补充的命令。
 */
class CommandTableTest {

    private final RedisGuard guard = new RedisGuard();
    private final GuardPolicy policy = GuardPolicy.resolve(
            new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024, List.of(), 8L * 1024 * 1024, null),
            GuardOverrides.none(), Env.TEST, "redis");

    private List<Integer> keys(String cmd, String... args) {
        return guard.resolve(cmd, List.of(args)).keyIndexes(args.length);
    }

    @Test
    void b16KeyPositionsComeFromTheTable() {
        assertEquals(List.of(0), keys("GET", "k"));
        assertEquals(List.of(0, 1, 2), keys("MGET", "a", "b", "c"));
        assertEquals(List.of(0, 1), keys("EXISTS", "a", "b"));
        assertEquals(List.of(0), keys("HMGET", "h", "f1", "f2"));
        assertEquals(List.of(1), keys("MEMORY", "USAGE", "k"));
        assertEquals(List.of(1), keys("OBJECT", "ENCODING", "k"));
        assertEquals(List.of(1), keys("XINFO", "STREAM", "s"));
        assertEquals(List.of(), keys("SCAN", "0"));
        assertEquals(List.of(), keys("INFO"));
        assertEquals(List.of(), keys("SLOWLOG", "LEN"));
        assertEquals(List.of(), keys("DBSIZE"));
    }

    @Test
    void b16SingleNodeFlagComesFromTheTable() {
        for (var c : List.of(List.of("DBSIZE"), List.of("INFO"), List.of("SLOWLOG", "GET"), List.of("SLOWLOG", "LEN"))) {
            assertTrue(guard.resolve(c.getFirst(), c.subList(1, c.size())).singleNode(), c.toString());
        }
        assertFalse(guard.resolve("GET", List.of("k")).singleNode());
        // SCAN 虽然没有 key，但已按主节点逐个扫描
        assertFalse(guard.resolve("SCAN", List.of("0")).singleNode());
    }

    @Test
    void b16SubcommandKeysAreNotCommandNames() {
        // 描述表里 "SLOWLOG GET" 这样的键不能直接当命令名用，否则参数会被当成别的子命令发出去
        assertThrows(GuardRejectedException.class, () -> guard.resolve("SLOWLOG GET", List.of("RESET")));
        assertThrows(GuardRejectedException.class, () -> guard.resolve("memory usage", List.of("USAGE", "k")));
    }

    @Test
    void b16OptionsAreCheckedPerCommand() {
        // 每条命令只接受自己的选项：SCAN 不认 LIMIT，ZRANGEBYLEX 不认 WITHSCORES
        var e = assertThrows(GuardRejectedException.class,
                () -> guard.resolve("SCAN", List.of("0", "LIMIT", "0", "1")));
        assertEquals("不支持的选项：LIMIT", e.getMessage());
        assertThrows(GuardRejectedException.class,
                () -> guard.resolve("ZRANGEBYLEX", List.of("z", "-", "+", "WITHSCORES")));
        assertThrows(GuardRejectedException.class, () -> guard.resolve("SSCAN", List.of("s", "0", "NOVALUES")));
        assertDoesNotThrow(() -> guard.resolve("HSCAN", List.of("h", "0", "NOVALUES")));
    }

    @Test
    void b15NewReadOnlyCommandsAllowed() {
        assertEquals(ReplyShape.ARRAY, guard.resolve("ZREVRANGEBYLEX", List.of("z", "+", "-")).shape());
        assertEquals(ReplyShape.INTEGER, guard.resolve("EXPIRETIME", List.of("k")).shape());
        assertEquals(ReplyShape.INTEGER, guard.resolve("PEXPIRETIME", List.of("k")).shape());
        assertEquals(ReplyShape.ARRAY, guard.resolve("XINFO", List.of("CONSUMERS", "s", "g")).shape());
        assertEquals(List.of(1), keys("XINFO", "CONSUMERS", "s", "g"));
        assertEquals(ReplyShape.BULK, guard.resolve("ZRANDMEMBER", List.of("z")).shape());
        assertEquals(ReplyShape.ARRAY, guard.resolve("ZRANDMEMBER", List.of("z", "3", "WITHSCORES")).shape());
        // XINFO CONSUMERS 必须给出流和消费组
        assertThrows(GuardRejectedException.class, () -> guard.resolve("XINFO", List.of("CONSUMERS", "s")));
    }

    @Test
    void b15ZrevrangebylexLimitChecked() {
        var spec = guard.resolve("ZREVRANGEBYLEX", List.of("z", "+", "-"));
        assertThrows(GuardRejectedException.class, () -> guard.enforce(spec, List.of("z", "+", "-"), (c, k) -> 5000, policy));
        var limited = List.of("z", "+", "-", "LIMIT", "0", "10");
        assertDoesNotThrow(() -> guard.enforce(guard.resolve("ZREVRANGEBYLEX", limited), limited, (c, k) -> 5000, policy));
    }

    @Test
    void b15ZrandmemberCountBoundedLikeSrandmember() {
        var big = List.of("z", "-100000000");
        var e = assertThrows(GuardRejectedException.class,
                () -> guard.enforce(guard.resolve("ZRANDMEMBER", big), big, (c, k) -> 0, policy));
        assertEquals("TOO_MANY_ELEMENTS", e.rule());
        var ok = List.of("z", "-100", "WITHSCORES");
        assertDoesNotThrow(() -> guard.enforce(guard.resolve("ZRANDMEMBER", ok), ok, (c, k) -> 0, policy));
        assertThrows(GuardRejectedException.class,
                () -> guard.resolve("ZRANDMEMBER", List.of("z", "5", "WITHSCORES", "WITHSCORES")));
    }

    @Test
    void b8ServerTextCommandsAreMarked() {
        assertTrue(guard.resolve("INFO", List.of()).serverText());
        assertTrue(guard.resolve("SLOWLOG", List.of("GET", "10")).serverText());
        assertTrue(guard.resolve("CLUSTER", List.of("INFO")).serverText());
        // 集群状态在各节点一致，集群模式下照常执行；其他 CLUSTER 子命令仍不允许
        assertFalse(guard.resolve("CLUSTER", List.of("INFO")).singleNode());
        assertThrows(GuardRejectedException.class, () -> guard.resolve("CLUSTER", List.of("NODES")));
        assertThrows(GuardRejectedException.class, () -> guard.resolve("CLUSTER", List.of("INFO", "x")));
        assertFalse(guard.resolve("GET", List.of("k")).serverText());
    }
}
