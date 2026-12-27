package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.store.AdminRole;
import com.mcphub.server.store.AdminRow;
import com.mcphub.server.store.AdminStatus;
import com.mcphub.server.store.AuditRepository;
import com.mcphub.server.store.AuditSummary;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * 审计概况：按 created_at >= from AND created_at < to 统计各结果的条数，与列表筛选口径一致；缺省范围是当天 0 点（UTC）到现在。
 */
class AuditSummaryIT extends AdminApiTestBase {

    // 直接调控制器时用的管理员身份：不限范围
    private static final AdminRow ADMIN = new AdminRow(1, "admin", null, AdminRole.ADMIN, AdminStatus.ACTIVE, 0, null,
            null, null, null);

    @Autowired
    AuditRepository audit;

    // 落在其他测试不会写入的年份，统计结果只含本类的数据
    private static final Instant BASE = Instant.parse("2003-03-03T10:00:00Z");

    private final String tag = "sum-" + UUID.randomUUID().toString().substring(0, 8);

    @AfterEach
    void removeRows() {
        jdbc.sql("DELETE FROM hub_audit_log WHERE user_name = ?").param(tag).update();
    }

    private void insertAt(String outcome, Instant at) {
        jdbc.sql("INSERT INTO hub_audit_log (user_name, tool, duration_ms, outcome, created_at) "
                + "VALUES (?, 'sql_query', 1, ?, ?)").params(tag, outcome, Timestamp.from(at)).update();
    }

    private static void assertCounts(JsonNode s, long total, long success, long rejected, long denied, long error) {
        assertEquals(List.of(total, success, rejected, denied, error), List.of(s.get("total").asLong(),
                s.get("success").asLong(), s.get("rejected").asLong(), s.get("denied").asLong(),
                s.get("error").asLong()), s.toString());
    }

    @Test
    void countsByOutcomeWithinRange() {
        Instant to = BASE.plus(1, ChronoUnit.HOURS);
        // 范围内：起点本身算在内
        insertAt("SUCCESS", BASE);
        insertAt("SUCCESS", BASE.plus(10, ChronoUnit.MINUTES));
        insertAt("SUCCESS", to.minusMillis(1));
        insertAt("REJECTED", BASE.plus(20, ChronoUnit.MINUTES));
        insertAt("REJECTED", BASE.plus(21, ChronoUnit.MINUTES));
        insertAt("DENIED", BASE.plus(30, ChronoUnit.MINUTES));
        insertAt("ERROR", BASE.plus(40, ChronoUnit.MINUTES));
        // 范围外：起点前 1 毫秒、终点本身
        insertAt("SUCCESS", BASE.minusMillis(1));
        insertAt("ERROR", to);

        String range = "from=" + BASE + "&to=" + to;
        Resp r = get("/audit/summary?" + range);
        assertEquals(200, r.status(), r.body());
        JsonNode s = json(r);
        Set<String> fields = new java.util.HashSet<>();
        s.propertyNames().forEach(fields::add);
        assertEquals(Set.of("total", "success", "rejected", "denied", "error"), fields);
        assertCounts(s, 7, 3, 2, 1, 1);
        // 与列表接口同一套 from/to 口径
        assertEquals(7, json(get("/audit?" + range)).get("total").asLong());
        assertEquals(400, get("/audit/summary?from=yesterday").status());
    }

    @Test
    void onlyToMeansPrevious24Hours() {
        // 只给 to 时与列表接口一致：from 取 to 往前 24 小时
        Instant to = BASE.plus(2, ChronoUnit.DAYS);
        Instant from = to.minus(24, ChronoUnit.HOURS);
        insertAt("SUCCESS", from.minusMillis(1));
        insertAt("REJECTED", from);
        insertAt("DENIED", BASE.plus(36, ChronoUnit.HOURS));
        insertAt("ERROR", to.minusMillis(1));
        insertAt("SUCCESS", to);
        assertCounts(json(get("/audit/summary?to=" + to)), 3, 0, 1, 1, 1);
        assertEquals(3, json(get("/audit?to=" + to)).get("total").asLong());
    }

    @Test
    void defaultsToTodayUtc() {
        // 固定时钟：现在是 2003-05-05 08:00（UTC），缺省范围是当天 0 点到现在，测试不受真实零点影响
        Instant now = Instant.parse("2003-05-05T08:00:00Z");
        Instant todayStart = Instant.parse("2003-05-05T00:00:00Z");
        AuditController controller = new AuditController(audit, Clock.fixed(now, ZoneOffset.UTC));
        insertAt("SUCCESS", todayStart.minusMillis(1));
        insertAt("DENIED", todayStart);
        insertAt("ERROR", now.minusMillis(1));
        insertAt("SUCCESS", now);
        AuditSummary s = controller.summary(null, null, ADMIN);
        assertEquals(new AuditSummary(2, 0, 0, 1, 1), s);
        // 只给 from 时 to 取现在
        assertEquals(s, controller.summary(todayStart, null, ADMIN));
        // 接口本身不带参数也能调用
        Resp r = get("/audit/summary");
        assertEquals(200, r.status(), r.body());
        assertTrue(json(r).has("total"), r.body());
    }

    @Test
    void summaryUsesCreatedAtRange() {
        // 3000 行均匀分布在 90 天里，统计其中 1 天：执行计划应是 created_at 的范围扫描，不是全表扫描
        Instant start = Instant.parse("2003-01-01T00:00:00Z");
        StringBuilder sql = new StringBuilder(
                "INSERT INTO hub_audit_log (user_name, tool, duration_ms, outcome, created_at) VALUES ");
        List<Object> args = new ArrayList<>();
        String[] outcomes = {"SUCCESS", "SUCCESS", "SUCCESS", "REJECTED", "DENIED", "ERROR"};
        for (int i = 0; i < 3000; i++) {
            sql.append(i == 0 ? "" : ",").append("(?, 'sql_query', 1, ?, ?)");
            args.addAll(List.of(tag, outcomes[i % outcomes.length],
                    Timestamp.from(start.plus(Duration.ofMinutes(i * 43L)))));
        }
        jdbc.sql(sql.toString()).params(args).update();
        jdbc.sql("ANALYZE TABLE hub_audit_log").query().listOfRows();
        Instant from = Instant.parse("2003-02-01T00:00:00Z");
        Map<String, Object> plan = jdbc.sql("EXPLAIN " + AuditRepository.SUMMARY_SQL)
                .params(Timestamp.from(from), Timestamp.from(from.plus(1, ChronoUnit.DAYS)))
                .query().listOfRows().getFirst();
        assertEquals("range", plan.get("type"), plan.toString());
        assertTrue(Set.of("idx_created", "idx_outcome_created").contains(String.valueOf(plan.get("key"))),
                plan.toString());
    }
}
