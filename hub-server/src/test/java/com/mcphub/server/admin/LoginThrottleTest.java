package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.mcphub.server.store.LoginFailureRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * C1（H11）：事务外补行、登录名维度计数遇到 InnoDB 死锁时不能变成 500。
 */
class LoginThrottleTest {

    private final LoginFailureRepository repo = mock(LoginFailureRepository.class);
    private final LoginThrottle throttle = new LoginThrottle(repo,
            new TransactionTemplate(mock(PlatformTransactionManager.class)));

    @Test
    void c1EnsureRowDeadlockIsRetriedOrIgnored() {
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of());
        // 第一次补行死锁，之后正常
        doThrow(new CannotAcquireLockException("Deadlock found when trying to get lock")).doNothing()
                .when(repo).ensureRow(anyString(), anyString(), any());
        when(repo.lockRow(anyString(), anyString(), any()))
                .thenReturn(Optional.of(new LoginFailureRepository.Counter(0, null)));
        assertDoesNotThrow(() -> assertEquals(LoginThrottle.Result.ALLOWED, throttle.tryAcquire("admin", "10.0.0.1")));
    }

    @Test
    void c1EnsureRowAlwaysDeadlockingDoesNotThrow() {
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of());
        doThrow(new CannotAcquireLockException("Deadlock")).when(repo).ensureRow(anyString(), anyString(), any());
        when(repo.lockRow(anyString(), anyString(), any()))
                .thenReturn(Optional.of(new LoginFailureRepository.Counter(0, null)));
        assertDoesNotThrow(() -> throttle.tryAcquire("admin", "10.0.0.2"));
    }

    @Test
    void c1FailureCountDeadlockDoesNotThrow() {
        when(repo.increment(anyString(), anyString(), any(), any()))
                .thenThrow(new CannotAcquireLockException("Deadlock"));
        assertDoesNotThrow(() -> throttle.failed("admin"));
    }

    @Test
    void c1PermitTimeoutIsBusyNotLocked() throws Exception {
        // 只有 1 个许可、最多等 100 毫秒：第一个请求卡在加锁事务里占着许可，第二个等不到许可
        LoginThrottle tight = new LoginThrottle(repo, new TransactionTemplate(mock(PlatformTransactionManager.class)),
                java.time.Clock.systemUTC(), 1, java.time.Duration.ofMillis(100));
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of());
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(repo.lockRow(anyString(), anyString(), any())).thenAnswer(inv -> {
            entered.countDown();
            release.await();
            return Optional.of(new LoginFailureRepository.Counter(0, null));
        });
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> tight.tryAcquire("a", "10.0.0.3"));
            entered.await();
            LoginThrottle.Result second;
            try {
                second = tight.tryAcquire("b", "10.0.0.4");
            } finally {
                // 无论断言结果如何都放行第一个请求，避免线程池关闭时一直等待
                release.countDown();
            }
            assertEquals(LoginThrottle.Result.BUSY, second);
            assertEquals(LoginThrottle.Result.ALLOWED, first.get());
        }
    }

    @Test
    void c1LockConflictRetriesExhaustedIsBusy() {
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of());
        when(repo.lockRow(anyString(), anyString(), any())).thenThrow(new CannotAcquireLockException("Deadlock"));
        assertEquals(LoginThrottle.Result.BUSY, throttle.tryAcquire("admin", "10.0.0.5"));
    }

    @Test
    void c1LockedRowIsLocked() {
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of("IP",
                new LoginFailureRepository.Counter(20, java.time.Instant.now().plusSeconds(60))));
        assertEquals(LoginThrottle.Result.LOCKED, throttle.tryAcquire("admin", "10.0.0.6"));
    }

    @Test
    void m4UsernameDelayResetsOneHourAfterTheLastFailure() {
        Instant t0 = Instant.parse("2026-12-10T00:00:00Z");
        MutableClock clock = new MutableClock(t0);
        List<Duration> slept = new ArrayList<>();
        LoginThrottle t = new LoginThrottle(repo, new TransactionTemplate(mock(PlatformTransactionManager.class)),
                clock, LoginThrottle.TX_PERMITS, LoginThrottle.PERMIT_WAIT, slept::add);
        // 登录名维度累计失败 10 次，上次失败在 t0
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of("USER",
                new LoginFailureRepository.Counter(10, null, t0)));
        when(repo.lockRow(anyString(), anyString(), any()))
                .thenReturn(Optional.of(new LoginFailureRepository.Counter(0, null)));

        assertEquals(LoginThrottle.Result.ALLOWED, t.tryAcquire("admin", "10.0.0.7"));
        assertEquals(List.of(LoginThrottle.MAX_DELAY), slept);

        // 59 分钟后仍在 1 小时之内，照常延迟
        slept.clear();
        clock.now = t0.plus(Duration.ofMinutes(59));
        t.tryAcquire("admin", "10.0.0.7");
        assertEquals(List.of(LoginThrottle.MAX_DELAY), slept);

        // 距上次失败超过 1 小时，与 IP 维度一样从头计，不再延迟
        slept.clear();
        clock.now = t0.plus(Duration.ofMinutes(61));
        t.tryAcquire("admin", "10.0.0.7");
        assertEquals(List.of(Duration.ZERO), slept);
    }

    @Test
    void remainingForCountsUserIpAndIpOnly() {
        Instant now = Instant.parse("2026-12-10T00:00:00Z");
        LoginThrottle t = new LoginThrottle(repo, new TransactionTemplate(mock(PlatformTransactionManager.class)),
                Clock.fixed(now, ZoneOffset.UTC), LoginThrottle.TX_PERMITS, LoginThrottle.PERMIT_WAIT, d -> { });
        // 没有任何计数：满额
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of());
        assertEquals(5, t.remainingFor("admin", "10.1.0.1"));
        // 登录名维度的次数（只影响延迟、且与账号是否存在有关）不参与计算
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of(
                "USER", new LoginFailureRepository.Counter(100, null, now)));
        assertEquals(5, t.remainingFor("admin", "10.1.0.1"));
        // 取「登录名 + IP」与 IP 两维中较少的剩余次数
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of(
                "USER_IP", new LoginFailureRepository.Counter(3, null, now),
                "IP", new LoginFailureRepository.Counter(2, null, now)));
        assertEquals(2, t.remainingFor("admin", "10.1.0.1"));
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of(
                "USER_IP", new LoginFailureRepository.Counter(1, null, now),
                "IP", new LoginFailureRepository.Counter(19, null, now)));
        assertEquals(1, t.remainingFor("admin", "10.1.0.1"));
        // 最小为 0
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of(
                "USER_IP", new LoginFailureRepository.Counter(7, now.plusSeconds(60), now)));
        assertEquals(0, t.remainingFor("admin", "10.1.0.1"));
        // 距上次尝试超过 1 小时的计数按 0 算，与占用时的重置规则一致
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of(
                "USER_IP", new LoginFailureRepository.Counter(4, null, now.minus(Duration.ofMinutes(61)))));
        assertEquals(5, t.remainingFor("admin", "10.1.0.1"));
    }

    @Test
    void retryAfterSecondsTakesLaterOfIpAndUserIp() {
        Instant now = Instant.parse("2026-12-10T00:00:00Z");
        LoginThrottle t = new LoginThrottle(repo, new TransactionTemplate(mock(PlatformTransactionManager.class)),
                Clock.fixed(now, ZoneOffset.UTC), LoginThrottle.TX_PERMITS, LoginThrottle.PERMIT_WAIT, d -> { });
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of());
        assertEquals(0, t.retryAfterSeconds("admin", "10.1.0.2"));
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of(
                "USER_IP", new LoginFailureRepository.Counter(5, now.plusSeconds(30), now),
                "IP", new LoginFailureRepository.Counter(20, now.plusSeconds(90), now),
                "USER", new LoginFailureRepository.Counter(9, now.plusSeconds(900), now)));
        assertEquals(90, t.retryAfterSeconds("admin", "10.1.0.2"));
        // 不足一秒向上取整；已过期的锁定不算
        when(repo.snapshot(anyString(), anyString(), anyString())).thenReturn(Map.of(
                "USER_IP", new LoginFailureRepository.Counter(5, now.plusMillis(1500), now),
                "IP", new LoginFailureRepository.Counter(20, now.minusSeconds(5), now)));
        assertEquals(2, t.retryAfterSeconds("admin", "10.1.0.2"));
    }

    @Test
    void feishuLocksAfterIpThresholdFailures() {
        MemoryRepo mem = new MemoryRepo();
        LoginThrottle t = new LoginThrottle(mem, new TransactionTemplate(mock(PlatformTransactionManager.class)));
        for (int i = 0; i < LoginThrottle.IP_THRESHOLD - 1; i++) {
            t.feishuFailed("10.2.0.1");
        }
        assertEquals(false, t.feishuLocked("10.2.0.1"));
        t.feishuFailed("10.2.0.1");
        assertTrue(t.feishuLocked("10.2.0.1"));
        assertTrue(t.feishuRetryAfterSeconds("10.2.0.1") > 0);
        assertEquals(false, t.feishuLocked("10.2.0.2"));
        assertEquals(0, t.feishuRetryAfterSeconds("10.2.0.2"));
    }

    @Test
    void feishuCountsAreSeparateFromPassword() {
        MemoryRepo mem = new MemoryRepo();
        LoginThrottle t = new LoginThrottle(mem, new TransactionTemplate(mock(PlatformTransactionManager.class)));
        for (int i = 0; i < LoginThrottle.IP_THRESHOLD; i++) {
            t.feishuFailed("10.2.0.3");
        }
        assertTrue(t.feishuLocked("10.2.0.3"));
        assertEquals(LoginThrottle.Result.ALLOWED, t.tryAcquire("admin", "10.2.0.3"));
    }

    @Test
    void passwordSuccessDoesNotClearFeishu() {
        MemoryRepo mem = new MemoryRepo();
        LoginThrottle t = new LoginThrottle(mem, new TransactionTemplate(mock(PlatformTransactionManager.class)));
        for (int i = 0; i < LoginThrottle.IP_THRESHOLD; i++) {
            t.feishuFailed("10.2.0.4");
        }
        t.succeeded("admin", "10.2.0.4");
        assertTrue(t.feishuLocked("10.2.0.4"));
    }

    @Test
    void feishuLockExpiresAndCountResetsAfterQuietHour() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-10T00:00:00Z"));
        LoginThrottle t = new LoginThrottle(new MemoryRepo(), new TransactionTemplate(mock(PlatformTransactionManager.class)),
                clock, 4, Duration.ofSeconds(1));
        for (int i = 0; i < LoginThrottle.IP_THRESHOLD; i++) {
            t.feishuFailed("10.2.0.5");
        }
        assertTrue(t.feishuLocked("10.2.0.5"));
        clock.now = clock.now.plus(LoginThrottle.BASE_LOCK).plusSeconds(1);
        assertEquals(false, t.feishuLocked("10.2.0.5"));
    }

    /** 内存版计数库，按真实仓储的语义实现用到的方法。 */
    private static final class MemoryRepo extends LoginFailureRepository {
        private final Map<String, long[]> rows = new java.util.HashMap<>();
        private final Map<String, Instant> locks = new java.util.HashMap<>();
        private final Map<String, Instant> lasts = new java.util.HashMap<>();

        MemoryRepo() {
            super(null);
        }

        private static String k(String scope, String subject) {
            return scope + "|" + subject;
        }

        @Override
        public Optional<Counter> find(String scope, String subject) {
            String k = k(scope, subject);
            return rows.containsKey(k) ? Optional.of(new Counter((int) rows.get(k)[0], locks.get(k), lasts.get(k)))
                    : Optional.empty();
        }

        @Override
        public Map<String, Counter> snapshot(String ip, String userIp, String user) {
            Map<String, Counter> out = new java.util.HashMap<>();
            find("IP", ip).ifPresent(c -> out.put("IP", c));
            find("USER_IP", userIp).ifPresent(c -> out.put("USER_IP", c));
            find("USER", user).ifPresent(c -> out.put("USER", c));
            return out;
        }

        @Override
        public void ensureRow(String scope, String subject, Instant now) {
            rows.computeIfAbsent(k(scope, subject), x -> new long[] {0});
            lasts.putIfAbsent(k(scope, subject), now);
        }

        @Override
        public int increment(String scope, String subject, Instant now, Instant resetBefore) {
            ensureRow(scope, subject, now);
            String k = k(scope, subject);
            if (lasts.get(k).isBefore(resetBefore)) {
                rows.get(k)[0] = 1;
            } else {
                rows.get(k)[0]++;
            }
            lasts.put(k, now);
            return (int) rows.get(k)[0];
        }

        @Override
        public Optional<Counter> lockRow(String scope, String subject, Instant resetBefore) {
            return find(scope, subject);
        }

        @Override
        public void recordAttempt(String scope, String subject, int failures, Instant now) {
            rows.get(k(scope, subject))[0] = failures;
            lasts.put(k(scope, subject), now);
        }

        @Override
        public void lock(String scope, String subject, Instant until) {
            locks.merge(k(scope, subject), until, (a, b) -> a.isAfter(b) ? a : b);
        }

        @Override
        public void clear(String scope, String subject) {
            String k = k(scope, subject);
            rows.remove(k);
            locks.remove(k);
            lasts.remove(k);
        }
    }

    /** 可以拨动的时钟。 */
    private static final class MutableClock extends Clock {
        Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
