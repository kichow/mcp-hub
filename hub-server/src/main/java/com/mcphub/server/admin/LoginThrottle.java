package com.mcphub.server.admin;

import com.mcphub.server.store.LoginFailureRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 管理员登录限流，计数存在平台库，多实例共享：
 * <ul>
 *   <li>按客户端 IP、按「登录名 + IP」硬锁定：校验密码之前先在事务里原子地占用一次尝试（行锁串行），
 *       占用后达到阈值就锁定，锁定期间直接拒绝；并发请求也只有阈值以内的能进入密码校验。
 *       已锁定的请求只做一次不加锁的查询就返回，洪泛不会占满连接池。</li>
 *   <li>只按登录名不锁定（否则谁都能把管理员锁在门外），只按累计失败次数逐步延迟响应，上限几秒；
 *       距上次失败超过 1 小时后次数从头计；延迟期间不占平台库连接。</li>
 * </ul>
 * 登录成功后三个维度都清零。
 */
@Component
public class LoginThrottle {

    // 同一「登录名 + IP」连续尝试多少次后锁定
    static final int USER_IP_THRESHOLD = 5;
    // 同一 IP 连续尝试多少次后锁定（同一出口 IP 后面可能有多人，阈值放宽）
    static final int IP_THRESHOLD = 20;
    // 同一登录名累计失败多少次后开始延迟
    static final int USER_DELAY_FROM = 5;
    // 首次延迟，之后每多失败一次翻倍
    static final Duration BASE_DELAY = Duration.ofMillis(250);
    // 延迟上限
    static final Duration MAX_DELAY = Duration.ofSeconds(3);
    // 首次锁定时长，之后每多尝试一次翻倍
    static final Duration BASE_LOCK = Duration.ofMinutes(1);
    // 单次锁定时长上限
    static final Duration MAX_LOCK = Duration.ofMinutes(15);
    // 距上次尝试超过这个时间后，次数从头计
    static final Duration RESET_AFTER = Duration.ofHours(1);
    // 占用尝试时遇到行锁冲突的重试次数，用完仍失败就按锁定处理
    private static final int ACQUIRE_RETRIES = 5;
    // 事务外补行、登录名维度计数遇到死锁时的重试次数
    private static final int ROW_RETRIES = 3;
    // 同时进行的限流事务数（每个实例），远小于连接池大小
    static final int TX_PERMITS = 4;
    // 等待许可的最长时间，等不到就拒绝。等待时不占数据库连接；留得较长，是因为并发登录时
    // bcrypt 会占满 CPU，拿着许可的线程可能迟迟得不到调度，太短会把正常请求误判为锁定
    static final Duration PERMIT_WAIT = Duration.ofSeconds(10);
    private static final String USER = "USER";
    private static final String IP = "IP";
    private static final String USER_IP = "USER_IP";
    // 飞书授权失败按 IP 单独计数，与密码登录互不影响
    private static final String FEISHU = "FEISHU";
    // subject 列的长度
    private static final int MAX_SUBJECT = 128;

    // 占用尝试时遇到行锁冲突（死锁、锁等待超时）的累计次数
    private final java.util.concurrent.atomic.AtomicLong lockConflicts = new java.util.concurrent.atomic.AtomicLong();
    private final LoginFailureRepository failures;
    // 限流事务用 READ COMMITTED，只锁命中的记录、不加间隙锁
    private final TransactionTemplate rcTx;
    // 每个实例同时进行的限流事务数上限，洪泛时不会占满平台库连接池
    private final Semaphore permits;
    // 等待许可的最长时间
    private final Duration permitWait;
    private final Clock clock;
    // 执行登录名维度的延迟；测试里替换成记录时长
    private final Consumer<Duration> sleeper;

    /** 占用一次尝试的结果。 */
    public enum Result {
        /** 可以校验密码。 */
        ALLOWED,
        /** IP 或「登录名 + IP」处于锁定期。 */
        LOCKED,
        /** 限流事务繁忙（等许可超时或行锁冲突重试用完），与锁定无关。 */
        BUSY
    }

    @Autowired
    public LoginThrottle(LoginFailureRepository failures, TransactionTemplate tx) {
        this(failures, tx, Clock.systemUTC(), TX_PERMITS, PERMIT_WAIT);
    }

    LoginThrottle(LoginFailureRepository failures, TransactionTemplate tx, Clock clock, int permits,
                  Duration permitWait) {
        this(failures, tx, clock, permits, permitWait, LoginThrottle::sleep);
    }

    LoginThrottle(LoginFailureRepository failures, TransactionTemplate tx, Clock clock, int permits,
                  Duration permitWait, Consumer<Duration> sleeper) {
        this.sleeper = sleeper;
        this.failures = failures;
        this.permits = new Semaphore(permits);
        this.permitWait = permitWait;
        this.rcTx = new TransactionTemplate(tx.getTransactionManager());
        this.rcTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.clock = clock;
    }

    /**
     * 占用一次尝试，返回 false 表示应拒绝（429）。步骤：
     * <ol>
     *   <li>不加锁地读出 IP、「登录名 + IP」、登录名三个维度的计数：已锁定就直接拒绝，不开事务、不占行锁；</li>
     *   <li>按登录名累计失败次数延迟（距上次失败超过 1 小时按 0 次算；读完计数后再等，等待期间不占数据库连接）；</li>
     *   <li>在事务外补齐缺失的计数行，再拿限流事务的许可（每个实例最多 TX_PERMITS 个并发，最多等 PERMIT_WAIT，拿不到就拒绝），
     *       在 READ COMMITTED 事务里按固定顺序给两行加锁、再次判断锁定、次数加一，达到阈值时设置锁定（本次仍放行）。</li>
     * </ol>
     *
     * @param username 登录名
     * @param ip       客户端 IP
     * @return 是否允许校验密码
     */
    public Result tryAcquire(String username, String ip) {
        Dimension ipDim = new Dimension(IP, ipKey(ip), IP_THRESHOLD);
        Dimension userIpDim = new Dimension(USER_IP, userIpKey(username, ip), USER_IP_THRESHOLD);
        Instant now = clock.instant();
        Map<String, LoginFailureRepository.Counter> snap = failures.snapshot(ipDim.subject, userIpDim.subject,
                userKey(username));
        if (lockedNow(snap.get(IP), now) || lockedNow(snap.get(USER_IP), now)) {
            return Result.LOCKED;
        }
        LoginFailureRepository.Counter user = snap.get(USER);
        sleeper.accept(delayFor(recentFailures(user, now)));
        for (Dimension d : List.of(ipDim, userIpDim)) {
            if (!snap.containsKey(d.scope)) {
                ensureRowQuietly(d, now);
            }
        }
        try {
            if (!permits.tryAcquire(permitWait.toMillis(), TimeUnit.MILLISECONDS)) {
                return Result.BUSY;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.BUSY;
        }
        try {
            return acquireLocked(List.of(ipDim, userIpDim));
        } finally {
            permits.release();
        }
    }

    // 在 READ COMMITTED 事务里给各维度的行加锁并计数；行锁冲突时重试，行被并发删掉时补行后重试
    private Result acquireLocked(List<Dimension> dims) {
        for (int attempt = 0; ; attempt++) {
            try {
                Outcome o = rcTx.execute(status -> {
                    Instant now = clock.instant();
                    // 固定按 IP、再按「登录名 + IP」的顺序加锁，避免互相等待
                    for (Dimension d : dims) {
                        Outcome step = acquire(d, now);
                        if (step != Outcome.ALLOWED) {
                            // 被锁定或行不存在时撤销本次已记的次数
                            status.setRollbackOnly();
                            return step;
                        }
                    }
                    return Outcome.ALLOWED;
                });
                if (o == Outcome.MISSING_ROW && attempt < ACQUIRE_RETRIES) {
                    Instant now = clock.instant();
                    dims.forEach(d -> ensureRowQuietly(d, now));
                    continue;
                }
                // 行被并发删掉、补行重试用完时按繁忙处理
                return o == Outcome.ALLOWED ? Result.ALLOWED : o == Outcome.LOCKED ? Result.LOCKED : Result.BUSY;
            } catch (PessimisticLockingFailureException e) {
                lockConflicts.incrementAndGet();
                if (attempt >= ACQUIRE_RETRIES) {
                    return Result.BUSY;
                }
            }
        }
    }

    /**
     * 占用尝试时遇到行锁冲突的累计次数。
     *
     * @return 次数
     */
    public long lockConflicts() {
        return lockConflicts.get();
    }

    /**
     * 密码错误：登录名维度的失败次数加一（只用于延迟）。IP 和「登录名 + IP」在占用时已经记过。
     *
     * @param username 登录名
     */
    public void failed(String username) {
        for (int attempt = 0; attempt <= ROW_RETRIES; attempt++) {
            try {
                Instant now = clock.instant();
                failures.increment(USER, userKey(username), now, now.minus(RESET_AFTER));
                return;
            } catch (PessimisticLockingFailureException e) {
                // 并发插入同一新行时 InnoDB 偶发死锁；重试几次，仍失败就放弃这一次计数（只影响延迟，不影响锁定）
                lockConflicts.incrementAndGet();
            }
        }
    }

    // 事务外补行：并发插入同一新行时两条 INSERT IGNORE 可能互相等插入意向锁而死锁，原地重试几次，
    // 仍失败就忽略——加锁事务里发现行不存在时会再补行重试
    private void ensureRowQuietly(Dimension d, Instant now) {
        for (int attempt = 0; attempt <= ROW_RETRIES; attempt++) {
            try {
                failures.ensureRow(d.scope, d.subject, now);
                return;
            } catch (PessimisticLockingFailureException e) {
                lockConflicts.incrementAndGet();
            }
        }
    }

    /**
     * 登录成功，清零三个维度的计数。
     *
     * @param username 登录名
     * @param ip       客户端 IP
     */
    public void succeeded(String username, String ip) {
        failures.clear(USER, userKey(username));
        failures.clear(IP, ipKey(ip));
        failures.clear(USER_IP, userIpKey(username, ip));
    }

    /**
     * 该 IP 的飞书授权是否处于锁定期。
     *
     * @param ip 客户端 IP
     * @return 锁定中为 true
     */
    public boolean feishuLocked(String ip) {
        Instant now = clock.instant();
        return failures.find(FEISHU, ipKey(ip)).map(c -> lockedNow(c, now)).orElse(false);
    }

    /**
     * 飞书授权失败（回调出错、state 不符等）：该 IP 的计数加一，达到阈值后按 IP 维度的规则锁定。
     * 飞书登录成功不清零，也不影响密码登录的计数。
     *
     * @param ip 客户端 IP
     */
    public void feishuFailed(String ip) {
        for (int attempt = 0; attempt <= ROW_RETRIES; attempt++) {
            try {
                Instant now = clock.instant();
                String subject = ipKey(ip);
                int n = failures.increment(FEISHU, subject, now, now.minus(RESET_AFTER));
                Duration lock = lockFor(n, IP_THRESHOLD);
                if (lock != null) {
                    failures.lock(FEISHU, subject, now.plus(lock));
                }
                return;
            } catch (PessimisticLockingFailureException e) {
                lockConflicts.incrementAndGet();
            }
        }
    }

    /**
     * 该 IP 飞书授权距解锁的秒数，不足一秒向上取整，未锁定时为 0。
     *
     * @param ip 客户端 IP
     * @return 秒数
     */
    public long feishuRetryAfterSeconds(String ip) {
        Instant now = clock.instant();
        return failures.find(FEISHU, ipKey(ip)).filter(c -> lockedNow(c, now))
                .map(c -> (Duration.between(now, c.lockedUntil()).toMillis() + 999) / 1000).orElse(0L);
    }

    /**
     * 剩余可尝试次数：取「登录名 + IP」与 IP 两维中较少的剩余次数，最小为 0。
     * 只看这两维，存在和不存在的登录名在同样的尝试序列下结果完全相同，不泄露账号是否存在。
     *
     * @param username 登录名
     * @param ip       客户端 IP
     * @return 剩余次数
     */
    public int remainingFor(String username, String ip) {
        Instant now = clock.instant();
        Map<String, LoginFailureRepository.Counter> snap = failures.snapshot(ipKey(ip), userIpKey(username, ip),
                userKey(username));
        int byUserIp = USER_IP_THRESHOLD - recentFailures(snap.get(USER_IP), now);
        int byIp = IP_THRESHOLD - recentFailures(snap.get(IP), now);
        return Math.max(0, Math.min(byUserIp, byIp));
    }

    /**
     * 距解锁的秒数：取 IP 与「登录名 + IP」两维中更晚的解锁时间，不足一秒向上取整，未锁定时为 0。
     * 与剩余次数一样不看登录名维度。
     *
     * @param username 登录名
     * @param ip       客户端 IP
     * @return 秒数
     */
    public long retryAfterSeconds(String username, String ip) {
        Instant now = clock.instant();
        Map<String, LoginFailureRepository.Counter> snap = failures.snapshot(ipKey(ip), userIpKey(username, ip),
                userKey(username));
        long millis = 0;
        for (String scope : List.of(IP, USER_IP)) {
            LoginFailureRepository.Counter c = snap.get(scope);
            if (lockedNow(c, now)) {
                millis = Math.max(millis, Duration.between(now, c.lockedUntil()).toMillis());
            }
        }
        return (millis + 999) / 1000;
    }

    /**
     * 某一维度当前有效的次数：距上次尝试或失败超过 RESET_AFTER 时按 0 算，与计数时的重置规则一致。
     *
     * @param c   快照里该维度的计数，没有记录时为空
     * @param now 当前时间
     * @return 次数
     */
    static int recentFailures(LoginFailureRepository.Counter c, Instant now) {
        if (c == null) {
            return 0;
        }
        Instant last = c.lastFailureAt();
        return last != null && last.isBefore(now.minus(RESET_AFTER)) ? 0 : c.failures();
    }

    /**
     * 登录名维度的延迟：达到 USER_DELAY_FROM 次时为 BASE_DELAY，之后每多一次翻倍，不超过 MAX_DELAY。
     *
     * @param count 累计失败次数
     * @return 延迟时长
     */
    static Duration delayFor(int count) {
        if (count < USER_DELAY_FROM) {
            return Duration.ZERO;
        }
        Duration d = BASE_DELAY.multipliedBy(1L << Math.min(count - USER_DELAY_FROM, 20));
        return d.compareTo(MAX_DELAY) > 0 ? MAX_DELAY : d;
    }

    /**
     * 锁定时长：达到阈值时为 BASE_LOCK，之后每多一次翻倍，不超过 MAX_LOCK。
     *
     * @param count     连续尝试次数
     * @param threshold 阈值
     * @return 锁定时长，未达到阈值时为 null
     */
    static Duration lockFor(int count, int threshold) {
        if (count < threshold) {
            return null;
        }
        // 指数部分封顶，避免移位溢出
        Duration d = BASE_LOCK.multipliedBy(1L << Math.min(count - threshold, 20));
        return d.compareTo(MAX_LOCK) > 0 ? MAX_LOCK : d;
    }

    // 在事务里加行锁后判断：锁定中返回 LOCKED；否则次数加一，达到阈值时设置锁定（本次仍放行）
    private Outcome acquire(Dimension d, Instant now) {
        LoginFailureRepository.Counter c = failures.lockRow(d.scope, d.subject, now.minus(RESET_AFTER)).orElse(null);
        if (c == null) {
            return Outcome.MISSING_ROW;
        }
        if (lockedNow(c, now)) {
            return Outcome.LOCKED;
        }
        int n = c.failures() + 1;
        failures.recordAttempt(d.scope, d.subject, n, now);
        Duration lock = lockFor(n, d.threshold);
        if (lock != null) {
            failures.lock(d.scope, d.subject, now.plus(lock));
        }
        return Outcome.ALLOWED;
    }

    /** 加锁占用的结果。 */
    private enum Outcome { ALLOWED, LOCKED, MISSING_ROW }

    private static boolean lockedNow(LoginFailureRepository.Counter c, Instant now) {
        return c != null && c.lockedUntil() != null && c.lockedUntil().isAfter(now);
    }

    private static void sleep(Duration d) {
        if (d.isZero()) {
            return;
        }
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 一个硬锁定维度。 */
    private record Dimension(String scope, String subject, int threshold) {
    }

    // 登录名按库的排序规则不区分大小写，计数也不区分
    private static String userKey(String username) {
        return cut(username.trim().toLowerCase(Locale.ROOT));
    }

    private static String ipKey(String ip) {
        return cut(ip == null ? "" : ip);
    }

    private static String userIpKey(String username, String ip) {
        return cut(username.trim().toLowerCase(Locale.ROOT) + "|" + (ip == null ? "" : ip));
    }

    private static String cut(String s) {
        return s.length() <= MAX_SUBJECT ? s : s.substring(0, MAX_SUBJECT);
    }
}
