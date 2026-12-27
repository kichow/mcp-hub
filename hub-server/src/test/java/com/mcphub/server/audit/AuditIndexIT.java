package com.mcphub.server.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.mcphub.server.store.AuditRepository;
import com.mcphub.server.support.MySqlTestBase;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * C12：审计查询按使用者、工具、结果筛选时走对应的 (列, created_at) 索引；清理语句走 created_at 索引且不做文件排序。
 */
class AuditIndexIT extends MySqlTestBase {

    private final String tag = "idx-" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void fill() {
        // 3000 行：使用者、工具、结果分布足够分散，优化器才会按筛选列选索引
        Instant now = Instant.now();
        List<Object[]> batch = new ArrayList<>();
        for (int i = 0; i < 3000; i++) {
            batch.add(new Object[] {tag + "-u" + (i % 300), "tool_" + (i % 50), i % 100 == 0 ? "DENIED" : "SUCCESS",
                    Timestamp.from(now.minus(i % 60, ChronoUnit.MINUTES)), tag + "-" + i, i % 300 + 1});
        }
        StringBuilder sql = new StringBuilder(
                "INSERT INTO hub_audit_log (user_name, tool, duration_ms, outcome, created_at, request_id, admin_id) VALUES ");
        List<Object> args = new ArrayList<>();
        for (int i = 0; i < batch.size(); i++) {
            sql.append(i == 0 ? "" : ",").append("(?, ?, 0, ?, ?, ?, ?)");
            args.addAll(List.of(batch.get(i)));
        }
        jdbc.sql(sql.toString()).params(args).update();
        jdbc.sql("ANALYZE TABLE hub_audit_log").query().listOfRows();
    }

    @AfterEach
    void clean() {
        jdbc.sql("DELETE FROM hub_audit_log WHERE user_name LIKE ?").param(tag + "%").update();
    }

    private Map<String, Object> explain(String sql, Object... args) {
        return jdbc.sql("EXPLAIN " + sql).params(List.of(args)).query().listOfRows().getFirst();
    }

    private static final String SEARCH = "SELECT id FROM hub_audit_log WHERE created_at >= ? AND %s = ? "
            + "ORDER BY id DESC LIMIT 50";

    @Test
    void c12UserFilterUsesIndex() {
        Timestamp from = Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS));
        assertEquals("idx_user_created", explain(SEARCH.formatted("user_name"), from, tag + "-u7").get("key"));
    }

    @Test
    void c12ToolFilterUsesIndex() {
        Timestamp from = Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS));
        assertEquals("idx_tool_created", explain(SEARCH.formatted("tool"), from, "tool_7").get("key"));
    }

    @Test
    void c12OutcomeFilterUsesIndex() {
        Timestamp from = Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS));
        assertEquals("idx_outcome_created", explain(SEARCH.formatted("outcome"), from, "DENIED").get("key"));
    }

    @Test
    void requestAndMemberFiltersUseIndexes() {
        Timestamp from = Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS));
        assertEquals("idx_request_id", explain(SEARCH.formatted("request_id"), from, tag + "-7").get("key"));
        assertEquals("idx_admin_created", explain(SEARCH.formatted("admin_id"), from, 7L).get("key"));
    }

    @Test
    void c12CleanupHasNoFilesort() {
        // 与实际清理一样，截止时间之前只有少量记录
        Map<String, Object> plan = explain(AuditRepository.DELETE_BEFORE_SQL,
                Timestamp.from(Instant.now().minus(58, ChronoUnit.MINUTES)), 5000);
        assertEquals("idx_created", plan.get("key"), plan.toString());
        assertFalse(String.valueOf(plan.get("Extra")).contains("filesort"), plan.toString());
    }
}
