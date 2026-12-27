package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.store.AuditRepository;
import com.mcphub.server.store.AuditRow;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

class AuditApiIT extends AdminApiTestBase {

    @Autowired
    AuditRepository audit;

    @AfterEach
    void removeAuditRows() {
        // 清理本类写入的审计，避免共用容器里其他测试看到旧记录
        jdbc.sql("DELETE FROM hub_audit_log WHERE user_name LIKE 'audit-%'").update();
    }

    private static final String REQUEST_ID = "3c2b1a09-8f7e-4d6c-9b5a-4f3e2d1c0b9a";

    private static AuditRow row(String user, String outcome) {
        return new AuditRow(7L, user, "sql_query", 3L, "ds-audit", "prod", "select 1", 12, 1, outcome, null, null,
                "1.2.3.4", REQUEST_ID);
    }

    private void insertAt(String user, String outcome, Instant at) {
        audit.insert(row(user, outcome));
        jdbc.sql("UPDATE hub_audit_log SET created_at = ? WHERE user_name = ? AND outcome = ? ORDER BY id DESC LIMIT 1")
                .params(java.sql.Timestamp.from(at), user, outcome).update();
    }

    @Test
    void filtersAndPaging() {
        String user = uniq("audit");
        audit.insert(row(user, "SUCCESS"));
        audit.insert(row(user, "REJECTED"));
        audit.insert(row(user, "ERROR"));
        Resp rejected = get("/audit?userName=" + user + "&outcome=REJECTED");
        assertEquals(200, rejected.status(), rejected.body());
        assertEquals(1, json(rejected).get("items").size());
        assertEquals("REJECTED", json(rejected).get("items").get(0).get("outcome").asString());
        Resp paged = get("/audit?userName=" + user + "&size=1");
        assertEquals(3, json(paged).get("total").asLong());
        assertEquals(1, json(paged).get("items").size());
        assertEquals(1, json(paged).get("size").asInt());
        // 倒序：第一页是最后写入的
        assertEquals("ERROR", json(paged).get("items").get(0).get("outcome").asString());
        Resp second = get("/audit?userName=" + user + "&size=1&page=2");
        assertEquals("REJECTED", json(second).get("items").get(0).get("outcome").asString());
        assertEquals(1, json(get("/audit?userName=" + user + "&tool=sql_query&datasourceCode=ds-audit&tokenId=7&outcome=SUCCESS"))
                .get("items").size());
        assertEquals(0, json(get("/audit?userName=" + user + "&tool=other")).get("items").size());
    }

    @Test
    void requestIdIsExactAndCombinesWithOtherFilters() {
        String user = uniq("audit");
        String id = java.util.UUID.randomUUID().toString();
        audit.insert(row(user, "SUCCESS"));
        audit.insert(new AuditRow(7L, user, "sql_query", 3L, "ds-audit", "prod", "select 2", 12, 1, "ERROR",
                null, null, "1.2.3.4", id));
        String url = "/audit?userName=" + user + "&requestId=";
        JsonNode result = json(get(url + id.toUpperCase(java.util.Locale.ROOT)));
        assertEquals(1, result.get("total").asLong());
        assertEquals(id, result.get("items").get(0).get("requestId").asString());
        assertEquals(0, json(get(url + id + "&outcome=SUCCESS")).get("total").asLong());
        assertEquals(0, json(get(url + id + "&from=" + Instant.now().plusSeconds(3600))).get("total").asLong());
        assertEquals(2, json(get(url)).get("total").asLong());
        assertEquals(400, get(url + id.substring(0, 8)).status());
        assertEquals(400, get(url + "x".repeat(36)).status());
    }

    @Test
    void maxIdKeepsNewInsertsOutOfLaterPages() {
        String user = uniq("audit");
        audit.insert(row(user, "SUCCESS"));
        audit.insert(row(user, "REJECTED"));
        String url = "/audit?userName=" + user + "&size=1";
        long maxId = json(get(url)).get("items").get(0).get("id").asLong();
        audit.insert(row(user, "ERROR"));
        JsonNode second = json(get(url + "&maxId=" + maxId + "&page=2"));
        assertEquals(2, second.get("total").asLong());
        assertEquals("SUCCESS", second.get("items").get(0).get("outcome").asString());
        assertEquals(3, json(get(url)).get("total").asLong());
        assertEquals(400, get(url + "&maxId=0").status());
    }

    @Test
    void defaultRangeIsLast24Hours() {
        String user = uniq("audit");
        insertAt(user, "SUCCESS", Instant.now().minus(2, ChronoUnit.DAYS));
        audit.insert(row(user, "REJECTED"));
        Resp r = get("/audit?userName=" + user);
        assertEquals(1, json(r).get("total").asLong());
        assertEquals("REJECTED", json(r).get("items").get(0).get("outcome").asString());
        // 显式给出时间范围可以查到更早的记录
        String from = Instant.now().minus(3, ChronoUnit.DAYS).toString();
        assertEquals(2, json(get("/audit?userName=" + user + "&from=" + from)).get("total").asLong());
        String to = Instant.now().minus(1, ChronoUnit.DAYS).toString();
        JsonNode old = json(get("/audit?userName=" + user + "&from=" + from + "&to=" + to));
        assertEquals(1, old.get("total").asLong());
        assertEquals("SUCCESS", old.get("items").get(0).get("outcome").asString());
    }

    @Test
    void sizeDefaultsAndCap() {
        assertEquals(50, json(get("/audit")).get("size").asInt());
        assertEquals(200, json(get("/audit?size=1000")).get("size").asInt());
        assertEquals(200, json(get("/audit?size=200")).get("size").asInt());
        assertEquals(400, get("/audit?size=0").status());
        assertEquals(400, get("/audit?size=-5").status());
        assertEquals(400, get("/audit?page=0").status());
        assertEquals(400, get("/audit?size=abc").status());
        assertEquals(400, get("/audit?from=yesterday").status());
    }

    @Test
    void getByIdAndTimesInIso() {
        String user = uniq("audit");
        audit.insert(row(user, "SUCCESS"));
        long id = json(get("/audit?userName=" + user)).get("items").get(0).get("id").asLong();
        Resp r = get("/audit/" + id);
        assertEquals(200, r.status());
        assertEquals("select 1", json(r).get("statement").asString());
        assertEquals(REQUEST_ID, json(r).get("requestId").asString());
        assertTrue(json(r).get("createdAt").asString().endsWith("Z"), r.body());
        assertEquals(404, get("/audit/99999999").status());
    }

    @Test
    void writeOnlyIncludesRejectedWriteAttempts() {
        String user = uniq("audit");
        audit.insert(new AuditRow(7L, user, "sql_execute", 3L, "ds-audit", "prod", "update t set a = 1 where id = 1",
                5, null, "SUCCESS", null, null, "1.2.3.4", REQUEST_ID, "UPDATE", 1L, null, null));
        // 被拒的写调用没有语句类型，也要算作写操作
        audit.insert(new AuditRow(7L, user, "sql_execute", 3L, "ds-audit", "prod", "delete from t", 1, null,
                "REJECTED", "UNCONDITIONAL_WRITE", "拒绝", "1.2.3.4", REQUEST_ID));
        // 用读工具发的写语句
        audit.insert(new AuditRow(7L, user, "sql_query", 3L, "ds-audit", "prod", "update t set a = 2", 1, null,
                "REJECTED", "STATEMENT_TYPE", "拒绝", "1.2.3.4", REQUEST_ID, "UPDATE", null, null, null));
        audit.insert(row(user, "SUCCESS"));
        assertEquals(4, json(get("/audit?userName=" + user)).get("total").asLong());
        JsonNode writes = json(get("/audit?userName=" + user + "&writeOnly=true"));
        assertEquals(3, writes.get("total").asLong(), writes.toString());
        assertEquals(4, json(get("/audit?userName=" + user + "&writeOnly=false")).get("total").asLong());
    }
}
