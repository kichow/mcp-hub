package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.mcphub.core.ToolUserException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ClusterScannerTest {

    // 假节点：每个节点一次返回全部 key，并给出游标 0
    private final Map<String, List<String>> data = Map.of("a", List.of("a1", "a2", "a3"), "b", List.of("b1", "b2"));

    private final ClusterScanner scanner = new ClusterScanner(new ClusterScanner.NodeScanner() {
        @Override
        public List<String> masterIds() {
            // 故意乱序，验证扫描器自己排序
            return List.of("b", "a");
        }

        @Override
        public ClusterScanner.ScanPage scan(String nodeId, String cursor, String match, long count, String type) {
            return new ClusterScanner.ScanPage("0", data.get(nodeId));
        }
    });

    @Test
    void walksAllMastersWithCompositeCursor() {
        var p1 = scanner.scan("0", null, 10, null);
        assertEquals(List.of("a1", "a2", "a3"), p1.keys());
        assertEquals("b:0", p1.cursor());
        var p2 = scanner.scan(p1.cursor(), null, 10, null);
        assertEquals(List.of("b1", "b2"), p2.keys());
        assertEquals("0", p2.cursor());
    }

    @Test
    void unfinishedNodeKeepsItsCursor() {
        var partial = new ClusterScanner(new ClusterScanner.NodeScanner() {
            @Override
            public List<String> masterIds() {
                return List.of("a", "b");
            }

            @Override
            public ClusterScanner.ScanPage scan(String nodeId, String cursor, String match, long count, String type) {
                return new ClusterScanner.ScanPage("17", List.of(nodeId + cursor));
            }
        });
        var p = partial.scan("0", null, 10, null);
        assertEquals("a:17", p.cursor());
        var next = partial.scan("a:17", null, 10, null);
        assertEquals(List.of("a17"), next.keys());
    }

    @Test
    void emptyClusterFinishesImmediately() {
        var empty = new ClusterScanner(new ClusterScanner.NodeScanner() {
            @Override
            public List<String> masterIds() {
                return List.of();
            }

            @Override
            public ClusterScanner.ScanPage scan(String nodeId, String cursor, String match, long count, String type) {
                throw new AssertionError("不应被调用");
            }
        });
        var p = empty.scan("0", null, 10, null);
        assertEquals("0", p.cursor());
        assertEquals(List.of(), p.keys());
    }

    @Test
    void badCursorIsUserError() {
        assertThrows(ToolUserException.class, () -> scanner.scan("zzz:1", null, 10, null));
        assertThrows(ToolUserException.class, () -> scanner.scan("17", null, 10, null));
        assertThrows(ToolUserException.class, () -> scanner.scan("a:x", null, 10, null));
        assertThrows(ToolUserException.class, () -> scanner.scan("a:", null, 10, null));
    }

    private static io.lettuce.core.cluster.models.partitions.RedisClusterNode node(String id, List<Integer> slots,
            io.lettuce.core.cluster.models.partitions.RedisClusterNode.NodeFlag... flags) {
        var n = new io.lettuce.core.cluster.models.partitions.RedisClusterNode();
        n.setNodeId(id);
        n.setSlots(slots);
        n.setFlags(java.util.Set.of(flags));
        return n;
    }

    @Test
    void b4OnlyHealthyMastersWithSlotsAreScanned() {
        var master = io.lettuce.core.cluster.models.partitions.RedisClusterNode.NodeFlag.MASTER;
        var nodes = List.of(
                node("ok", List.of(1, 2), master),
                node("upstream", List.of(3), io.lettuce.core.cluster.models.partitions.RedisClusterNode.NodeFlag.UPSTREAM),
                node("failed", List.of(4), master, io.lettuce.core.cluster.models.partitions.RedisClusterNode.NodeFlag.FAIL),
                node("pfail", List.of(5), master,
                        io.lettuce.core.cluster.models.partitions.RedisClusterNode.NodeFlag.EVENTUAL_FAIL),
                node("noaddr", List.of(6), master, io.lettuce.core.cluster.models.partitions.RedisClusterNode.NodeFlag.NOADDR),
                node("noslots", List.of(), master),
                node("replica", List.of(), io.lettuce.core.cluster.models.partitions.RedisClusterNode.NodeFlag.REPLICA));
        // H5：只是疑似下线（PFAIL）的主节点仍然扫描，只排除已确认 FAIL、NOADDR 和没有槽位的
        assertEquals(java.util.Set.of("ok", "upstream", "pfail"),
                java.util.Set.copyOf(RedisHandle.scannableMasters(nodes)));
    }

    @Test
    void h5IncompleteSlotCoverageIsUserError() {
        var master = io.lettuce.core.cluster.models.partitions.RedisClusterNode.NodeFlag.MASTER;
        var half = new java.util.ArrayList<Integer>();
        for (int i = 0; i < 8192; i++) {
            half.add(i);
        }
        var rest = new java.util.ArrayList<Integer>();
        for (int i = 8192; i < 16384; i++) {
            rest.add(i);
        }
        var nodes = List.of(node("a", half, master), node("b", rest, master,
                io.lettuce.core.cluster.models.partitions.RedisClusterNode.NodeFlag.FAIL));
        var e = assertThrows(ToolUserException.class,
                () -> RedisHandle.requireFullCoverage(nodes, RedisHandle.scannableMasters(nodes)));
        assertEquals("集群拓扑变化中（覆盖 8192/16384 槽位），请稍后从 0 重新扫描", e.getMessage());
        var healthy = List.of(node("a", half, master), node("b", rest, master));
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                () -> RedisHandle.requireFullCoverage(healthy, RedisHandle.scannableMasters(healthy)));
    }

    @Test
    void h8OverlappingSlotsAreNotCountedTwice() {
        // 迁移中两个主节点都声明同一半槽位：按槽位去重后只覆盖一半
        var master = io.lettuce.core.cluster.models.partitions.RedisClusterNode.NodeFlag.MASTER;
        var half = new java.util.ArrayList<Integer>();
        for (int i = 0; i < 8192; i++) {
            half.add(i);
        }
        var nodes = List.of(node("a", half, master), node("b", half, master));
        var e = assertThrows(ToolUserException.class,
                () -> RedisHandle.requireFullCoverage(nodes, RedisHandle.scannableMasters(nodes)));
        assertEquals("集群拓扑变化中（覆盖 8192/16384 槽位），请稍后从 0 重新扫描", e.getMessage());
    }
}
