package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.mcphub.core.ToolUserException;
import java.util.List;
import org.junit.jupiter.api.Test;

class RedisErrorsTest {

    @Test
    void nopermIsReplacedCaseInsensitive() {
        var raw = "NOPERM User ro_svc has no permissions to run the 'info' command";
        assertEquals(RedisHandle.NO_PERM, RedisHandle.userMessage(raw, "ro_svc"));
        assertEquals(RedisHandle.NO_PERM, RedisHandle.userMessage(raw.toLowerCase(), null));
    }

    @Test
    void movedAndAskHideNodeAddress() {
        assertFalse(RedisHandle.userMessage("MOVED 3999 10.0.0.5:6379", null).contains("10.0.0.5"));
        assertFalse(RedisHandle.userMessage("ASK 3999 10.0.0.5:6379", null).contains("10.0.0.5"));
    }

    @Test
    void usernameAsWholeWordIsHidden() {
        assertEquals(RedisHandle.HIDDEN, RedisHandle.userMessage("ERR user ro_svc is locked", "ro_svc"));
        // 只是子串时不算
        assertEquals("ERR ro_svc2 is locked", RedisHandle.userMessage("ERR ro_svc2 is locked", "ro_svc"));
    }

    @Test
    void ordinaryMessagesUntouched() {
        var msg = "WRONGTYPE Operation against a key holding the wrong kind of value";
        assertEquals(msg, RedisHandle.userMessage(msg, "ro_svc"));
    }

    @Test
    void singleNodeCommandsRejectedInClusterMode() {
        var guard = new RedisGuard();
        for (var c : List.of(List.of("DBSIZE"), List.of("INFO"), List.of("SLOWLOG", "GET"), List.of("SLOWLOG", "LEN"))) {
            var spec = guard.resolve(c.getFirst(), c.subList(1, c.size()));
            var e = assertThrows(ToolUserException.class, () -> RedisHandle.rejectSingleNodeInCluster(spec, true));
            assertEquals("集群模式下 " + spec.name() + " 只会返回单个节点的结果，暂不支持；请改用 SCAN 等命令", e.getMessage());
            // 单机模式照常执行
            assertDoesNotThrow(() -> RedisHandle.rejectSingleNodeInCluster(spec, false));
        }
        // 有 key 的命令和逐节点扫描的 SCAN 在集群模式下照常执行（B16：依据来自命令描述表）
        assertDoesNotThrow(() -> RedisHandle.rejectSingleNodeInCluster(guard.resolve("GET", List.of("k")), true));
        assertDoesNotThrow(() -> RedisHandle.rejectSingleNodeInCluster(guard.resolve("SCAN", List.of("0")), true));
    }

    @Test
    void h5OnlyCommandLevelErrorsDisableMemoryUsage() {
        assertTrue(RedisHandle.memoryCommandUnavailable(
                "NOPERM User r has no permissions to run the 'memory|usage' command"));
        assertTrue(RedisHandle.memoryCommandUnavailable("ERR unknown command 'MEMORY', with args beginning with: "));
        assertTrue(RedisHandle.memoryCommandUnavailable("ERR unknown subcommand 'USAGE'. Try MEMORY HELP."));
        for (var m : List.of("NOPERM No permissions to access a key", "LOADING Redis is loading the dataset in memory",
                "BUSY Redis is busy running a script", "CLUSTERDOWN The cluster is down", "TRYAGAIN Multiple keys")) {
            assertFalse(RedisHandle.memoryCommandUnavailable(m), m);
        }
    }
}
