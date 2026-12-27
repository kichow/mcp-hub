package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Caller;
import com.mcphub.server.mcp.ToolDispatcher;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * C1（H9）：单个 IP 洪泛已锁定的登录时，不挤占平台库连接池，MCP 调用和后台接口的延迟不明显上升。
 */
class AdminLoginFloodIT extends AdminApiTestBase {

    // 洪泛并发数，与审查实测一致
    private static final int FLOOD = 300;

    @Autowired
    ToolDispatcher dispatcher;

    // 一轮探测：MCP 调用（list_datasources 走授权查库）和 /admin/api/me 各一次，返回两者耗时（毫秒）
    private long[] probe() {
        long a = System.nanoTime();
        assertTrue(!dispatcher.dispatch("list_datasources", Map.of(), new Caller(1, "flood-probe"), "127.0.0.1").error());
        long mcp = (System.nanoTime() - a) / 1_000_000;
        a = System.nanoTime();
        assertEquals(200, get("/me").status());
        long me = (System.nanoTime() - a) / 1_000_000;
        return new long[] {mcp, me};
    }

    private static long median(List<Long> xs) {
        List<Long> s = new ArrayList<>(xs);
        s.sort(null);
        return s.get(s.size() / 2);
    }

    @Test
    void c1SingleIpFloodDoesNotStarvePool() throws Exception {
        List<Long> baseMcp = new ArrayList<>();
        List<Long> baseMe = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            long[] t = probe();
            baseMcp.add(t[0]);
            baseMe.add(t[1]);
        }
        String ip = "10.88.0.1";
        AtomicBoolean stop = new AtomicBoolean();
        java.util.concurrent.atomic.AtomicLong sent = new java.util.concurrent.atomic.AtomicLong();
        List<Long> floodMcp = new ArrayList<>();
        List<Long> floodMe = new ArrayList<>();
        long rate;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < FLOOD; i++) {
                pool.submit(() -> {
                    while (!stop.get()) {
                        // 每次换登录名：不触发登录名维度的延迟，请求全部压在这个 IP 已锁定的计数行上
                        fastLogin("flood-" + sent.get(), "wrong", ip);
                        sent.incrementAndGet();
                    }
                    return null;
                });
            }
            // 等洪泛把这个 IP 锁住、进入稳定状态后再测
            Thread.sleep(1500);
            long sentBefore = sent.get();
            long probeStart = System.nanoTime();
            for (int i = 0; i < 20; i++) {
                long[] t = probe();
                floodMcp.add(t[0]);
                floodMe.add(t[1]);
            }
            rate = (sent.get() - sentBefore) * 1000 / Math.max(1, (System.nanoTime() - probeStart) / 1_000_000);
            stop.set(true);
        }
        String summary = "洪泛 " + rate + " 次/秒；MCP p50 " + median(baseMcp) + " -> " + median(floodMcp) + " ms；/admin/api/me p50 "
                + median(baseMe) + " -> " + median(floodMe) + " ms";
        Files.writeString(Path.of("target", "login-flood-latency.txt"), summary + "\n");
        // 洪泛期间中位耗时不超过 100 毫秒（修复前在约 1000 次/秒的洪泛下为 186、204 毫秒；修复后洪泛速率高出数倍，
        // 剩下的几十毫秒来自 CPU 争用而不是连接池，阈值留出余量避免偶发失败）
        assertTrue(median(floodMcp) < 100 && median(floodMe) < 100, summary);
        jdbc.sql("DELETE FROM hub_login_failure WHERE subject LIKE ?").param("%" + ip).update();
        jdbc.sql("DELETE FROM hub_login_failure WHERE subject LIKE 'flood-%'").update();
    }
}
