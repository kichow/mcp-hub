package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.store.LoginFailureRepository;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

/**
 * C1：按 IP、按「登录名 + IP」硬锁定，按登录名只做逐步延迟；占用一次尝试是原子的，并发请求绕不过阈值。
 */
class AdminLoginThrottleIT extends AdminApiTestBase {

    @Autowired
    LoginFailureRepository failures;

    private String ip() {
        return "10.77." + (int) (Math.random() * 250) + "." + (int) (Math.random() * 250);
    }

    private Resp login(String user, String password, String ip) {
        return http(HttpMethod.POST, "/admin/api/login", null, Map.of("username", user, "password", password),
                "X-Forwarded-For", ip);
    }

    @Test
    void c1UserIpLockedAfterFiveFailuresEvenWithRightPassword() {
        String ip = ip();
        for (int i = 0; i < 5; i++) {
            assertEquals(401, login(adminName, "wrong-" + i, ip).status());
        }
        // 同一 IP 第 6 次即使密码正确也被拒绝，且不下发 Cookie
        Resp locked = login(adminName, PASSWORD, ip);
        assertEquals(429, locked.status(), locked.body());
        assertNull(locked.headers().getFirst(HttpHeaders.SET_COOKIE));
        assertEquals("TOO_MANY_ATTEMPTS", json(locked).get("error").asString());
        // 锁定期满后可以登录，成功后计数清零
        jdbc.sql("UPDATE hub_login_failure SET locked_until = '2000-01-01 00:00:00' WHERE subject IN (?, ?)")
                .params(ip, adminName.toLowerCase() + "|" + ip).update();
        assertEquals(200, login(adminName, PASSWORD, ip).status());
        assertEquals(0, jdbc.sql("SELECT COUNT(*) FROM hub_login_failure WHERE subject LIKE ?")
                .param(adminName.toLowerCase() + "%").query(Integer.class).single());
    }

    @Test
    void c1OtherIpNotLockedByUserFailures() {
        // 别人从多个 IP 猜管理员密码，管理员从自己没有失败记录的 IP 仍能登录（只按登录名不锁定，防拒绝服务）
        String attacker = ip();
        for (int i = 0; i < 8; i++) {
            login(adminName, "wrong", attacker);
        }
        assertEquals(429, login(adminName, PASSWORD, attacker).status());
        assertEquals(200, login(adminName, PASSWORD, ip()).status());
    }

    @Test
    void c1UserFailuresSlowDownResponses() {
        // 登录名累计失败 7 次（分散在 7 个 IP，任何 IP 都没锁），之后的响应至少延迟 1 秒
        for (int i = 0; i < 7; i++) {
            assertEquals(401, login(adminName, "wrong", ip()).status());
        }
        long start = System.nanoTime();
        assertEquals(200, login(adminName, PASSWORD, ip()).status());
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertTrue(ms >= 900, "延迟 " + ms + " ms");
        // 成功后清零，不再延迟
        start = System.nanoTime();
        assertEquals(200, login(adminName, PASSWORD, ip()).status());
        assertTrue((System.nanoTime() - start) / 1_000_000 < 900);
    }

    @Test
    void c1LockMessageSameForUnknownUser() {
        String unknown = "nobody-" + UUID.randomUUID().toString().substring(0, 8);
        String ipA = ip();
        String ipB = ip();
        for (int i = 0; i < 5; i++) {
            login(unknown, "wrong", ipA);
            login(adminName, "wrong", ipB);
        }
        Resp a = login(unknown, "wrong", ipA);
        Resp b = login(adminName, "wrong", ipB);
        assertEquals(429, a.status());
        assertEquals(429, b.status());
        // 不泄露账号是否存在：除剩余秒数可能因两次请求跨过整秒相差 1 外，响应体逐字一致
        assertSameExceptRetryAfter(a, b);
    }

    /** 两个 429 响应除 retryAfterSeconds 外逐字一致，retryAfterSeconds 最多相差 1 秒。 */
    private void assertSameExceptRetryAfter(Resp a, Resp b) {
        var ja = (tools.jackson.databind.node.ObjectNode) json(a);
        var jb = (tools.jackson.databind.node.ObjectNode) json(b);
        long ra = ja.remove("retryAfterSeconds").asLong();
        long rb = jb.remove("retryAfterSeconds").asLong();
        assertTrue(Math.abs(ra - rb) <= 1, ra + " vs " + rb);
        assertEquals(ja.toString(), jb.toString());
    }

    @Test
    void wrongPasswordReportsRemainingAttempts() {
        String ip = ip();
        for (int i = 0; i < 5; i++) {
            Resp r = login(adminName, "wrong-" + i, ip);
            assertEquals(401, r.status(), r.body());
            assertEquals("UNAUTHORIZED", json(r).get("error").asString());
            assertEquals("用户名或密码错误", json(r).get("message").asString());
            assertEquals(4 - i, json(r).get("remainingAttempts").asInt(), r.body());
        }
    }

    @Test
    void unknownUserReportsSameRemaining() {
        // Review Focus 1：不存在的用户名与存在的用户名，错误密码的响应体逐字一致
        String unknown = "nobody-" + UUID.randomUUID().toString().substring(0, 8);
        String ipA = ip();
        String ipB = ip();
        for (int i = 0; i < 5; i++) {
            Resp a = login(unknown, "wrong", ipA);
            Resp b = login(adminName, "wrong", ipB);
            assertEquals(401, a.status());
            assertEquals(401, b.status());
            assertEquals(4 - i, json(a).get("remainingAttempts").asInt());
            assertEquals(a.body(), b.body());
        }
    }

    @Test
    void lockedReportsRetryAfter() {
        String ip = ip();
        for (int i = 0; i < 5; i++) {
            assertEquals(401, login(adminName, "wrong", ip).status());
        }
        Resp locked = login(adminName, PASSWORD, ip);
        assertEquals(429, locked.status(), locked.body());
        assertEquals("TOO_MANY_ATTEMPTS", json(locked).get("error").asString());
        assertFalse(json(locked).has("remainingAttempts"), locked.body());
        // 首次锁定 1 分钟
        long retry = json(locked).get("retryAfterSeconds").asLong();
        assertTrue(retry > 0 && retry <= 61, locked.body());
        // 取 IP 与「登录名 + IP」两维中更晚的解锁时间
        jdbc.sql("UPDATE hub_login_failure SET locked_until = DATE_ADD(UTC_TIMESTAMP(), INTERVAL 10 MINUTE) "
                + "WHERE scope = 'IP' AND subject = ?").param(ip).update();
        long later = json(login(adminName, PASSWORD, ip)).get("retryAfterSeconds").asLong();
        assertTrue(later > 500 && later <= 601, String.valueOf(later));
    }

    @Test
    void c1SuccessResetsCounter() {
        String ip = ip();
        for (int i = 0; i < 4; i++) {
            assertEquals(401, login(adminName, "wrong", ip).status());
        }
        assertEquals(200, login(adminName, PASSWORD, ip).status());
        for (int i = 0; i < 4; i++) {
            assertEquals(401, login(adminName, "wrong", ip).status());
        }
        assertEquals(200, login(adminName, PASSWORD, ip).status());
    }

    @Test
    void c1IpLockedAfterTwentyFailures() {
        String ip = ip();
        // 每个登录名只错 1 次，「登录名 + IP」维度不会锁
        for (int i = 0; i < 20; i++) {
            assertEquals(401, login("spray-" + UUID.randomUUID().toString().substring(0, 8), "wrong", ip).status());
        }
        assertEquals(429, login(adminName, PASSWORD, ip).status());
        // 其他 IP 不受影响
        assertEquals(200, login(adminName, PASSWORD, ip()).status());
    }

    @Test
    void c1ConcurrentAttemptsCannotExceedThreshold() throws Exception {
        // 200 个错误密码同时发出：真正校验了密码（401）的不能超过「登录名 + IP」的阈值 5
        assertTrue(concurrent(200, i -> adminName, ip()) <= 5);
        // 换成每次不同的登录名：受 IP 阈值 20 约束
        assertTrue(concurrent(200, i -> "spray-" + i + "-" + UUID.randomUUID(), ip()) <= 20);
    }

    private int concurrent(int n, java.util.function.IntFunction<String> user, String ip) throws Exception {
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < n; i++) {
                int k = i;
                results.add(pool.submit(() -> {
                    go.await();
                    return fastLogin(user.apply(k), "wrong", ip);
                }));
            }
            go.countDown();
            int checked = 0;
            for (Future<Integer> f : results) {
                int status = f.get();
                assertTrue(status == 401 || status == 429, "状态 " + status);
                if (status == 401) {
                    checked++;
                }
            }
            return checked;
        }
    }

    @Test
    void c1ConcurrentNewRowsNoFalseLock() throws Exception {
        // 同一个新 IP 并发插入计数行不能因死锁被误判为锁定：200 个不同登录名，恰好 20 个（IP 阈值）校验了密码
        assertEquals(20, concurrent(200, i -> "nb3-" + i + "-" + UUID.randomUUID(), ip()));
        // 200 个不同的新 IP、同一登录名：没有任何维度达到阈值，全部正常校验密码
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Integer>> results = new ArrayList<>();
        String user = "nb3-user-" + UUID.randomUUID();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 200; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    return fastLogin(user, "wrong", ip() + "." + UUID.randomUUID());
                }));
            }
            go.countDown();
            for (Future<Integer> f : results) {
                assertEquals(401, f.get());
            }
        }
    }

    @Autowired
    LoginThrottle throttle;

    @Test
    void c1ConcurrentAcquireOnNewRowsHasNoFalseLock() throws Exception {
        // 绕过 HTTP 直接并发占用：200 个线程同时在同一个新 IP 的计数行上插入，恰好 20 个放行，不出现死锁
        long conflictsBefore = throttle.lockConflicts();
        for (int round = 0; round < 4; round++) {
            String ip = ip() + "-r" + round;
            // 前两轮每个线程不同登录名（受 IP 阈值 20 约束），后两轮同一登录名（受「登录名 + IP」阈值 5 约束）
            boolean sameUser = round >= 2;
            String shared = "nb3s-" + UUID.randomUUID();
            CountDownLatch go = new CountDownLatch(1);
            List<Future<Boolean>> results = new ArrayList<>();
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < 200; i++) {
                    String user = sameUser ? shared : "nb3d-" + i + "-" + UUID.randomUUID();
                    results.add(pool.submit(() -> {
                        go.await();
                        return throttle.tryAcquire(user, ip) == LoginThrottle.Result.ALLOWED;
                    }));
                }
                go.countDown();
                int allowed = 0;
                for (Future<Boolean> f : results) {
                    allowed += f.get() ? 1 : 0;
                }
                assertEquals(sameUser ? 5 : 20, allowed, "第 " + round + " 轮");
            }
        }
        assertEquals(0, throttle.lockConflicts() - conflictsBefore, "行锁冲突次数");
    }

    @Test
    void c1LongerLockNotShortened() {
        String subject = "lock-" + UUID.randomUUID();
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        failures.increment("IP", subject, now, now.minus(1, ChronoUnit.HOURS));
        failures.lock("IP", subject, now.plus(10, ChronoUnit.MINUTES));
        failures.lock("IP", subject, now.plus(1, ChronoUnit.MINUTES));
        assertEquals(now.plus(10, ChronoUnit.MINUTES), failures.find("IP", subject).orElseThrow().lockedUntil());
    }

    @Test
    void c8OverlongPasswordIsPlainFailure() {
        // 超过 bcrypt 72 字节的密码按普通失败处理，不出 500
        assertEquals(401, login(adminName, "x".repeat(100), ip()).status());
    }
}
