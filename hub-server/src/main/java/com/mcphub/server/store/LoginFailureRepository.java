package com.mcphub.server.store;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 管理员登录失败计数，存在平台库里，多实例共享。
 */
@Repository
public class LoginFailureRepository {

    /**
     * 一条计数。
     *
     * @param failures      连续失败次数
     * @param lockedUntil   锁定截止时间，未锁定为空
     * @param lastFailureAt 上次尝试或失败的时间，未读出时为空
     */
    public record Counter(int failures, Instant lockedUntil, Instant lastFailureAt) {

        /** 不关心上次时间的计数（加锁读出时次数已按重置规则算好）。 */
        public Counter(int failures, Instant lockedUntil) {
            this(failures, lockedUntil, null);
        }
    }

    private final JdbcClient jdbc;

    public LoginFailureRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 查询计数。
     *
     * @param scope   USER 或 IP
     * @param subject 登录名或 IP
     * @return 计数，没有失败记录时为空
     */
    public Optional<Counter> find(String scope, String subject) {
        return jdbc.sql("SELECT failures, locked_until FROM hub_login_failure WHERE scope = ? AND subject = ?")
                .params(scope, subject)
                .query((rs, n) -> new Counter(rs.getInt("failures"), Times.read(rs, "locked_until")))
                .optional();
    }

    /**
     * 不加锁地一次读出几个维度的计数（快速判断是否已锁定、取登录名维度的失败次数）。次数是库里的原值，
     * 没有按上次时间重置，调用方用 lastFailureAt 自己判断。
     *
     * @param ipSubject     IP 维度的 subject
     * @param userIpSubject 「登录名 + IP」维度的 subject
     * @param userSubject   登录名维度的 subject
     * @return scope 到计数，没有记录的维度不在结果里
     */
    public Map<String, Counter> snapshot(String ipSubject, String userIpSubject, String userSubject) {
        Map<String, Counter> out = new HashMap<>();
        jdbc.sql("SELECT scope, failures, locked_until, last_failure_at FROM hub_login_failure "
                        + "WHERE (scope = 'IP' AND subject = ?) OR (scope = 'USER_IP' AND subject = ?) "
                        + "OR (scope = 'USER' AND subject = ?)")
                .params(ipSubject, userIpSubject, userSubject)
                .query((rs, n) -> out.put(rs.getString("scope"), new Counter(rs.getInt("failures"),
                        Times.read(rs, "locked_until"), Times.read(rs, "last_failure_at"))))
                .list();
        return out;
    }

    /**
     * 计数行不存在时插入一行（次数 0），已存在时不动。在事务之外单独执行：
     * 并发插入同一新行只会在唯一键上短暂等待，不会和后面的加锁读形成死锁。
     */
    public void ensureRow(String scope, String subject, Instant now) {
        jdbc.sql("INSERT IGNORE INTO hub_login_failure (scope, subject, failures, last_failure_at) VALUES (?, ?, 0, ?)")
                .params(scope, subject, Times.toDb(now)).update();
    }

    /**
     * 失败次数加一（不加事务，两条语句各自只锁一行，不会死锁）；上次失败早于 resetBefore 时从 1 重新计。
     *
     * @return 加一后的次数
     */
    public int increment(String scope, String subject, Instant now, Instant resetBefore) {
        ensureRow(scope, subject, now);
        jdbc.sql("UPDATE hub_login_failure SET failures = IF(last_failure_at < ?, 1, failures + 1), "
                        + "last_failure_at = ? WHERE scope = ? AND subject = ?")
                .params(Times.toDb(resetBefore), Times.toDb(now), scope, subject).update();
        return find(scope, subject).map(Counter::failures).orElse(1);
    }

    /**
     * 在事务里给已存在的计数行加行锁并读出计数；上次尝试早于 resetBefore 时次数按 0 算。
     *
     * @return 计数，行不存在（如刚被登录成功清掉）时为空
     */
    public Optional<Counter> lockRow(String scope, String subject, Instant resetBefore) {
        return jdbc.sql("SELECT failures, locked_until, last_failure_at FROM hub_login_failure "
                        + "WHERE scope = ? AND subject = ? FOR UPDATE")
                .params(scope, subject)
                .query((rs, n) -> {
                    Instant last = Times.read(rs, "last_failure_at");
                    int f = last != null && last.isBefore(resetBefore) ? 0 : rs.getInt("failures");
                    return new Counter(f, Times.read(rs, "locked_until"));
                })
                .optional();
    }

    /**
     * 占用一次尝试：次数设为 failures，记录尝试时间。
     */
    public void recordAttempt(String scope, String subject, int failures, Instant now) {
        jdbc.sql("UPDATE hub_login_failure SET failures = ?, last_failure_at = ? WHERE scope = ? AND subject = ?")
                .params(failures, Times.toDb(now), scope, subject).update();
    }

    /**
     * 设置锁定截止时间；已有更晚的截止时间时保留更晚的，不会被缩短。
     */
    public void lock(String scope, String subject, Instant until) {
        jdbc.sql("UPDATE hub_login_failure SET locked_until = GREATEST(COALESCE(locked_until, ?), ?) "
                        + "WHERE scope = ? AND subject = ?")
                .params(Times.toDb(until), Times.toDb(until), scope, subject).update();
    }

    /**
     * 清除计数（登录成功）。
     */
    public void clear(String scope, String subject) {
        jdbc.sql("DELETE FROM hub_login_failure WHERE scope = ? AND subject = ?").params(scope, subject).update();
    }

    /**
     * 删除早于截止时间、且已不在锁定期的计数，单次最多 batch 条。
     *
     * @param cutoff 最近失败早于这个时间的记录可以删除
     * @param now    当前时间
     * @param batch  单批条数
     * @return 删除条数
     */
    public int deleteStale(Instant cutoff, Instant now, int batch) {
        return jdbc.sql("DELETE FROM hub_login_failure WHERE last_failure_at < ? "
                        + "AND (locked_until IS NULL OR locked_until < ?) LIMIT ?")
                .params(Times.toDb(cutoff), Times.toDb(now), batch).update();
    }
}
