package com.mcphub.server.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mcphub.server.support.MySqlTestBase;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class AuditCleanupIT extends MySqlTestBase {

    @Autowired
    AuditCleanup cleanup;

    private void insert(String user, String tool, Instant createdAt) {
        jdbc.sql("INSERT INTO hub_audit_log (user_name, tool, duration_ms, outcome, created_at) VALUES (?, ?, 0, 'SUCCESS', ?)")
                .params(user, tool, Timestamp.from(createdAt)).update();
    }

    @Test
    void deletesOlderThanRetention() {
        String user = "清理" + UUID.randomUUID();
        Instant now = Instant.now();
        try {
            insert(user, "old", now.minus(181, ChronoUnit.DAYS));
            insert(user, "recent", now.minus(1, ChronoUnit.DAYS));
            cleanup.run();
            List<String> left = jdbc.sql("SELECT tool FROM hub_audit_log WHERE user_name = ?").param(user)
                    .query(String.class).list();
            assertEquals(List.of("recent"), left);
        } finally {
            // 共用容器：删掉本测试留下的旧时间记录，避免影响其他测试对审计时间的假设
            jdbc.sql("DELETE FROM hub_audit_log WHERE user_name = ?").param(user).update();
        }
    }

    @Test
    void c1StaleLoginFailuresRemoved() {
        String stale = "stale-" + UUID.randomUUID();
        String locked = "locked-" + UUID.randomUUID();
        String fresh = "fresh-" + UUID.randomUUID();
        // 两天前失败、未锁定的删掉；两天前失败但仍在锁定期的、刚失败的保留
        jdbc.sql("INSERT INTO hub_login_failure (scope, subject, failures, last_failure_at) "
                + "VALUES ('USER', ?, 3, UTC_TIMESTAMP() - INTERVAL 2 DAY)").param(stale).update();
        jdbc.sql("INSERT INTO hub_login_failure (scope, subject, failures, last_failure_at, locked_until) "
                + "VALUES ('USER', ?, 9, UTC_TIMESTAMP() - INTERVAL 2 DAY, UTC_TIMESTAMP() + INTERVAL 1 HOUR)")
                .param(locked).update();
        jdbc.sql("INSERT INTO hub_login_failure (scope, subject, failures, last_failure_at) "
                + "VALUES ('USER', ?, 1, UTC_TIMESTAMP())").param(fresh).update();
        cleanup.run();
        List<String> left = jdbc.sql("SELECT subject FROM hub_login_failure WHERE subject IN (?, ?, ?) ORDER BY subject")
                .params(stale, locked, fresh).query(String.class).list();
        assertEquals(List.of(fresh, locked), left);
        jdbc.sql("DELETE FROM hub_login_failure WHERE subject IN (?, ?)").params(locked, fresh).update();
    }
}
