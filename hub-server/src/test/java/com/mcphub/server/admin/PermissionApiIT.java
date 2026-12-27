package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Env;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

/**
 * 权限配置接口：整体替换与读回、保存时的校验、乐观锁、已关联账号的令牌、操作日志、库名候选，以及令牌改关联。
 */
class PermissionApiIT extends AdminApiTestBase {

    private long mysql(String allowedSchemas) {
        Map<String, String> config = new LinkedHashMap<>();
        config.put("host", "h");
        config.put("username", "u");
        if (allowedSchemas != null) {
            config.put("allowedSchemas", allowedSchemas);
        }
        return insertDatasource(uniq("pm"), "mysql", Env.TEST, config, Map.of());
    }

    private long redis() {
        return insertDatasource(uniq("pr"), "redis", Env.TEST, Map.of("host", "h"), Map.of());
    }

    private long dm() {
        return insertDatasource(uniq("pd"), "dm", Env.TEST, Map.of("host", "h", "username", "u"), Map.of());
    }

    private static Map<String, Object> item(long datasourceId, List<String> statements, List<String> read,
                                            List<String> write, boolean allowUnconditional) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("datasourceId", datasourceId);
        m.put("statements", statements);
        m.put("readSchemas", read);
        m.put("writeSchemas", write);
        m.put("allowUnconditional", allowUnconditional);
        if (!write.isEmpty()) {
            m.put("datasourceVersion", 1);
        }
        return m;
    }

    private static String path(String type, long id) {
        return "/permissions?subjectType=" + type + "&subjectId=" + id;
    }

    private long version(String type, long id) {
        Resp r = get(path(type, id));
        assertEquals(200, r.status(), r.body());
        return json(r).get("version").asLong();
    }

    private Resp replace(String type, long id, List<Map<String, Object>> items) {
        return putExact(path(type, id), Map.of("version", version(type, id), "items", items));
    }

    @Test
    void newWritesRequireAPositiveIntegerDatasourceVersion() {
        long account = adminId(adminName);
        long sql = mysql("app");
        var grant = item(sql, List.of("INSERT"), List.of(), List.of("app"), false);
        grant.remove("datasourceVersion");
        assertBad(account, grant);
        for (Object bad : List.of(0, -1, 1.5, "1", "invalid", true)) {
            grant.put("datasourceVersion", bad);
            assertBad(account, grant);
        }
        assertEquals(1, version("ADMIN", account));
        assertEquals(0, json(get(path("ADMIN", account))).get("items").size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ADMIN", "TOKEN"})
    void changingEnvironmentInvalidatesEveryKindOfWriteExpansion(String type) {
        long id = type.equals("ADMIN") ? adminId(adminName)
                : json(post("/tokens", Map.of("userName", uniq("u")))).get("token").get("id").asLong();
        long sql = mysql("app,log");
        long other = mysql("app");
        var initial = item(sql, List.of("SELECT", "UPDATE"), List.of(), List.of("app"), false);
        assertEquals(204, replace(type, id, List.of(initial)).status());
        JsonNode before = json(get(path(type, id)));
        jdbc.sql("UPDATE hub_datasource SET env = 'prod', version = version + 1 WHERE id = ?").param(sql).update();

        var added = item(sql, List.of("SELECT", "UPDATE", " delete "), List.of(), List.of("app"), false);
        for (var expanded : List.of(added,
                item(sql, List.of("UPDATE"), List.of(), List.of("APP", "log"), false),
                item(sql, List.of("UPDATE"), List.of(), List.of("app"), true))) {
            var valid = item(other, List.of("INSERT"), List.of(), List.of("app"), false);
            Resp stale = replace(type, id, List.of(valid, expanded));
            assertEquals(409, stale.status(), stale.body());
            assertEquals("VERSION_CONFLICT", json(stale).get("code").asString());
            assertEquals(before, json(get(path(type, id))));
            var missing = new LinkedHashMap<>(expanded);
            missing.remove("datasourceVersion");
            assertEquals(400, replace(type, id, List.of(missing)).status());
        }
        assertEquals(1, count("SELECT COUNT(*) FROM hub_admin_log WHERE action = 'PERMISSION_REPLACE' "
                + "AND target_type = ? AND target_id = ?", type, id));
        added.put("datasourceVersion", 2);
        assertEquals(204, replace(type, id, List.of(added)).status());
        assertEquals(before.get("version").asLong() + 1, version(type, id));
    }

    @Test
    void staleWriteReportsVersionConflictBeforeCheckingTheNewSchemaWhitelist() {
        long account = adminId(adminName);
        long sql = mysql("shop,log");
        var grant = item(sql, List.of("UPDATE"), List.of(), List.of("log"), false);
        jdbc.sql("UPDATE hub_datasource SET config = JSON_SET(config, '$.allowedSchemas', 'shop'), "
                + "version = version + 1 WHERE id = ?").param(sql).update();

        Resp stale = replace("ADMIN", account, List.of(grant));
        assertEquals(409, stale.status(), stale.body());
        assertEquals("VERSION_CONFLICT", json(stale).get("code").asString());
        grant.put("datasourceVersion", 2);
        assertBad(account, grant);
        assertEquals(1, version("ADMIN", account));
        assertEquals(0, json(get(path("ADMIN", account))).get("items").size());
    }

    @Test
    void leadingUnicodeSpaceDenotesADistinctWriteSchema() {
        long account = adminId(adminName);
        long sql = mysql("shop, \u3000shop");
        var initial = item(sql, List.of("UPDATE"), List.of(), List.of("shop"), false);
        assertEquals(204, replace("ADMIN", account, List.of(initial)).status());
        var expanded = item(sql, List.of("UPDATE"), List.of(), List.of(" shop ", "\u3000shop"), false);
        expanded.remove("datasourceVersion");
        assertBad(account, expanded);
        expanded.put("datasourceVersion", 1);
        assertEquals(204, replace("ADMIN", account, List.of(expanded)).status());
        assertEquals(List.of("shop", "\u3000shop"),
                strings(json(get(path("ADMIN", account))).get("items").get(0).get("writeSchemas")));
    }

    @Test
    void readChangesAndWriteReductionsDoNotRequireFreshDatasourceVersions() {
        long account = adminId(adminName);
        long sql = mysql(null);
        var initial = item(sql, List.of("UPDATE", "DELETE"), List.of(), List.of("app", "kpi"), true);
        assertEquals(204, replace("ADMIN", account, List.of(initial)).status());
        jdbc.sql("UPDATE hub_datasource SET version = version + 1 WHERE id = ?").param(sql).update();

        var reduced = item(sql, List.of("SELECT", "UPDATE"), List.of(), List.of(" KPI "), false);
        reduced.remove("datasourceVersion");
        assertEquals(204, replace("ADMIN", account, List.of(reduced)).status());
        var changed = item(sql, List.of("UPDATE"), List.of(), List.of("KPI"), false);
        assertEquals(409, replace("ADMIN", account, List.of(changed)).status());
        var read = item(sql, List.of("SELECT"), List.of("app"), List.of(), false);
        read.put("datasourceVersion", 1);
        assertEquals(204, replace("ADMIN", account, List.of(read)).status());
        assertEquals(204, replace("ADMIN", account, List.of()).status());
    }

    @Test
    void replaceThenReadBack() {
        long account = adminId(newAdmin(PASSWORD));
        long sql = mysql("app,log");
        long kv = redis();
        long before = version("ADMIN", account);
        Resp r = replace("ADMIN", account, List.of(
                item(sql, List.of("UPDATE", "SELECT", "SHOW"), List.of("log", "app"), List.of("app"), true),
                item(kv, List.of(), List.of(), List.of(), false)));
        assertEquals(204, r.status(), r.body());
        JsonNode got = json(get(path("ADMIN", account)));
        assertEquals(before + 1, got.get("version").asLong());
        assertEquals(2, got.get("items").size(), got.toString());
        Map<Long, JsonNode> byId = new LinkedHashMap<>();
        got.get("items").valueStream().forEach(n -> byId.put(n.get("datasourceId").asLong(), n));
        JsonNode s = byId.get(sql);
        // 语句按读类在前排列，库名排序
        assertEquals(List.of("SELECT", "SHOW", "UPDATE"), strings(s.get("statements")));
        assertEquals(List.of("app", "log"), strings(s.get("readSchemas")));
        assertEquals(List.of("app"), strings(s.get("writeSchemas")));
        assertTrue(s.get("allowUnconditional").asBoolean());
        JsonNode k = byId.get(kv);
        assertEquals(List.of(), strings(k.get("statements")));
        assertFalse(k.get("allowUnconditional").asBoolean());
        // 操作日志记下主体类型和新旧数据源
        List<String> logs = jdbc.sql("SELECT detail FROM hub_admin_log WHERE action = 'PERMISSION_REPLACE' "
                + "AND target_type = 'ADMIN' AND target_id = ?").param(account).query(String.class).list();
        assertEquals(1, logs.size());
        assertTrue(logs.get(0).contains(String.valueOf(sql)), logs.get(0));
        // 整体替换为空：全部删除
        assertEquals(204, replace("ADMIN", account, List.of()).status());
        assertEquals(0, json(get(path("ADMIN", account))).get("items").size());
    }

    @Test
    void validationRejectsBadItems() {
        long account = adminId(newAdmin(PASSWORD));
        long sql = mysql(null);
        long limited = mysql("app,log");
        long kv = redis();
        long dameng = dm();
        // SQL 数据源的语句不能为空，只能取固定的关键字
        assertBad(account, item(sql, List.of(), List.of(), List.of(), false));
        assertBad(account, item(sql, List.of("SELECT", "DROP"), List.of(), List.of(), false));
        // 含写类语句时可改的库不能为空
        assertBad(account, item(sql, List.of("SELECT", "UPDATE"), List.of(), List.of(), false));
        // 可改的库必须在可查的库里
        assertBad(account, item(sql, List.of("SELECT", "UPDATE"), List.of("app"), List.of("log"), false));
        // 可查的库为空时按数据源允许的库算
        assertBad(account, item(limited, List.of("SELECT", "DELETE"), List.of(), List.of("other"), false));
        // 可查的库也必须在数据源允许的库里
        assertBad(account, item(limited, List.of("SELECT"), List.of("other"), List.of(), false));
        // 放行时与 SQL 护栏一致，开尔文符号不等于 ASCII 字母 K。
        assertBad(account, item(mysql("kpi"), List.of("SELECT"), List.of("KPI"), List.of(), false));
        assertBad(account, item(sql, List.of("UPDATE"), List.of("kpi"), List.of("KPI"), false));
        // 没有 UPDATE、DELETE 时不能允许不带 WHERE
        assertBad(account, item(sql, List.of("SELECT", "INSERT"), List.of(), List.of("app"), true));
        assertBad(account, item(sql, List.of("SELECT"), List.of(), List.of(), true));
        // 达梦不支持写
        assertBad(account, item(dameng, List.of("SELECT", "UPDATE"), List.of(), List.of("app"), false));
        // Redis、Nacos 只能设可查的名字前缀
        assertBad(account, item(kv, List.of("SELECT"), List.of(), List.of(), false));
        assertBad(account, item(kv, List.of(), List.of(), List.of("a"), false));
        assertBad(account, item(nacos(), List.of("SELECT"), List.of(), List.of(), false));
        // 数据源不存在、同一个数据源出现两次
        assertBad(account, item(99999999L, List.of("SELECT"), List.of(), List.of(), false));
        Resp dup = replace("ADMIN", account, List.of(item(sql, List.of("SELECT"), List.of(), List.of(), false),
                item(sql, List.of("SELECT"), List.of(), List.of(), false)));
        assertEquals(400, dup.status(), dup.body());
        // 合法的组合：可查的库为空、数据源不限库时，可改的库任意
        assertEquals(204, replace("ADMIN", account,
                List.of(item(sql, List.of("SELECT", "INSERT"), List.of(), List.of("app"), false),
                        item(limited, List.of("SELECT", "DELETE"), List.of(), List.of("log"), false))).status());
        // 缺少 version、主体类型不对、主体不存在
        assertEquals(400, putExact(path("ADMIN", account), Map.of("items", List.of())).status());
        assertEquals(400, putExact(path("NOBODY", account), Map.of("version", 1, "items", List.of())).status());
        assertEquals(404, putExact(path("ADMIN", 99999999L), Map.of("version", 1, "items", List.of())).status());
        assertEquals(404, get(path("TOKEN", 99999999L)).status());
    }

    @Test
    void clickHouseGrantsAreReadOnlyAndCaseSensitive() {
        long account = adminId(newAdmin(PASSWORD));
        long ck = insertDatasource(uniq("pc"), "clickhouse", Env.TEST, Map.of("host", "ck", "username", "user",
                "defaultSchema", "Sales", "allowedSchemas", "Sales,sales"), Map.of());
        assertBad(account, item(ck, List.of("SELECT"), List.of("SALES"), List.of(), false));
        assertBad(account, item(ck, List.of("INSERT"), List.of("Sales"), List.of("Sales"), false));
        var system = item(ck, List.of("SELECT"), List.of(), List.of(), false);
        system.put("readSystemSchemas", true);
        assertBad(account, system);
        var both = item(ck, List.of("SELECT", "EXPLAIN"), List.of("sales", "Sales"), List.of(), false);
        Resp response = replace("ADMIN", account, List.of(both));
        assertEquals(204, response.status(), response.body());
        assertEquals(List.of("Sales", "sales"),
                strings(json(get(path("ADMIN", account))).get("items").get(0).get("readSchemas")));
    }

    @Test
    void systemSchemaSwitch() {
        long account = adminId(newAdmin(PASSWORD));
        long closed = mysql("app");
        long open = insertDatasource(uniq("pm"), "mysql", Env.TEST,
                Map.of("host", "h", "username", "u", "allowedSchemas", "app", "allowSystemSchemas", "true"), Map.of());
        long kv = redis();
        Map<String, Object> onClosed = item(closed, List.of("SELECT"), List.of(), List.of(), false);
        onClosed.put("readSystemSchemas", true);
        // 数据源没开启允许查询系统库
        assertBad(account, onClosed);
        // Redis 只有授权与否
        Map<String, Object> onKv = item(kv, List.of(), List.of(), List.of(), false);
        onKv.put("readSystemSchemas", true);
        assertBad(account, onKv);
        // 系统库不能写进库名单，大小写不同也一样
        assertBad(account, item(open, List.of("SELECT"), List.of("app", "Performance_Schema"), List.of(), false));
        assertBad(account, item(open, List.of("SELECT", "UPDATE"), List.of(), List.of("mysql"), false));
        // 开启后可以勾，不需要写进数据源允许的库，读回带上
        Map<String, Object> onOpen = item(open, List.of("SELECT"), List.of("app"), List.of(), false);
        onOpen.put("readSystemSchemas", true);
        assertEquals(204, replace("ADMIN", account, List.of(onOpen)).status());
        JsonNode got = json(get(path("ADMIN", account))).get("items").get(0);
        assertTrue(got.get("readSystemSchemas").asBoolean(), got.toString());
        // 不传时按不可查
        assertEquals(204, replace("ADMIN", account,
                List.of(item(open, List.of("SELECT"), List.of(), List.of(), false))).status());
        assertFalse(json(get(path("ADMIN", account))).get("items").get(0).get("readSystemSchemas").asBoolean());
    }

    @Test
    void redisKeyPrefixes() {
        long account = adminId(newAdmin(PASSWORD));
        long limited = insertDatasource(uniq("pr"), "redis", Env.TEST,
                Map.of("nodes", "h:6379", "allowedKeyPrefixes", "cache:,order:"), Map.of());
        long open = redis();
        // 前缀要落在数据源允许的前缀里，区分大小写
        assertBad(account, item(limited, List.of(), List.of("user:"), List.of(), false));
        assertBad(account, item(limited, List.of(), List.of("Cache:p:"), List.of(), false));
        assertBad(account, item(limited, List.of(), List.of("cache:p:", "ca"), List.of(), false));
        // 不能设系统库；不带 WHERE 的开关和以前一样忽略
        Map<String, Object> withSystem = item(open, List.of(), List.of("a"), List.of(), false);
        withSystem.put("readSystemSchemas", true);
        assertBad(account, withSystem);
        assertEquals(204, replace("ADMIN", account, List.of(item(open, List.of(), List.of("a"), List.of(), true))).status());
        // 按解码后的字节比较：\x41 就是 A
        long escaped = insertDatasource(uniq("pr"), "redis", Env.TEST,
                Map.of("nodes", "h:6379", "allowedKeyPrefixes", "p\\x41"), Map.of());
        assertEquals(204, replace("ADMIN", account,
                List.of(item(escaped, List.of(), List.of("pA:"), List.of(), false))).status());
        // 合法：比数据源更细的前缀；数据源不限时任意前缀；原样读回，不转小写
        assertEquals(204, replace("ADMIN", account,
                List.of(item(limited, List.of(), List.of("cache:P:", "order:"), List.of(), false),
                        item(open, List.of(), List.of("Any:"), List.of(), false))).status());
        JsonNode items = json(get(path("ADMIN", account))).get("items");
        Map<Long, List<String>> got = new java.util.HashMap<>();
        items.forEach(i -> got.put(i.get("datasourceId").asLong(),
                java.util.stream.StreamSupport.stream(i.get("readSchemas").spliterator(), false)
                        .map(JsonNode::asString).toList()));
        assertEquals(List.of("cache:P:", "order:"), got.get(limited));
        assertEquals(List.of("Any:"), got.get(open));
    }

    @Test
    void storedPrefixesSurviveNarrowedDatasource() {
        long account = adminId(newAdmin(PASSWORD));
        long kv = insertDatasource(uniq("pr"), "redis", Env.TEST,
                Map.of("nodes", "h:6379", "allowedKeyPrefixes", "cache:"), Map.of());
        assertEquals(204, replace("ADMIN", account,
                List.of(item(kv, List.of(), List.of("cache:user:"), List.of(), false))).status());
        // 管理员把数据源收窄到 cache:product:，已存的 cache:user: 落在范围外
        var def = datasources.findById(kv).orElseThrow();
        assertTrue(datasources.update(new com.mcphub.core.DatasourceDef(def.id(), def.code(), def.name(), def.type(),
                def.env(), def.remark(), Map.of("nodes", "h:6379", "allowedKeyPrefixes", "cache:product:"),
                def.secrets(), def.guard(), def.enabled(), false, def.version())));
        // 原样保留可以保存（改别的数据源权限时不被它挡住），新填的范围外前缀仍然拒绝
        long sql = mysql(null);
        assertEquals(204, replace("ADMIN", account,
                List.of(item(kv, List.of(), List.of("cache:user:"), List.of(), false),
                        item(sql, List.of("SELECT"), List.of(), List.of(), false))).status());
        assertBad(account, item(kv, List.of(), List.of("cache:user:", "cache:order:"), List.of(), false));
    }

    @Test
    void kafkaTopicGrantsAndPrometheusReadAccess() {
        long account = adminId(newAdmin(PASSWORD));
        long kafka = insertDatasource(uniq("bus"), "kafka", Env.TEST,
                Map.of("bootstrapServers", "broker:9092", "allowedTopicPrefixes", "pay.,trade."), Map.of());
        long metrics = insertDatasource(uniq("mon"), "prometheus", Env.TEST,
                Map.of("baseUrl", "http://prom:9090"), Map.of());
        for (String invalid : List.of("PAY.", "pay", "pay.*", "__internal", "pay.x/y")) {
            assertBad(account, item(kafka, List.of(), List.of(invalid), List.of(), false));
        }
        assertBad(account, item(kafka, List.of("SELECT"), List.of(), List.of(), false));
        assertBad(account, item(metrics, List.of(), List.of("job"), List.of(), false));
        assertBad(account, item(metrics, List.of("UPDATE"), List.of(), List.of(), false));
        assertEquals(204, replace("ADMIN", account, List.of(
                item(kafka, List.of(), List.of("pay.order."), List.of(), false),
                item(metrics, List.of(), List.of(), List.of(), false))).status());
        var items = json(get(path("ADMIN", account))).get("items");
        assertEquals(2, items.size());
        assertTrue(items.toString().contains("pay.order."));
    }

    @Test
    void xxlJobPermissionsNarrowAppNamesWithoutAllowingSql() {
        long account = adminId(newAdmin(PASSWORD));
        long scheduler = insertDatasource(uniq("jobs"), "xxljob", Env.TEST, Map.of("host", "job-db",
                "username", "readonly", "allowedAppNamePrefixes", "pay_,orders-"), Map.of("password", "fixture"));
        for (String value : List.of("pay", "pay_%", "pay_*", "PAY_", "email", "pay_".repeat(17))) {
            assertBad(account, item(scheduler, List.of(), List.of(value), List.of(), false));
        }
        assertBad(account, item(scheduler, List.of("SELECT"), List.of(), List.of(), false));
        assertBad(account, item(scheduler, List.of(), List.of(), List.of("pay_"), false));
        assertEquals(204, replace("ADMIN", account, List.of(item(scheduler, List.of(), List.of("pay_task"), List.of(), false))).status());
        var stored = json(get(path("ADMIN", account))).get("items").get(0);
        assertEquals("pay_task", stored.get("readSchemas").get(0).asString());
    }

    @Test
    void traceBackendsAcceptOnlyIndependentReadGrants() {
        long account = adminId(newAdmin(PASSWORD));
        for (String type : List.of("tempo", "skywalking")) {
            long id = insertDatasource(uniq("trace"), type, Env.TEST, Map.of("baseUrl", "http://trace"), Map.of());
            assertBad(account, item(id, List.of("UPDATE"), List.of(), List.of("orders"), false));
            assertBad(account, item(id, List.of(), List.of("billing"), List.of(), false));
            assertEquals(204, replace("ADMIN", account, List.of(item(id, List.of(), List.of(), List.of(), false))).status());
            var items = json(get(path("ADMIN", account))).get("items");
            assertEquals(1, items.size());
            assertEquals(id, items.get(0).get("datasourceId").asLong());
        }
    }

    @Test
    void rocketMQHasItsOwnTopicSyntaxAndDoesNotGrantWrites() {
        long account = adminId(newAdmin(PASSWORD));
        long mq = insertDatasource(uniq("rmq"), "rocketmq", Env.TEST,
                Map.of("namesrvAddr", "ns:9876", "allowedTopicPrefixes", "pay_,trade_"), Map.of());
        for (String invalid : List.of("PAY_", "pay", "pay_*", "pay_x.y", "pay_" + "x".repeat(124), "pay_%DLQ%")) {
            assertBad(account, item(mq, List.of(), List.of(invalid), List.of(), false));
        }
        assertBad(account, item(mq, List.of("SELECT"), List.of(), List.of(), false));
        assertBad(account, item(mq, List.of(), List.of(), List.of("pay_"), false));
        assertEquals(204, replace("ADMIN", account, List.of(
                item(mq, List.of(), List.of("pay_order_"), List.of(), false))).status());
        assertTrue(json(get(path("ADMIN", account))).get("items").toString().contains("pay_order_"));
    }

    @Test
    void nacosDataIdPrefixes() {
        long account = adminId(newAdmin(PASSWORD));
        long conf = nacos();
        // 数据源没有前缀范围，任意前缀都可以，原样读回
        assertEquals(204, replace("ADMIN", account,
                List.of(item(conf, List.of(), List.of("order-", "Pay-"), List.of(), false))).status());
        JsonNode got = json(get(path("ADMIN", account))).get("items").get(0).get("readSchemas");
        assertEquals("[\"Pay-\",\"order-\"]", got.toString());
        // 提示按 dataId 前缀称呼
        Resp r = replace("ADMIN", account, List.of(item(conf, List.of(), List.of("a,b"), List.of(), false)));
        assertEquals(400, r.status(), r.body());
        assertTrue(r.body().contains("dataId 前缀"), r.body());
        // 只能用 Nacos dataId 允许的字符，* % 空格等永远匹配不上
        for (String bad : List.of("order-*", "order%", "order a", "订单")) {
            Resp rb = replace("ADMIN", account, List.of(item(conf, List.of(), List.of(bad), List.of(), false)));
            assertEquals(400, rb.status(), bad + " -> " + rb.body());
        }
        assertEquals(204, replace("ADMIN", account,
                List.of(item(conf, List.of(), List.of("app.order_v2:prod-"), List.of(), false))).status());
    }

    private long nacos() {
        return insertDatasource(uniq("pn"), "nacos", Env.TEST, Map.of("serverAddr", "http://h:8848"), Map.of());
    }

    private void assertBad(long account, Map<String, Object> item) {
        Resp r = replace("ADMIN", account, List.of(item));
        assertEquals(400, r.status(), item + " -> " + r.body());
        assertEquals("BAD_REQUEST", json(r).get("error").asString(), r.body());
    }

    @Test
    void versionConflict() {
        long account = adminId(newAdmin(PASSWORD));
        long sql = mysql(null);
        long v = version("ADMIN", account);
        List<Map<String, Object>> items = List.of(item(sql, List.of("SELECT"), List.of(), List.of(), false));
        assertEquals(204, putExact(path("ADMIN", account), Map.of("version", v, "items", items)).status());
        Resp stale = putExact(path("ADMIN", account), Map.of("version", v, "items", List.of()));
        assertEquals(409, stale.status(), stale.body());
        assertEquals("VERSION_CONFLICT", json(stale).get("code").asString());
        // 冲突时权限不变
        assertEquals(1, json(get(path("ADMIN", account))).get("items").size());
    }

    @Test
    void linkedTokenCannotHaveOwnPermissions() {
        long account = adminId(newAdmin(PASSWORD));
        long sql = mysql(null);
        long token = json(post("/tokens", Map.of("userName", uniq("u")))).get("token").get("id").asLong();
        // 独立令牌可以配
        assertEquals(204, replace("TOKEN", token, List.of(item(sql, List.of("SELECT"), List.of(), List.of(), false)))
                .status());
        assertEquals(1, count("SELECT COUNT(*) FROM hub_admin_log WHERE action = 'PERMISSION_REPLACE' "
                + "AND target_type = 'TOKEN' AND target_id = ?", token));
        assertEquals(204, put("/tokens/" + token + "/admin", Map.of("adminId", account)).status());
        // 关联后令牌自己的权限被清掉，再配返回 409
        assertEquals(0, json(get(path("TOKEN", token))).get("items").size());
        Resp r = replace("TOKEN", token, List.of(item(sql, List.of("SELECT"), List.of(), List.of(), false)));
        assertEquals(409, r.status(), r.body());
        assertEquals("令牌已关联账号，请到账号上配置权限", json(r).get("message").asString());
    }

    @Test
    void linkTokenToAccount() {
        String name = newAdmin(PASSWORD);
        long account = adminId(name);
        long token = json(post("/tokens", Map.of("userName", uniq("u")))).get("token").get("id").asLong();
        assertEquals(404, put("/tokens/99999999/admin", Map.of("adminId", account)).status());
        assertEquals(400, put("/tokens/" + token + "/admin", Map.of("adminId", 99999999)).status());
        long pending = adminId(newAdmin(PASSWORD));
        jdbc.sql("UPDATE hub_admin SET status = 'DISABLED' WHERE id = ?").param(pending).update();
        assertEquals(400, put("/tokens/" + token + "/admin", Map.of("adminId", pending)).status());

        assertEquals(204, put("/tokens/" + token + "/admin", Map.of("adminId", account)).status());
        JsonNode row = tokenRow(token);
        assertEquals(account, row.get("adminId").asLong(), row.toString());
        assertEquals(name, row.get("adminName").asString(), row.toString());
        // 取消关联
        Map<String, Object> unlink = new LinkedHashMap<>();
        unlink.put("adminId", null);
        assertEquals(204, put("/tokens/" + token + "/admin", unlink).status());
        row = tokenRow(token);
        assertTrue(row.get("adminId").isNull(), row.toString());
        assertTrue(row.get("adminName").isNull(), row.toString());
        List<String> actions = jdbc.sql("SELECT action FROM hub_admin_log WHERE target_type = 'TOKEN' AND target_id = ? "
                + "ORDER BY id").param(token).query(String.class).list();
        assertEquals(List.of("TOKEN_CREATE", "TOKEN_LINK_ADMIN", "TOKEN_LINK_ADMIN"), actions);
        // 管理员发令牌时可以直接关联账号
        JsonNode created = json(post("/tokens", Map.of("userName", uniq("u"), "adminId", account)));
        assertEquals(account, created.get("token").get("adminId").asLong(), created.toString());
        assertEquals(400, post("/tokens", Map.of("userName", uniq("u"), "adminId", 99999999)).status());
    }

    @Test
    void unchangedLinkIsNoOp() {
        long account = adminId(newAdmin(PASSWORD));
        long sql = mysql(null);
        long standalone = json(post("/tokens", Map.of("userName", uniq("u")))).get("token").get("id").asLong();
        assertEquals(204, replace("TOKEN", standalone,
                List.of(item(sql, List.of("SELECT"), List.of(), List.of(), false))).status());
        long version = version("TOKEN", standalone);
        // 独立令牌再提交取消关联：权限仍在，版本号不变，不记日志
        Map<String, Object> unlink = new LinkedHashMap<>();
        unlink.put("adminId", null);
        assertEquals(204, put("/tokens/" + standalone + "/admin", unlink).status());
        assertEquals(1, json(get(path("TOKEN", standalone))).get("items").size());
        assertEquals(version, version("TOKEN", standalone));
        assertEquals(0, count("SELECT COUNT(*) FROM hub_admin_log WHERE action = 'TOKEN_LINK_ADMIN' AND target_id = ?",
                standalone));
        // 关联到当前同一个账号：同样不改库、不记日志
        long linked = json(post("/tokens", Map.of("userName", uniq("u"), "adminId", account))).get("token").get("id")
                .asLong();
        long linkedVersion = version("TOKEN", linked);
        assertEquals(204, put("/tokens/" + linked + "/admin", Map.of("adminId", account)).status());
        assertEquals(linkedVersion, version("TOKEN", linked));
        assertEquals(account, tokenRow(linked).get("adminId").asLong());
        assertEquals(0, count("SELECT COUNT(*) FROM hub_admin_log WHERE action = 'TOKEN_LINK_ADMIN' AND target_id = ?",
                linked));
    }

    private JsonNode tokenRow(long id) {
        return json(get("/tokens")).valueStream().filter(n -> n.get("id").asLong() == id).findFirst().orElseThrow();
    }

    @Test
    void myPermissionsAreReadable() {
        long me = adminId(adminName);
        long sql = mysql(null);
        assertEquals(204, replace("ADMIN", me, List.of(item(sql, List.of("SELECT"), List.of("app"), List.of(), false)))
                .status());
        JsonNode mine = json(get("/me/permissions"));
        assertEquals(1, mine.get("items").size(), mine.toString());
        assertEquals(sql, mine.get("items").get(0).get("datasourceId").asLong());
        assertTrue(mine.has("version"), mine.toString());
    }

    @Test
    void schemaCandidatesDoNotConnectWithAnUnreadableCredential() {
        var config = Map.of("host", MYSQL.getHost(), "port", String.valueOf(MYSQL.getMappedPort(3306)),
                "username", "root");
        long id = insertDatasource(uniq("ps"), "mysql", Env.TEST, config, Map.of("password", MYSQL.getPassword()));
        String path = "/datasources/" + id;
        // 启用时可能还保留上次加载的旧句柄，停用时会走临时连接。两条路径都应先报告凭据损坏。
        assertEquals(204, post(path + "/enable?version=1", null).status());
        jdbc.sql("UPDATE hub_datasource SET secret_config='broken' WHERE id=?").param(id).update();
        try {
            Resp enabled = get(path + "/schemas");
            assertEquals(400, enabled.status());
            assertEquals("该数据源的密码需要重新填写", json(enabled).get("message").asString());
            assertEquals(204, post(path + "/disable?version=2", null).status());
            Resp disabled = get(path + "/schemas");
            assertEquals(400, disabled.status());
            assertEquals("该数据源的密码需要重新填写", json(disabled).get("message").asString());
        } finally {
            jdbc.sql("DELETE FROM hub_datasource WHERE id=?").param(id).update();
        }
    }

    @Test
    void schemaCandidatesExcludeSystemSchemas() throws Exception {
        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE IF NOT EXISTS pm_candidate");
        }
        Map<String, String> config = new LinkedHashMap<>();
        config.put("host", MYSQL.getHost());
        config.put("port", String.valueOf(MYSQL.getMappedPort(3306)));
        config.put("username", "root");
        long id = insertDatasource(uniq("ps"), "mysql", Env.TEST, config, Map.of("password", MYSQL.getPassword()));
        Resp r = get("/datasources/" + id + "/schemas");
        assertEquals(200, r.status(), r.body());
        List<String> names = strings(json(r));
        assertTrue(names.contains("pm_candidate"), names.toString());
        for (String system : List.of("mysql", "information_schema", "performance_schema", "sys")) {
            assertFalse(names.contains(system), names.toString());
        }
        // 停用的数据源也能读
        assertEquals(204, post("/datasources/" + id + "/disable?version=1", null).status());
        assertTrue(strings(json(get("/datasources/" + id + "/schemas"))).contains("pm_candidate"));
        assertEquals(404, get("/datasources/99999999/schemas").status());
        assertEquals(400, get("/datasources/" + redis() + "/schemas").status());
    }

    private long count(String sql, Object... args) {
        return jdbc.sql(sql).params(args).query(Long.class).single();
    }

    private static List<String> strings(JsonNode array) {
        return array.valueStream().map(JsonNode::asString).toList();
    }
}
