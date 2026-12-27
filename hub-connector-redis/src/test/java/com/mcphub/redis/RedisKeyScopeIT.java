package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Caller;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolInvocation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * 按 key 前缀限定范围：数据源只允许 scope:，调用方再缩小到 scope:a:。
 */
class RedisKeyScopeIT {

    // 调用方可查的前缀
    private static final Set<String> MINE = Set.of("scope:a:");

    private static RedisHandle scoped;
    private static RedisHandle open;
    private static DatasourceDef scopedDef;

    @BeforeAll
    static void setUp() {
        TestRedis.cli("SET", "scope:a:1", "a1");
        TestRedis.cli("SET", "scope:a:2", "a2");
        TestRedis.cli("SET", "scope:b:1", "b1");
        TestRedis.cli("SET", "other:x", "x");
        // 元素个数超过上限的 hash：范围外时应先按范围拒绝，不能先查出它有多大
        List<String> big = new ArrayList<>(List.of("HSET", "other:big"));
        for (int i = 0; i < 1100; i++) {
            big.add("f" + i);
            big.add("v");
        }
        TestRedis.cli(big.toArray(String[]::new));
        Map<String, String> config = new HashMap<>(TestRedis.def().config());
        config.put("allowedKeyPrefixes", " scope: ");
        DatasourceDef base = TestRedis.def();
        scopedDef = new DatasourceDef(base.id(), base.code(), base.name(), base.type(), base.env(), base.remark(),
                config, Map.of(), base.guard(), true, false, 1);
        scoped = (RedisHandle) new RedisConnector().open(scopedDef, TestRedis.policy(scopedDef));
        open = (RedisHandle) new RedisConnector().open(TestRedis.def(), TestRedis.policy(TestRedis.def()));
    }

    @AfterAll
    static void tearDown() {
        scoped.close();
        open.close();
    }

    @Test
    void keysOutsideScopeAreDenied() {
        assertEquals("a1", scoped.execute("GET", List.of("scope:a:1"), MINE));
        // 数据源允许、调用方不允许
        assertDenied(() -> scoped.execute("GET", List.of("scope:b:1"), MINE));
        assertEquals("b1", scoped.execute("GET", List.of("scope:b:1"), Set.of()));
        // 数据源不允许：调用方不另外限定也拒绝
        assertDenied(() -> scoped.execute("GET", List.of("other:x"), Set.of()));
        // 多个 key 里有一个在范围外就整条拒绝
        assertDenied(() -> scoped.execute("MGET", List.of("scope:a:1", "other:x"), MINE));
        assertDenied(() -> scoped.execute("MEMORY", List.of("USAGE", "other:x"), MINE));
        // 先查范围，再查大小：范围外的大 key 报的是不在范围内，而不是元素过多
        assertDenied(() -> scoped.execute("HGETALL", List.of("other:big"), MINE));
        // 不限范围的数据源照常
        assertEquals("x", open.execute("GET", List.of("other:x")));
    }

    @Test
    void scanReturnsOnlyKeysInScope() {
        assertEquals(new TreeSet<>(List.of("scope:a:1", "scope:a:2")), scanAll(scoped, MINE));
        assertEquals(new TreeSet<>(List.of("scope:a:1", "scope:a:2", "scope:b:1")), scanAll(scoped, Set.of()));
        assertTrue(scanAll(open, Set.of()).contains("other:x"));
    }

    @Test
    void slowlogNeedsUnrestrictedScope() {
        assertDenied(() -> scoped.execute("SLOWLOG", List.of("GET", "10"), Set.of()));
        assertDoesNotThrow(() -> scoped.execute("SLOWLOG", List.of("LEN"), MINE));
        assertDoesNotThrow(() -> scoped.execute("INFO", List.of("server"), MINE));
        assertDoesNotThrow(() -> open.execute("SLOWLOG", List.of("GET", "10")));
    }

    @Test
    void keyInfoFollowsScope() {
        assertEquals("string", scoped.keyInfo("scope:a:1", MINE).type());
        assertDenied(() -> scoped.keyInfo("scope:b:1", MINE));
    }

    @Test
    void toolsPassCallerPrefixes() {
        var tool = new RedisToolProvider().tools().stream().filter(t -> t.name().equals("redis_command"))
                .findFirst().orElseThrow();
        var mine = new DataPermission(Set.of(), MINE, Set.of(), false);
        var allowed = new ToolInvocation(new Caller(1, "u"), scopedDef, scoped, TestRedis.policy(scopedDef),
                Map.of("datasource", "it", "command", "GET", "args", List.of("scope:a:2")), mine);
        assertEquals("a2", tool.call(allowed).content());
        var denied = new ToolInvocation(new Caller(1, "u"), scopedDef, scoped, TestRedis.policy(scopedDef),
                Map.of("datasource", "it", "command", "GET", "args", List.of("scope:b:1")), mine);
        assertDenied(() -> tool.call(denied));
    }

    // 从头扫到尾，返回全部 key
    private static Set<String> scanAll(RedisHandle h, Set<String> prefixes) {
        Set<String> out = new TreeSet<>();
        String cursor = "0";
        do {
            var page = (List<?>) h.execute("SCAN", List.of(cursor, "COUNT", "1000"), prefixes);
            cursor = (String) page.get(0);
            for (Object k : (List<?>) page.get(1)) {
                String key = (String) k;
                // 其他测试写的 key 不在 scope: 下，不受影响
                if (key.startsWith("scope:") || key.startsWith("other:")) {
                    out.add(key);
                }
            }
        } while (!cursor.equals("0"));
        return out;
    }

    private static void assertDenied(Executable call) {
        var e = assertThrows(GuardRejectedException.class, call);
        assertEquals("KEY_DENIED", e.rule(), e.getMessage());
    }
}
