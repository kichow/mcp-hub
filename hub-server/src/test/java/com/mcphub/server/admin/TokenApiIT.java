package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Env;
import com.mcphub.server.token.TokenService;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

class TokenApiIT extends AdminApiTestBase {

    @Autowired
    TokenService tokenService;

    private JsonNode createToken(String user) {
        Resp r = post("/tokens", Map.of("userName", user, "remark", "备注"));
        assertEquals(201, r.status(), r.body());
        return json(r);
    }

    private long ds() {
        return insertDatasource(uniq("tk"), "mysql", Env.TEST, Map.of("host", "h", "username", "u"), Map.of());
    }

    @Test
    void rawTokenShownOnce() {
        String user = uniq("user");
        Resp r = post("/tokens", Map.of("userName", user));
        assertEquals(201, r.status(), r.body());
        JsonNode body = json(r);
        String raw = body.get("rawToken").asString();
        assertTrue(raw.startsWith("hub_"), raw);
        assertEquals(user, body.get("token").get("userName").asString());
        assertEquals(raw.substring(0, 12), body.get("token").get("tokenPrefix").asString());
        assertTrue(body.get("token").get("enabled").asBoolean());
        assertTrue(body.get("token").get("createdAt").asString().endsWith("Z"), r.body());
        assertTrue(body.get("clientConfig").toString().contains(raw));
        JsonNode server = body.get("clientConfig").get("mcpServers").get("mcp-hub");
        assertEquals("http", server.get("type").asString());
        assertEquals("http://localhost:" + port + "/mcp", server.get("url").asString());
        assertEquals("Bearer " + raw, server.get("headers").get("Authorization").asString());
        assertTrue(tokenService.authenticate(raw).isPresent());

        Resp list = get("/tokens");
        assertEquals(200, list.status());
        assertFalse(list.body().contains(raw));
        assertTrue(json(list).valueStream().anyMatch(n -> n.get("userName").asString().equals(user)));
        long id = body.get("token").get("id").asLong();
        assertFalse(put("/tokens/" + id, Map.of("userName", user)).body().contains(raw));
        // 操作日志里没有令牌原文，也没有摘要
        String detail = String.valueOf(jdbc.sql("SELECT detail FROM hub_admin_log WHERE action = 'TOKEN_CREATE' AND target_id = ?")
                .param(id).query(String.class).single());
        assertFalse(detail.contains(raw), detail);
        assertTrue(detail.contains(user), detail);
    }

    @Test
    void listFollowsLinkedAccountAvailabilityWithoutChangingTheTokenSwitch() {
        long owner = adminId(newMember());
        var created = post("/tokens", Map.of("userName", uniq("owner"), "adminId", owner));
        assertEquals(201, created.status());
        var result = json(created);
        long id = result.get("token").get("id").asLong();
        String raw = result.get("rawToken").asString();
        assertTrue(tokenInList(id).path("adminActive").asBoolean(false));
        assertTrue(tokenService.authenticate(raw).isPresent());
        assertEquals(204, post("/admins/" + owner + "/disable", null).status());
        var unavailable = tokenInList(id);
        assertTrue(unavailable.get("enabled").asBoolean());
        assertFalse(unavailable.get("adminActive").asBoolean());
        assertTrue(tokenService.authenticate(raw).isEmpty());
        assertEquals(204, post("/admins/" + owner + "/enable", null).status());
        assertTrue(tokenInList(id).get("adminActive").asBoolean());
        assertTrue(tokenService.authenticate(raw).isPresent());
        jdbc.sql("DELETE FROM hub_admin WHERE id=?").param(owner).update();
        assertFalse(tokenInList(id).get("adminActive").asBoolean());
        assertTrue(tokenService.authenticate(raw).isEmpty());
    }

    @Test
    void clientConfigUrlFollowsForwardedProto() {
        Resp r = api(org.springframework.http.HttpMethod.POST, "/tokens", Map.of("userName", uniq("user")),
                "X-Forwarded-Proto", "https");
        assertEquals("https://localhost:" + port + "/mcp",
                json(r).get("clientConfig").get("mcpServers").get("mcp-hub").get("url").asString());
        // 非法取值回退为请求自身的协议
        Resp bad = api(org.springframework.http.HttpMethod.POST, "/tokens", Map.of("userName", uniq("user")),
                "X-Forwarded-Proto", "javascript");
        assertEquals("http://localhost:" + port + "/mcp",
                json(bad).get("clientConfig").get("mcpServers").get("mcp-hub").get("url").asString());
    }

    @Test
    void tokenValidation() {
        assertEquals(400, post("/tokens", Map.of("userName", " ")).status());
        assertEquals(400, post("/tokens", Map.of("remark", "x")).status());
        assertEquals(400, post("/tokens", Map.of("userName", "x".repeat(65))).status());
        Map<String, Object> past = new LinkedHashMap<>();
        past.put("userName", "u");
        past.put("expiresAt", Instant.now().minus(1, ChronoUnit.DAYS).toString());
        assertEquals(400, post("/tokens", past).status());
        past.put("expiresAt", "tomorrow");
        assertEquals(400, post("/tokens", past).status());
        Map<String, Object> future = Map.of("userName", "u", "expiresAt", Instant.now().plus(1, ChronoUnit.DAYS).toString());
        Resp ok = post("/tokens", future);
        assertEquals(201, ok.status(), ok.body());
        assertTrue(json(ok).get("token").get("expiresAt").asString().endsWith("Z"));
    }

    @Test
    void updateToken() {
        JsonNode created = createToken(uniq("user"));
        long id = created.get("token").get("id").asLong();
        String expires = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString();
        Resp r = put("/tokens/" + id, Map.of("userName", "改名", "expiresAt", expires, "remark", "新备注"));
        assertEquals(200, r.status(), r.body());
        assertEquals("改名", json(r).get("userName").asString());
        assertEquals(expires, json(r).get("expiresAt").asString());
        assertEquals("新备注", json(r).get("remark").asString());
        assertEquals(404, put("/tokens/99999999", Map.of("userName", "x")).status());
        assertEquals(400, put("/tokens/" + id, Map.of("userName", "")).status());
        // 清空过期时间
        Resp cleared = put("/tokens/" + id, Map.of("userName", "改名"));
        assertTrue(json(cleared).get("expiresAt").isNull(), cleared.body());
    }

    @Test
    void staleTokenEditsAndTogglesCannotOverwriteNewerValues() {
        var created = createToken(uniq("revision"));
        var token = created.get("token");
        long id = token.get("id").asLong();
        String path = "/tokens/" + id;
        String revision = token.path("revision").asString("missing");
        // 令牌的日常使用会更新 last_used_at，不能让管理员的编辑失效。
        assertTrue(tokenService.authenticate(created.get("rawToken").asString()).isPresent());
        assertEquals(revision, tokenInList(id).path("revision").asString("missing"));
        String expires = Instant.now().plusSeconds(86400).truncatedTo(ChronoUnit.SECONDS).toString();
        var first = put(path, Map.of("userName", "先保存", "revision", revision, "expiresAt", expires));
        assertEquals(200, first.status(), first.body());
        var stale = put(path, Map.of("userName", "旧窗口", "revision", revision));
        assertConflict(stale);
        assertConflict(post(path + "/disable?revision=" + revision, null));
        var current = tokenInList(id);
        assertEquals("先保存", current.get("userName").asString());
        assertEquals(expires, current.get("expiresAt").asString());
        assertTrue(current.get("enabled").asBoolean());
        String next = json(first).get("revision").asString();
        assertFalse(next.isBlank());
        assertEquals(next, current.get("revision").asString());
        assertEquals(204, post(path + "/disable?revision=" + next, null).status());
        assertConflict(post(path + "/enable?revision=" + next, null));
        assertFalse(tokenInList(id).get("enabled").asBoolean());
        // 失败的提交不能留下成功日志。
        assertEquals(List.of("TOKEN_CREATE", "TOKEN_UPDATE", "TOKEN_DISABLE"), jdbc.sql(
                "SELECT action FROM hub_admin_log WHERE target_type = 'TOKEN' AND target_id = ? ORDER BY id")
                .param(id).query(String.class).list());
    }

    @Test
    void staleLinkCannotEraseNewlySavedPermissions() {
        var token = createToken(uniq("owner")).get("token");
        long id = token.get("id").asLong();
        String path = "/permissions?subjectType=TOKEN&subjectId=" + id;
        long version = json(get(path)).get("version").asLong();
        var grant = Map.of("datasourceId", ds(), "statements", List.of("SELECT"));
        assertEquals(204, putExact(path, Map.of("version", version, "items", List.of(grant))).status());
        String link = "/tokens/" + id + "/admin";
        long owner = adminId(adminName);
        assertConflict(put(link, Map.of("adminId", owner, "revision", token.path("revision").asString("missing"))));
        assertEquals(1, json(get(path)).get("items").size());
        String current = tokenInList(id).get("revision").asString();
        assertEquals(204, put(link, Map.of("adminId", owner, "revision", current)).status());
        assertConflict(put(link, Map.of("revision", current)));
        assertEquals(owner, tokenInList(id).get("adminId").asLong());
    }

    @Test
    void concurrentEditorsCanOnlyCommitOneUpdateForTheSameRevision() throws Exception {
        var token = createToken(uniq("parallel")).get("token");
        String path = "/tokens/" + token.get("id").asLong();
        String revision = token.path("revision").asString("missing");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = pool.submit(() -> put(path, Map.of("userName", "甲", "revision", revision)));
            var b = pool.submit(() -> put(path, Map.of("userName", "乙", "revision", revision)));
            var results = List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS));
            assertEquals(List.of(200, 409), results.stream().map(Resp::status).sorted().toList());
        }
    }

    private JsonNode tokenInList(long id) {
        return json(get("/tokens")).valueStream().filter(n -> n.get("id").asLong() == id)
                .findFirst().orElseThrow();
    }

    private void assertConflict(Resp r) {
        assertEquals(409, r.status(), r.body());
        assertEquals("VERSION_CONFLICT", json(r).get("code").asString());
    }

    @Test
    void listIncludesGrantCountAndAccount() {
        long granted = createToken(uniq("user")).get("token").get("id").asLong();
        long none = createToken(uniq("user")).get("token").get("id").asLong();
        long version = json(get("/permissions?subjectType=TOKEN&subjectId=" + granted)).get("version").asLong();
        List<Map<String, Object>> items = List.of(
                Map.of("datasourceId", ds(), "statements", List.of("SELECT")),
                Map.of("datasourceId", ds(), "statements", List.of("SELECT")));
        assertEquals(204, putExact("/permissions?subjectType=TOKEN&subjectId=" + granted,
                Map.of("version", version, "items", items)).status());
        Resp list = get("/tokens");
        assertEquals(200, list.status(), list.body());
        Map<Long, JsonNode> rows = new LinkedHashMap<>();
        json(list).valueStream().forEach(n -> rows.put(n.get("id").asLong(), n));
        assertEquals(2, rows.get(granted).get("grantCount").asInt(), list.body());
        assertEquals(0, rows.get(none).get("grantCount").asInt(), list.body());
        // 其余字段照旧平铺在同一层，独立令牌的关联账号为 null
        assertTrue(rows.get(granted).has("tokenPrefix"), list.body());
        assertTrue(rows.get(granted).get("createdAt").asString().endsWith("Z"), list.body());
        assertTrue(rows.get(granted).get("adminId").isNull(), list.body());
        assertTrue(rows.get(granted).get("adminName").isNull(), list.body());
        assertTrue(rows.get(granted).get("adminActive").isNull(), list.body());
    }

    @Test
    void legacyGrantsEndpointsRemoved() {
        long tokenId = createToken(uniq("user")).get("token").get("id").asLong();
        assertEquals(404, get("/tokens/" + tokenId + "/grants").status());
        assertEquals(404, putExact("/tokens/" + tokenId + "/grants", Map.of("datasourceIds", List.of(), "version", 1))
                .status());
    }

    @Test
    void disableTakesEffectImmediately() {
        JsonNode created = createToken(uniq("user"));
        long id = created.get("token").get("id").asLong();
        String raw = created.get("rawToken").asString();
        assertTrue(tokenService.authenticate(raw).isPresent());
        assertEquals(204, post("/tokens/" + id + "/disable", null).status());
        assertTrue(tokenService.authenticate(raw).isEmpty());
        assertEquals(204, post("/tokens/" + id + "/enable", null).status());
        assertTrue(tokenService.authenticate(raw).isPresent());
        assertEquals(404, post("/tokens/99999999/disable", null).status());
        List<String> actions = jdbc.sql("SELECT action FROM hub_admin_log WHERE target_type = 'TOKEN' AND target_id = ? ORDER BY id")
                .param(id).query(String.class).list();
        assertEquals(List.of("TOKEN_CREATE", "TOKEN_DISABLE", "TOKEN_ENABLE"), actions);
    }
}
