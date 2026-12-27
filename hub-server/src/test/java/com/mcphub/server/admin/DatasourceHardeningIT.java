package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Env;
import com.mcphub.server.runtime.DatasourceRuntime;
import com.mcphub.server.support.FakeConnectorConfig;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.JsonNode;

/**
 * C2（坏行不拖垮刷新）、C3（乐观锁）、C4（端点字段按默认值比较）。
 */
class DatasourceHardeningIT extends AdminApiTestBase {

    private static final String BASE = "/datasources";
    private static final String CONFLICT = "数据源已被他人修改，请刷新后重试";

    @Autowired
    DatasourceRuntime runtime;

    private long fake(String code) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("code", code);
        b.put("name", code);
        b.put("type", FakeConnectorConfig.TYPE);
        b.put("env", "test");
        b.put("config", Map.of("url", "fake://a"));
        b.put("secrets", Map.of("password", "fake-pw"));
        Resp r = post(BASE, b);
        assertEquals(201, r.status(), r.body());
        return json(r).get("id").asLong();
    }

    private Map<String, Object> editBody(long id, String name) {
        JsonNode cur = json(get(BASE + "/" + id));
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("code", cur.get("code").asString());
        b.put("name", name);
        b.put("type", cur.get("type").asString());
        b.put("env", cur.get("env").asString());
        b.put("config", mapper.convertValue(cur.get("config"), Map.class));
        b.put("secrets", Map.of());
        b.put("version", cur.get("version").asLong());
        return b;
    }

    @Test
    void c3StaleVersionIs409() {
        long id = fake(uniq("c3"));
        Map<String, Object> mine = editBody(id, "我的修改");
        Map<String, Object> theirs = editBody(id, "别人的修改");
        assertEquals(200, putExact(BASE + "/" + id, theirs).status());
        Resp r = putExact(BASE + "/" + id, mine);
        assertEquals(409, r.status(), r.body());
        assertEquals("CONFLICT", json(r).get("error").asString());
        assertEquals(CONFLICT, json(r).get("message").asString());
        assertEquals("VERSION_CONFLICT", json(r).get("code").asString());
        assertEquals("别人的修改", json(get(BASE + "/" + id)).get("name").asString());
    }

    @Test
    void c3OtherConflictsHaveNoVersionCode() {
        // 编码重复同样是 409，但不带 VERSION_CONFLICT，前端据此区分
        String code = uniq("c3");
        fake(code);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("code", code);
        b.put("name", code);
        b.put("type", FakeConnectorConfig.TYPE);
        b.put("env", "test");
        b.put("config", Map.of("url", "fake://a"));
        Resp dup = post(BASE, b);
        assertEquals(409, dup.status(), dup.body());
        assertEquals("CONFLICT", json(dup).get("error").asString());
        assertFalse(json(dup).has("code"), dup.body());
    }

    @Test
    void c3MissingVersionIs400() {
        long id = fake(uniq("c3"));
        Map<String, Object> b = editBody(id, "x");
        b.remove("version");
        Resp r = putExact(BASE + "/" + id, b);
        assertEquals(400, r.status(), r.body());
        assertTrue(json(r).get("message").asString().contains("version"));
    }

    @Test
    void c3UpdateDoesNotWriteBackEnabled() {
        long id = fake(uniq("c3"));
        Map<String, Object> b = editBody(id, "改名");
        // 模拟读取之后、保存之前被停用（不改版本号的极端情况）：保存不得把它重新启用
        jdbc.sql("UPDATE hub_datasource SET enabled = 0 WHERE id = ?").param(id).update();
        assertEquals(200, putExact(BASE + "/" + id, b).status());
        assertFalse(datasources.findById(id).orElseThrow().enabled());
    }

    @Test
    void c3PermissionsCarryVersion() {
        long tokenId = json(post("/tokens", Map.of("userName", uniq("u")))).get("token").get("id").asLong();
        long ds = fake(uniq("c3"));
        String path = "/permissions?subjectType=TOKEN&subjectId=" + tokenId;
        long v = json(get(path)).get("version").asLong();
        List<Map<String, Object>> items = List.of(Map.of("datasourceId", ds));
        assertEquals(204, putExact(path, Map.of("items", items, "version", v)).status());
        assertEquals(v + 1, json(get(path)).get("version").asLong());
        // 用旧版本再提交：409，权限不变
        Resp stale = putExact(path, Map.of("items", List.of(), "version", v));
        assertEquals(409, stale.status(), stale.body());
        assertEquals("CONFLICT", json(stale).get("error").asString());
        assertEquals("VERSION_CONFLICT", json(stale).get("code").asString());
        assertEquals(List.of(ds), json(get(path)).get("items").valueStream()
                .map(n -> n.get("datasourceId").asLong()).toList());
        // 不带版本：400
        assertEquals(400, putExact(path, Map.of("items", List.of())).status());
    }

    @Test
    void c4RedisFromReadmeCurlCanBeRenamed() {
        // 按 README 的 curl 建 Redis 数据源：不带 mode 以外的布尔、整数字段
        String code = uniq("c4");
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("code", code);
        b.put("name", "示例缓存");
        b.put("type", "redis");
        b.put("env", "dev");
        b.put("config", Map.of("mode", "standalone", "nodes", "10.255.255.1:6379"));
        b.put("secrets", Map.of("password", "redis-Secret-1"));
        Resp created = post(BASE, b);
        assertEquals(201, created.status(), created.body());
        long id = json(created).get("id").asLong();
        // 前端编辑时会把所有字段按默认值补齐后提交：tls=false、database=0
        Map<String, Object> edit = editBody(id, "只改名称");
        edit.put("config", Map.of("mode", "standalone", "nodes", "10.255.255.1:6379", "tls", "false",
                "database", "0", "username", ""));
        Resp r = putExact(BASE + "/" + id, edit);
        assertEquals(200, r.status(), r.body());
        assertEquals("redis-Secret-1", datasources.findById(id).orElseThrow().secrets().get("password"));
        // 真正改成 TLS 仍然要求重填密码
        Map<String, Object> tls = editBody(id, "只改名称");
        tls.put("config", Map.of("mode", "standalone", "nodes", "10.255.255.1:6379", "tls", "true"));
        assertEquals(400, putExact(BASE + "/" + id, tls).status());
    }

    @Test
    void c2BrokenRowIsSkippedAndFlagged() {
        long good = fake(uniq("c2ok"));
        String badCode = uniq("c2bad");
        long bad = insertDatasource(badCode, FakeConnectorConfig.TYPE, Env.TEST, Map.of("url", "fake://b"), Map.of());
        try {
            // 库里的环境值被手工改坏（如回滚到旧版本、手工 SQL）
            jdbc.sql("UPDATE hub_datasource SET env = 'xx' WHERE id = ?").param(bad).update();
            runtime.refreshNow();
            assertTrue(runtime.find(json(get(BASE + "/" + good)).get("code").asString()).isPresent());
            assertTrue(runtime.find(badCode).isEmpty());
            // 后台列表照常返回，坏行带上 loadError
            Resp list = get(BASE);
            assertEquals(200, list.status(), list.body());
            JsonNode badView = json(list).valueStream().filter(n -> n.get("id").asLong() == bad).findFirst()
                    .orElseThrow();
            assertFalse(badView.get("loadError").isNull());
            assertTrue(json(list).valueStream().filter(n -> n.get("id").asLong() == good)
                    .allMatch(n -> n.get("loadError").isNull()));
            Resp one = get(BASE + "/" + bad);
            assertEquals(200, one.status(), one.body());
            assertTrue(json(one).get("needsSecretReentry").asBoolean());
            // 重新填写全部字段后保存可以修好
            Map<String, Object> fix = new LinkedHashMap<>();
            fix.put("code", badCode);
            fix.put("name", "修好了");
            fix.put("type", FakeConnectorConfig.TYPE);
            fix.put("env", "test");
            fix.put("config", Map.of("url", "fake://b"));
            fix.put("secrets", Map.of("password", "new-pw"));
            fix.put("version", json(one).get("version").asLong());
            Resp fixed = putExact(BASE + "/" + bad, fix);
            assertEquals(200, fixed.status(), fixed.body());
            assertTrue(json(fixed).get("loadError").isNull());
            assertTrue(runtime.find(badCode).isPresent());
        } finally {
            jdbc.sql("DELETE FROM hub_datasource WHERE id = ?").param(bad).update();
            runtime.refreshNow();
        }
    }
}
