package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Env;
import com.mcphub.server.store.AuditRepository;
import com.mcphub.server.store.AuditRow;
import com.mcphub.server.store.PermissionRepository;
import com.mcphub.server.store.PermissionRow;
import com.mcphub.server.store.SubjectType;
import com.mcphub.server.token.TokenService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JsonNode;

/**
 * 成员用自己的会话调用越权接口：管理员接口 403、别人的令牌和审计 404，且不改变任何数据。
 */
class MemberScopeIT extends AdminApiTestBase {

    private static final String FORBIDDEN = "{\"error\":\"FORBIDDEN\",\"message\":\"需要管理员权限\"}";

    @Autowired
    PermissionRepository permissions;

    @Autowired
    AuditRepository audit;

    @Autowired
    TokenService tokenService;

    private long memberId;
    private String memberCookie;
    private long otherId;

    @BeforeEach
    void loginMember() {
        String member = newMember();
        memberId = adminId(member);
        memberCookie = loginCookie(member, PASSWORD);
        otherId = adminId(newMember());
    }

    @AfterEach
    void removeAuditRows() {
        jdbc.sql("DELETE FROM hub_audit_log WHERE user_name LIKE 'ms-%'").update();
    }

    private Resp member(HttpMethod method, String path, Object body) {
        return http(method, "/admin/api" + path, memberCookie, body);
    }

    private long ds() {
        return insertDatasource(uniq("ms"), "mysql", Env.TEST, Map.of("host", "h", "username", "u"), Map.of());
    }

    /** 管理员给某个账号发一个关联令牌。 */
    private long tokenOf(long adminId) {
        Resp r = post("/tokens", Map.of("userName", uniq("ms"), "adminId", adminId));
        assertEquals(201, r.status(), r.body());
        return json(r).get("token").get("id").asLong();
    }

    private void assertForbidden(Resp r) {
        assertEquals(403, r.status(), r.body());
        assertEquals(FORBIDDEN, r.body());
    }

    @Test
    void permissionApisAreAdminOnly() {
        long sql = ds();
        String path = "/permissions?subjectType=ADMIN&subjectId=" + memberId;
        Map<String, Object> body = Map.of("version", 1, "items", List.of(Map.of("datasourceId", sql,
                "statements", List.of("SELECT", "UPDATE"), "writeSchemas", List.of("app"), "datasourceVersion", 1)));
        assertForbidden(member(HttpMethod.PUT, path, body));
        assertForbidden(member(HttpMethod.GET, path, null));
        assertTrue(permissions.list(SubjectType.ADMIN, memberId).isEmpty());
        // 改令牌关联同样只有管理员能做
        long mine = tokenOf(memberId);
        Map<String, Object> unlink = new LinkedHashMap<>();
        unlink.put("adminId", null);
        assertForbidden(member(HttpMethod.PUT, "/tokens/" + mine + "/admin", unlink));
        assertEquals(memberId, json(get("/tokens")).valueStream().filter(n -> n.get("id").asLong() == mine)
                .findFirst().orElseThrow().get("adminId").asLong());
    }

    @Test
    void datasourceWritesAreAdminOnly() {
        long id = ds();
        String before = json(get("/datasources/" + id)).toString();
        Map<String, Object> body = Map.of("code", uniq("ms"), "name", "n", "type", "mysql", "env", "test",
                "config", Map.of("host", "h", "username", "u"), "secrets", Map.of());
        assertForbidden(member(HttpMethod.POST, "/datasources", body));
        assertForbidden(member(HttpMethod.PUT, "/datasources/" + id, body));
        assertForbidden(member(HttpMethod.POST, "/datasources/" + id + "/disable?version=1", null));
        assertForbidden(member(HttpMethod.POST, "/datasources/" + id + "/enable?version=1", null));
        assertForbidden(member(HttpMethod.POST, "/datasources/test", body));
        assertForbidden(member(HttpMethod.GET, "/datasources/" + id + "/schemas", null));
        // 数据不变
        assertEquals(before, json(get("/datasources/" + id)).toString());
        assertFalse(datasources.existsByCode((String) body.get("code")));
        // 查看照常
        assertEquals(200, member(HttpMethod.GET, "/datasources", null).status());
        assertEquals(200, member(HttpMethod.GET, "/datasources/" + id, null).status());
    }

    @Test
    void memberSeesAndManagesOnlyOwnTokens() {
        long others = tokenOf(otherId);
        long standalone = json(post("/tokens", Map.of("userName", uniq("ms")))).get("token").get("id").asLong();
        // 成员发令牌：请求体里的 adminId 被忽略，令牌关联到自己
        Resp created = member(HttpMethod.POST, "/tokens", Map.of("userName", uniq("ms"), "adminId", otherId));
        assertEquals(201, created.status(), created.body());
        long mine = json(created).get("token").get("id").asLong();
        assertEquals(memberId, json(created).get("token").get("adminId").asLong());

        List<Long> visible = json(member(HttpMethod.GET, "/tokens", null)).valueStream()
                .map(n -> n.get("id").asLong()).toList();
        assertEquals(List.of(mine), visible);

        // 别人的令牌、独立令牌：一律 404，令牌仍然可用
        for (long id : List.of(others, standalone)) {
            assertEquals(404, member(HttpMethod.POST, "/tokens/" + id + "/disable", null).status());
            assertEquals(404, member(HttpMethod.POST, "/tokens/" + id + "/enable", null).status());
            assertEquals(404, member(HttpMethod.PUT, "/tokens/" + id, Map.of("userName", "改名")).status());
            JsonNode row = json(get("/tokens")).valueStream().filter(n -> n.get("id").asLong() == id).findFirst()
                    .orElseThrow();
            assertTrue(row.get("enabled").asBoolean());
            assertFalse(row.get("userName").asString().equals("改名"));
        }
        // 自己的令牌可以停用
        assertEquals(204, member(HttpMethod.POST, "/tokens/" + mine + "/disable", null).status());
    }

    @Test
    void staleOwnerIsDeniedBeforeCheckingTheRevision() {
        long id = tokenOf(memberId);
        String path = "/tokens/" + id;
        var row = json(member(HttpMethod.GET, "/tokens", null)).get(0);
        String oldRevision = row.get("revision").asString();
        assertEquals(204, put(path + "/admin", Map.of("adminId", otherId, "revision", oldRevision)).status());
        assertEquals(404, member(HttpMethod.PUT, path, Map.of("userName", "旧窗口", "revision", oldRevision)).status());
        assertEquals(404, member(HttpMethod.POST, path + "/disable?revision=" + oldRevision, null).status());
        var current = json(get("/tokens")).valueStream().filter(r -> r.get("id").asLong() == id)
                .findFirst().orElseThrow();
        assertTrue(current.get("enabled").asBoolean());
        assertEquals(row.get("userName"), current.get("userName"));
        assertEquals(otherId, current.get("adminId").asLong());
    }

    @Test
    void memberSeesOnlyOwnAudit() {
        String mark = uniq("ms");
        String otherRequest = java.util.UUID.randomUUID().toString();
        audit.insert(new AuditRow(1L, mark, "sql_query", 3L, "ds", "test", "select 1", 1, 1, "SUCCESS", null, null,
                "1.2.3.4", null, "SELECT", null, memberId, "我"));
        audit.insert(new AuditRow(2L, mark, "sql_query", 3L, "ds", "test", "select 2", 1, 1, "SUCCESS", null, null,
                "1.2.3.4", otherRequest, "SELECT", null, otherId, "别人"));
        audit.insert(new AuditRow(3L, mark, "sql_query", 3L, "ds", "test", "select 3", 1, 1, "REJECTED", null, null,
                "1.2.3.4", null, null, null, null, null));
        JsonNode mine = json(member(HttpMethod.GET, "/audit?userName=" + mark, null));
        assertEquals(1, mine.get("total").asLong(), mine.toString());
        assertEquals("select 1", mine.get("items").get(0).get("statement").asString());
        // 管理员看全部
        assertEquals(3, json(get("/audit?userName=" + mark)).get("total").asLong());
        String byRequest = "/audit?requestId=" + otherRequest;
        assertEquals(1, json(get(byRequest)).get("total").asLong());
        assertEquals(0, json(member(HttpMethod.GET, byRequest, null)).get("total").asLong());
        // 详情：自己的 200，别人的 404
        List<Long> ids = jdbc.sql("SELECT id FROM hub_audit_log WHERE user_name = ? ORDER BY id").param(mark)
                .query(Long.class).list();
        assertEquals(200, member(HttpMethod.GET, "/audit/" + ids.get(0), null).status());
        assertEquals(404, member(HttpMethod.GET, "/audit/" + ids.get(1), null).status());
        assertEquals(404, member(HttpMethod.GET, "/audit/" + ids.get(2), null).status());
        // 概况只算自己名下的
        String range = "?from=" + java.time.Instant.now().minusSeconds(3600) + "&to="
                + java.time.Instant.now().plusSeconds(3600);
        long adminTotal = json(get("/audit/summary" + range)).get("total").asLong();
        long memberTotal = json(member(HttpMethod.GET, "/audit/summary" + range, null)).get("total").asLong();
        assertEquals(1, memberTotal);
        assertTrue(adminTotal >= 3, String.valueOf(adminTotal));
    }

    @Test
    void memberReadsOwnPermissions() {
        long sql = ds();
        permissions.replaceAll(SubjectType.ADMIN, memberId, List.of(new PermissionRow(SubjectType.ADMIN, memberId,
                sql, Set.of("SELECT"), Set.of("app"), Set.of(), false)));
        permissions.replaceAll(SubjectType.ADMIN, otherId, List.of(new PermissionRow(SubjectType.ADMIN, otherId,
                ds(), Set.of("SELECT"), Set.of(), Set.of(), false)));
        Resp r = member(HttpMethod.GET, "/me/permissions", null);
        assertEquals(200, r.status(), r.body());
        JsonNode items = json(r).get("items");
        assertEquals(1, items.size(), r.body());
        assertEquals(sql, items.get(0).get("datasourceId").asLong());
        assertEquals("app", items.get(0).get("readSchemas").get(0).asString());
    }

    @Test
    void pathVariantsStillForbidden() {
        long id = ds();
        String path = "/permissions/?subjectType=ADMIN&subjectId=" + memberId;
        assertForbidden(member(HttpMethod.GET, path, null));
        assertForbidden(http(HttpMethod.GET, "/admin/api//datasources/" + id + "/schemas", memberCookie, null));
        assertForbidden(http(HttpMethod.GET, "/ADMIN/API/Permissions?subjectType=ADMIN&subjectId=" + memberId,
                memberCookie, null));
    }

    @Test
    void memberCannotRelinkOwnTokenByUpdate() {
        Resp created = member(HttpMethod.POST, "/tokens", Map.of("userName", uniq("ms")));
        long mine = json(created).get("token").get("id").asLong();
        Resp r = member(HttpMethod.PUT, "/tokens/" + mine, Map.of("userName", "改名", "adminId", otherId));
        assertEquals(200, r.status(), r.body());
        assertEquals(memberId, json(r).get("adminId").asLong(), r.body());
        assertEquals(memberId, jdbc.sql("SELECT admin_id FROM hub_token WHERE id = ?").param(mine)
                .query(Long.class).single());
    }
}
