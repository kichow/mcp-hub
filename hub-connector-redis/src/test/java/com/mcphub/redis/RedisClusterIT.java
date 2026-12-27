package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.mcphub.core.DatasourceDef;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * 3 主 3 从集群：多 key 命令按槽位拆分（B7），主节点故障切换后 SCAN 恢复（B4，最后执行，会停掉一个主节点）。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RedisClusterIT {

    private static TestRedisCluster cluster;
    private static RedisHandle handle;
    private static final List<String> KEYS = new ArrayList<>();

    @BeforeAll
    static void start() {
        cluster = new TestRedisCluster();
        for (int i = 0; i < 60; i++) {
            String k = "ck" + i;
            KEYS.add(k);
            cluster.cli(cluster.base, "SET", k, "v" + i);
        }
        var def = cluster.def();
        handle = (RedisHandle) new RedisConnector().open(def, TestRedis.policy(def));
    }

    @AfterAll
    static void stop() {
        if (handle != null) {
            handle.close();
        }
        if (cluster != null) {
            cluster.close();
        }
    }

    // 从头扫到尾，返回全部 key
    private static Set<String> scanAll() {
        Set<String> out = new HashSet<>();
        String cursor = "0";
        do {
            var page = (List<?>) handle.execute("SCAN", List.of(cursor, "MATCH", "ck*", "COUNT", "100"));
            cursor = (String) page.get(0);
            for (Object k : (List<?>) page.get(1)) {
                out.add((String) k);
            }
        } while (!cursor.equals("0"));
        return out;
    }

    @Test
    @Order(1)
    void b7MgetAndExistsAcrossSlots() {
        // ck0、ck1、ck2 落在不同槽位，逐个槽位发送后按原顺序合并
        assertEquals(Arrays.asList("v0", null, "v1", "v2", "v0"),
                handle.execute("MGET", List.of("ck0", "nope", "ck1", "ck2", "ck0")));
        assertEquals(4L, handle.execute("EXISTS", List.of("ck0", "ck1", "nope", "ck2", "ck0")));
        // 同一个槽位（hashtag）照常一次发送
        cluster.cli(cluster.base, "SET", "{t}a", "1");
        cluster.cli(cluster.base, "SET", "{t}b", "2");
        assertEquals(List.of("1", "2"), handle.execute("MGET", List.of("{t}a", "{t}b")));
    }

    @Test
    @Order(2)
    void scanCoversAllMasters() {
        assertEquals(Set.copyOf(KEYS), scanAll());
    }

    @Test
    @Order(2)
    void scanInKeyScopeAcrossMasters() {
        var base = cluster.def();
        Map<String, String> config = new HashMap<>(base.config());
        config.put("allowedKeyPrefixes", "ck1");
        var def = new DatasourceDef(base.id(), base.code(), base.name(), base.type(), base.env(), base.remark(),
                config, Map.of(), base.guard(), true, false, 1);
        try (var scoped = (RedisHandle) new RedisConnector().open(def, TestRedis.policy(def))) {
            Set<String> out = new HashSet<>();
            String cursor = "0";
            do {
                var page = (List<?>) scoped.execute("SCAN", List.of(cursor, "MATCH", "ck*", "COUNT", "100"));
                cursor = (String) page.get(0);
                for (Object k : (List<?>) page.get(1)) {
                    out.add((String) k);
                }
            } while (!cursor.equals("0"));
            assertEquals(KEYS.stream().filter(k -> k.startsWith("ck1")).collect(java.util.stream.Collectors.toSet()), out);
            assertEquals("v1", scoped.execute("GET", List.of("ck1")));
            assertThrows(com.mcphub.core.GuardRejectedException.class, () -> scoped.execute("GET", List.of("ck2")));
        }
    }

    @Test
    @Order(3)
    void b4ScanRecoversAfterMasterFailover() {
        int victim = cluster.aMasterPort();
        cluster.cli(victim, "SHUTDOWN", "NOSAVE");
        // 副本接管槽位、客户端刷新拓扑后，SCAN 恢复并能扫到全部 key
        long deadline = System.nanoTime() + 90_000_000_000L;
        Throwable last = null;
        while (System.nanoTime() < deadline) {
            Set<String> got;
            try {
                got = scanAll();
            } catch (RuntimeException e) {
                // 切换过程中报错可以接受（含「集群拓扑变化中」），但不能悄悄返回不完整的结果
                last = e;
                TestRedisCluster.sleep(500);
                continue;
            }
            assertEquals(Set.copyOf(KEYS), got, "SCAN 返回了不完整的结果");
            return;
        }
        throw new AssertionError("主节点切换后 SCAN 没有恢复", last);
    }
}
