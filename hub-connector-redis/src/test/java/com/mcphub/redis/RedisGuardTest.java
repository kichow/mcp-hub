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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RedisGuardTest {

    private final RedisGuard guard = new RedisGuard();
    private final GuardPolicy policy = GuardPolicy.resolve(
            new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024, List.of(), 8L * 1024 * 1024, null),
            GuardOverrides.none(), Env.TEST, "redis");

    private static GuardRejectedException assertRule(String rule, Runnable r) {
        var e = assertThrows(GuardRejectedException.class, r::run);
        assertEquals(rule, e.rule());
        return e;
    }

    private List<String> enforce(String cmd, List<String> args, long size) {
        return guard.enforce(guard.resolve(cmd, args), args, (c, k) -> size, policy);
    }

    @ParameterizedTest
    @ValueSource(strings = {"KEYS", "SET", "DEL", "FLUSHALL", "FLUSHDB", "CONFIG", "EVAL", "SCRIPT", "SHUTDOWN",
            "MONITOR", "SUBSCRIBE", "CLIENT", "DEBUG", "MIGRATE", "HSET", "EXPIRE", "RENAME", "ZRANGESTORE",
            "SINTERSTORE", "SORT", "OBJECT HELP", "CLUSTER", "GET ", " GET", "GET\nSET", "", "MEMORY"})
    void denied(String cmd) {
        assertRule("COMMAND_DENIED", () -> guard.resolve(cmd, List.of("k")));
    }

    @Test
    void deniedMessageSuggestsScan() {
        var e = assertRule("COMMAND_DENIED", () -> guard.resolve("KEYS", List.of("*")));
        assertTrue(e.getMessage().contains("只读") && e.getMessage().contains("SCAN"));
    }

    @Test
    void nullCommandDenied() {
        assertRule("COMMAND_DENIED", () -> guard.resolve(null, List.of()));
    }

    @Test
    void caseInsensitive() {
        assertEquals("GET", guard.resolve("get", List.of("k")).name());
        assertEquals("HGETALL", guard.resolve("hGetAll", List.of("k")).name());
    }

    @Test
    void subcommands() {
        assertEquals("MEMORY USAGE", guard.resolve("MEMORY", List.of("USAGE", "k")).name());
        assertEquals("MEMORY USAGE", guard.resolve("memory", List.of("usage", "k")).name());
        assertRule("COMMAND_DENIED", () -> guard.resolve("MEMORY", List.of("PURGE")));
        assertRule("COMMAND_DENIED", () -> guard.resolve("MEMORY", List.of()));
        assertRule("COMMAND_DENIED", () -> guard.resolve("SLOWLOG", List.of("RESET")));
        assertRule("COMMAND_DENIED", () -> guard.resolve("OBJECT", List.of("HELP")));
        assertRule("COMMAND_DENIED", () -> guard.resolve("XINFO", List.of("CONSUMERS", "s", "g", "x")));
        assertRule("COMMAND_DENIED", () -> guard.resolve("XINFO", List.of("HELP")));
        assertEquals("XINFO STREAM", guard.resolve("XINFO", List.of("STREAM", "s")).name());
        assertEquals("XINFO GROUPS", guard.resolve("XINFO", List.of("GROUPS", "s")).name());
        assertEquals("OBJECT FREQ", guard.resolve("OBJECT", List.of("FREQ", "k")).name());
        assertEquals("SLOWLOG LEN", guard.resolve("SLOWLOG", List.of("LEN")).name());
    }

    @Test
    void subcommandExtraArgsDenied() {
        // XINFO STREAM ... FULL 会取回整条流，MEMORY USAGE ... SAMPLES 0 会遍历整个集合
        assertRule("COMMAND_DENIED", () -> guard.resolve("XINFO", List.of("STREAM", "s", "FULL", "COUNT", "0")));
        assertRule("COMMAND_DENIED", () -> guard.resolve("MEMORY", List.of("USAGE", "k", "SAMPLES", "0")));
        assertRule("COMMAND_DENIED", () -> guard.resolve("OBJECT", List.of("ENCODING", "k", "x")));
        assertRule("COMMAND_DENIED", () -> guard.resolve("SLOWLOG", List.of("LEN", "x")));
        assertRule("COMMAND_DENIED", () -> guard.resolve("SLOWLOG", List.of("GET", "1", "2")));
    }

    @Test
    void replyShapesFollowArguments() {
        assertEquals(ReplyShape.BULK, guard.resolve("GET", List.of("k")).shape());
        assertEquals(ReplyShape.INTEGER, guard.resolve("HLEN", List.of("k")).shape());
        assertEquals(ReplyShape.STATUS, guard.resolve("TYPE", List.of("k")).shape());
        assertEquals(ReplyShape.ARRAY, guard.resolve("HGETALL", List.of("k")).shape());
        assertEquals(ReplyShape.BULK, guard.resolve("SRANDMEMBER", List.of("k")).shape());
        assertEquals(ReplyShape.ARRAY, guard.resolve("SRANDMEMBER", List.of("k", "3")).shape());
        assertEquals(ReplyShape.INTEGER, guard.resolve("LPOS", List.of("k", "v")).shape());
        assertEquals(ReplyShape.ARRAY, guard.resolve("LPOS", List.of("k", "v", "COUNT", "2")).shape());
        assertEquals(ReplyShape.INTEGER, guard.resolve("ZRANK", List.of("k", "m")).shape());
        assertEquals(ReplyShape.ARRAY, guard.resolve("ZRANK", List.of("k", "m", "WITHSCORE")).shape());
        assertEquals(ReplyShape.BULK, guard.resolve("OBJECT", List.of("ENCODING", "k")).shape());
        assertEquals(ReplyShape.INTEGER, guard.resolve("OBJECT", List.of("IDLETIME", "k")).shape());
    }

    @Test
    void hgetallOverLimitRejected() {
        var spec = guard.resolve("HGETALL", List.of("h"));
        var e = assertRule("TOO_MANY_ELEMENTS", () -> guard.enforce(spec, List.of("h"), (c, k) -> 5000, policy));
        assertTrue(e.getMessage().contains("HSCAN"));
        assertTrue(e.getMessage().contains("5000") && e.getMessage().contains("1000"));
    }

    @Test
    void hgetallUnderLimitPasses() {
        var args = List.of("h");
        assertEquals(args, guard.enforce(guard.resolve("HGETALL", args), args, (c, k) -> 10, policy));
    }

    @Test
    void sizeCommandMatchesType() {
        var seen = new ArrayList<String>();
        for (var c : List.of("HKEYS", "HVALS", "HGETALL")) {
            guard.enforce(guard.resolve(c, List.of("k")), List.of("k"), (cmd, k) -> {
                seen.add(cmd + " " + k);
                return 1;
            }, policy);
        }
        guard.enforce(guard.resolve("SMEMBERS", List.of("k")), List.of("k"), (cmd, k) -> {
            seen.add(cmd);
            return 1;
        }, policy);
        assertEquals(List.of("HLEN k", "HLEN k", "HLEN k", "SCARD"), seen);
    }

    @Test
    void smembersOverLimitSuggestsSscan() {
        var e = assertRule("TOO_MANY_ELEMENTS", () -> enforce("SMEMBERS", List.of("s"), 5000));
        assertTrue(e.getMessage().contains("SSCAN"));
    }

    @Test
    void lrangeComputesRange() {
        var spec = guard.resolve("LRANGE", List.of("l", "0", "-1"));
        var e = assertRule("TOO_MANY_ELEMENTS",
                () -> guard.enforce(spec, List.of("l", "0", "-1"), (c, k) -> 5000, policy));
        assertTrue(e.getMessage().contains("LRANGE"));
        assertDoesNotThrow(() -> guard.enforce(spec, List.of("l", "0", "9"), (c, k) -> 5000, policy));
    }

    @Test
    void lrangeNegativeWindowsUseLength() {
        // 最后 10 个：长度 5000 时只取 10 个
        assertDoesNotThrow(() -> enforce("LRANGE", List.of("l", "-10", "-1"), 5000));
        // 长度 5000 取 [10, 4000] 超限
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("LRANGE", List.of("l", "10", "4000"), 5000));
        // 越界的 stop 按长度截断：长度 20 取 [0, 100000] 实际 20 个
        assertDoesNotThrow(() -> enforce("LRANGE", List.of("l", "0", "100000"), 20));
        // 空窗口
        assertDoesNotThrow(() -> enforce("LRANGE", List.of("l", "10", "5"), 5000));
    }

    @Test
    void zrangeByIndexUsesCard() {
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("ZRANGE", List.of("z", "0", "-1"), 5000));
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("ZREVRANGE", List.of("z", "0", "-1", "WITHSCORES"), 5000));
        assertDoesNotThrow(() -> enforce("ZRANGE", List.of("z", "0", "99"), 5000));
    }

    @Test
    void zrangeByScoreOptionUsesLimitRules() {
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("ZRANGE", List.of("z", "-inf", "+inf", "BYSCORE"), 5000));
        assertDoesNotThrow(() -> enforce("ZRANGE",
                List.of("z", "-inf", "+inf", "byscore", "LIMIT", "0", "10"), 5000));
        assertEquals(SizeCheck.ZSET_BY_SCORE,
                guard.resolve("ZRANGE", List.of("z", "a", "b", "BYLEX")).sizeCheck());
        assertEquals(SizeCheck.ZSET_RANGE, guard.resolve("ZRANGE", List.of("z", "0", "1")).sizeCheck());
    }

    @Test
    void zrangeByScoreWithoutLimitChecksCard() {
        var all = List.of("z", "-inf", "+inf");
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("ZRANGEBYSCORE", all, 5000));
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("ZREVRANGEBYSCORE", List.of("z", "+inf", "-inf"), 5000));
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("ZRANGEBYLEX", List.of("z", "-", "+"), 5000));
        assertDoesNotThrow(() -> enforce("ZRANGEBYSCORE", all, 10));
        var limited = List.of("z", "-inf", "+inf", "LIMIT", "0", "10");
        assertDoesNotThrow(() -> enforce("ZRANGEBYSCORE", limited, 5000));
    }

    @Test
    void zrangeByScoreLimitCountTooBigOrNegative() {
        // LIMIT 的 count 为负表示不限数量，按全量处理；过大同样拒绝
        assertRule("TOO_MANY_ELEMENTS",
                () -> enforce("ZRANGEBYSCORE", List.of("z", "-inf", "+inf", "LIMIT", "0", "-1"), 5000));
        assertRule("TOO_MANY_ELEMENTS",
                () -> enforce("ZRANGEBYSCORE", List.of("z", "-inf", "+inf", "LIMIT", "0", "2000"), 5000));
    }

    @Test
    void xrangeWithoutCountChecksLen() {
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("XRANGE", List.of("s", "-", "+"), 5000));
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("XREVRANGE", List.of("s", "+", "-"), 5000));
        assertDoesNotThrow(() -> enforce("XRANGE", List.of("s", "-", "+", "COUNT", "10"), 5000));
        var e = assertRule("TOO_MANY_ELEMENTS", () -> enforce("XRANGE", List.of("s", "-", "+", "COUNT", "5000"), 5000));
        assertTrue(e.getMessage().contains("COUNT"));
        assertDoesNotThrow(() -> enforce("XRANGE", List.of("s", "-", "+"), 10));
    }

    @Test
    void mgetTooManyKeys() {
        var keys = new ArrayList<String>();
        for (int i = 0; i < 1001; i++) {
            keys.add("k" + i);
        }
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("MGET", keys, 0));
        assertDoesNotThrow(() -> enforce("MGET", keys.subList(0, 1000), 0));
    }

    @Test
    void hmgetCountsFieldsNotKey() {
        var args = new ArrayList<String>();
        args.add("h");
        for (int i = 0; i < 1000; i++) {
            args.add("f" + i);
        }
        assertDoesNotThrow(() -> enforce("HMGET", args, 0));
        args.add("extra");
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("HMGET", args, 0));
    }

    @Test
    void scanCountCapped() {
        var args = List.of("0", "MATCH", "a*", "COUNT", "99999");
        assertEquals(List.of("0", "MATCH", "a*", "COUNT", "1000"),
                guard.enforce(guard.resolve("SCAN", args), args, (c, k) -> 0, policy));
    }

    @Test
    void scanCountUntouchedWhenSmallOrMissing() {
        var small = List.of("0", "COUNT", "50", "TYPE", "string");
        assertEquals(small, enforce("SCAN", small, 0));
        var none = List.of("0", "MATCH", "a*");
        assertEquals(none, enforce("SCAN", none, 0));
    }

    @Test
    void scanMatchPatternEqualToCountIsNotMistaken() {
        // MATCH 的值恰好是 COUNT，不能被当成选项
        var args = List.of("0", "MATCH", "COUNT", "COUNT", "5000");
        assertEquals(List.of("0", "MATCH", "COUNT", "COUNT", "1000"), enforce("SCAN", args, 0));
        var args2 = List.of("0", "MATCH", "COUNT");
        assertEquals(args2, enforce("SCAN", args2, 0));
    }

    @Test
    void hscanCountCappedKeepsKeyAndCursor() {
        var args = List.of("h", "0", "COUNT", "100000", "NOVALUES");
        assertEquals(List.of("h", "0", "COUNT", "1000", "NOVALUES"), enforce("HSCAN", args, 0));
        assertEquals(List.of("s", "0", "count", "1000"), enforce("SSCAN", List.of("s", "0", "count", "5000"), 0));
        assertEquals(List.of("z", "0", "COUNT", "1000"), enforce("ZSCAN", List.of("z", "0", "COUNT", "5000"), 0));
    }

    @Test
    void randomCountsBounded() {
        // 负数 count 允许重复，可构造出任意大的返回
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("SRANDMEMBER", List.of("s", "-100000000"), 0));
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("HRANDFIELD", List.of("h", "100000", "WITHVALUES"), 0));
        assertDoesNotThrow(() -> enforce("SRANDMEMBER", List.of("s", "-100"), 0));
        assertDoesNotThrow(() -> enforce("SRANDMEMBER", List.of("s"), 0));
    }

    @Test
    void lposCountBounded() {
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("LPOS", List.of("l", "v", "COUNT", "0"), 0));
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("LPOS", List.of("l", "v", "COUNT", "5000"), 0));
        assertDoesNotThrow(() -> enforce("LPOS", List.of("l", "v", "COUNT", "5"), 0));
        assertDoesNotThrow(() -> enforce("LPOS", List.of("l", "v"), 0));
    }

    @Test
    void slowlogGetCountBounded() {
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("SLOWLOG", List.of("GET", "-1"), 0));
        assertRule("TOO_MANY_ELEMENTS", () -> enforce("SLOWLOG", List.of("GET", "5000"), 0));
        assertDoesNotThrow(() -> enforce("SLOWLOG", List.of("GET", "10"), 0));
        assertDoesNotThrow(() -> enforce("SLOWLOG", List.of("GET"), 0));
    }

    @Test
    void rejectionMessageSuggestsScan() {
        var e = assertRule("TOO_MANY_ELEMENTS", () -> enforce("HGETALL", List.of("h"), 5000));
        assertTrue(e.getMessage().contains("HSCAN"));
    }

    @Test
    void unparsableRangeIsLeftToRedis() {
        // 非数字的范围参数交给 Redis 报语法错误，护栏不抛出
        assertDoesNotThrow(() -> enforce("LRANGE", List.of("l", "a", "b"), 5000));
    }

    @Test
    void nullArgsTreatedAsEmpty() {
        assertRule("COMMAND_DENIED", () -> guard.resolve("MEMORY", null));
    }

    @Test
    void duplicateOptionsDenied() {
        // Redis 取最后一个选项，护栏只看第一个，重复必须拒绝
        assertDuplicate("ZRANGEBYSCORE", List.of("z", "-inf", "+inf", "LIMIT", "0", "10", "LIMIT", "0", "-1"));
        assertDuplicate("XRANGE", List.of("s", "-", "+", "COUNT", "10", "COUNT", "100000"));
        assertDuplicate("LPOS", List.of("l", "v", "COUNT", "5", "COUNT", "0"));
        assertDuplicate("SCAN", List.of("0", "COUNT", "10", "COUNT", "99999"));
        assertDuplicate("SCAN", List.of("0", "MATCH", "a", "match", "b"));
        assertDuplicate("HSCAN", List.of("h", "0", "COUNT", "10", "count", "5000"));
        assertDuplicate("ZRANGE", List.of("z", "0", "1", "BYSCORE", "BYSCORE"));
        assertDuplicate("ZRANGE", List.of("z", "0", "1", "WITHSCORES", "withscores"));
        assertDuplicate("ZRANGE", List.of("z", "0", "1", "BYSCORE", "LIMIT", "0", "5", "limit", "0", "-1"));
        assertDuplicate("HRANDFIELD", List.of("h", "5", "WITHVALUES", "WITHVALUES"));
    }

    @Test
    void optionValuesAreNotKeywords() {
        // 值恰好叫 COUNT、LIMIT 不算重复
        assertDoesNotThrow(() -> guard.resolve("SCAN", List.of("0", "MATCH", "COUNT", "COUNT", "5")));
        assertDoesNotThrow(() -> guard.resolve("SCAN", List.of("0", "MATCH", "LIMIT", "TYPE", "LIMIT")));
        assertDoesNotThrow(() -> guard.resolve("ZRANGEBYSCORE", List.of("z", "-inf", "+inf", "LIMIT", "0", "10")));
        assertDoesNotThrow(() -> guard.resolve("LPOS", List.of("l", "COUNT", "RANK", "2", "COUNT", "3")));
    }

    @Test
    void zscanNoscoresAcceptedAndCountStillCapped() {
        var args = List.of("z", "0", "NOSCORES", "COUNT", "99999");
        assertEquals(List.of("z", "0", "NOSCORES", "COUNT", "1000"), enforce("ZSCAN", args, 0));
    }

    @Test
    void unknownOptionsDenied() {
        // 不认识的选项后面可能藏着 COUNT 或重复选项，护栏无法继续检查，直接拒绝
        var e = assertRule("COMMAND_DENIED", () -> guard.resolve("ZSCAN", List.of("z", "0", "FOO", "COUNT", "5")));
        assertEquals("不支持的选项：FOO", e.getMessage());
        assertRule("COMMAND_DENIED", () -> guard.resolve("SCAN", List.of("0", "BOGUS", "COUNT", "99999")));
        assertRule("COMMAND_DENIED",
                () -> guard.resolve("ZRANGEBYSCORE", List.of("z", "-inf", "+inf", "FOO", "LIMIT", "0", "-1")));
        assertRule("COMMAND_DENIED", () -> guard.resolve("XRANGE", List.of("s", "-", "+", "FOO", "COUNT", "5")));
        // 绕过 resolve 直接调用 enforce 时，COUNT 封顶同样不放过不认识的选项
        var spec = guard.resolve("SCAN", List.of("0"));
        assertRule("COMMAND_DENIED",
                () -> guard.enforce(spec, List.of("0", "FOO", "COUNT", "99999"), (c, k) -> 0, policy));
    }

    private void assertDuplicate(String cmd, List<String> args) {
        var e = assertRule("COMMAND_DENIED", () -> guard.resolve(cmd, args));
        assertTrue(e.getMessage().contains("同一选项不能重复出现"));
    }
}
