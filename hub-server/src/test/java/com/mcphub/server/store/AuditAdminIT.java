package com.mcphub.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.support.MySqlTestBase;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

class AuditAdminIT extends MySqlTestBase {

    @Autowired
    AuditRepository audit;

    @Autowired
    AdminRepository admins;

    @Autowired
    AdminLogRepository adminLog;

    private static AuditRow row(String user, String outcome) {
        return new AuditRow(7L, user, "mysql_query", 3L, "ds1", "prod", "select 1", 12, 1, outcome, null, null, "1.2.3.4", null);
    }

    @Test
    void auditInsertSearchAndDelete() {
        String user = "审计" + UUID.randomUUID();
        audit.insert(row(user, "SUCCESS"));
        audit.insert(row(user, "REJECTED"));
        Page<AuditView> p = audit.search(new AuditQuery(null, null, null, user, null, null, "SUCCESS", 1, 10));
        assertEquals(1, p.total());
        AuditView v = p.items().get(0);
        assertEquals("select 1", v.statement());
        assertEquals(v, audit.findById(v.id()).orElseThrow());
        Page<AuditView> all = audit.search(new AuditQuery(null, null, null, user, null, null, null, 1, 1));
        assertEquals(2, all.total());
        assertEquals(1, all.items().size());
        assertEquals(0, audit.deleteBefore(Instant.now().minus(1, ChronoUnit.DAYS), 100));
        assertTrue(audit.deleteBefore(Instant.now().plus(1, ChronoUnit.DAYS), 100) >= 2);
    }

    @Test
    void adminAndLog() {
        String u = "admin" + UUID.randomUUID().toString().substring(0, 8);
        long id = admins.insert(u, "hash");
        assertEquals(u, admins.findByUsername(u).orElseThrow().username());
        assertEquals(id, admins.findById(id).orElseThrow().id());
        assertTrue(admins.count() >= 1);
        adminLog.insert(id, u, "TOKEN_DISABLE", "TOKEN", 5L, Map.of("k", "v"));
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM hub_admin_log WHERE admin_id = ?").param(id).query(Integer.class).single());
        // 清理本测试插入的数据，避免影响共用容器的其他测试
        jdbc.sql("DELETE FROM hub_admin_log WHERE admin_id = ?").param(id).update();
        jdbc.sql("DELETE FROM hub_admin WHERE id = ?").param(id).update();
    }
}
