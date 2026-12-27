package com.mcphub.server.mcp;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mcphub.core.Caller;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.server.runtime.DatasourceRuntime;
import com.mcphub.server.store.AuditQuery;
import com.mcphub.server.store.AuditRepository;
import com.mcphub.server.store.AuditView;
import com.mcphub.server.store.DatasourceRepository;
import com.mcphub.server.store.PermissionRepository;
import com.mcphub.server.support.FakeConnectorConfig;
import com.mcphub.server.support.MySqlTestBase;
import com.mcphub.server.support.ReadGrants;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

class ToolDispatcherIT extends MySqlTestBase {

    // 令牌 A 授权 mysql-pre、mysql-prod、redis-y；令牌 B 只授权不可达的 mysql-down
    private static final long TOKEN_A = 60_001;
    private static final long TOKEN_B = 60_002;
    // 令牌 C 授权 mysql-pre 和两个假连接器数据源，用来看公开字段
    private static final long TOKEN_C = 60_003;
    private static final String FAKE_URL = "fake://fake-host-zz";
    private static final String RO_USER = "hub_ro";
    private static final String RO_PASSWORD = "ro-Secret-9x";
    private static final String REDIS_HOST = "10.255.255.1";
    private static final String REDIS_PORT = "6390";
    private static final String REDIS_USER = "redis_acl_y";
    private static final String REDIS_PASSWORD = "redis-Secret-y";
    private static final String DOWN_USER = "down_user_zz";
    private static final String DOWN_PASSWORD = "down-Secret-z";
    private static final Pattern REQUEST_ID = Pattern.compile("（请求编号 ([0-9a-f-]{36})）$");

    private static boolean prepared;
    private static int downPort;

    @Autowired
    ToolDispatcher dispatcher;

    @Autowired
    DatasourceRuntime runtime;

    @Autowired
    DatasourceRepository datasources;

    @Autowired
    PermissionRepository permissions;

    @Autowired
    AuditRepository audit;

    @Autowired
    JsonMapper json;

    @BeforeEach
    void prepare() throws Exception {
        // 共用容器和上下文，只建一次数据
        if (prepared) {
            return;
        }
        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE IF NOT EXISTS app");
            s.execute("CREATE TABLE IF NOT EXISTS app.t (id int PRIMARY KEY, name varchar(32))");
            s.execute("INSERT IGNORE INTO app.t VALUES (1, 'a'), (2, 'b')");
            s.execute("CREATE USER IF NOT EXISTS '" + RO_USER + "'@'%' IDENTIFIED BY '" + RO_PASSWORD + "'");
            s.execute("GRANT SELECT ON app.* TO '" + RO_USER + "'@'%'");
        }
        try (ServerSocket socket = new ServerSocket(0)) {
            downPort = socket.getLocalPort();
        }
        long pre = insert("mysql-pre", "mysql", Env.PRE, mysqlConfig(), Map.of("password", RO_PASSWORD));
        long prod = insert("mysql-prod", "mysql", Env.PROD, mysqlConfig(), Map.of("password", RO_PASSWORD));
        insert("redis-x", "redis", Env.TEST, redisConfig(), Map.of("password", REDIS_PASSWORD));
        long redisY = insert("redis-y", "redis", Env.TEST, redisConfig(), Map.of("password", REDIS_PASSWORD));
        long down = insert("mysql-down", "mysql", Env.TEST,
                Map.of("host", "127.0.0.1", "port", String.valueOf(downPort), "username", DOWN_USER),
                Map.of("password", DOWN_PASSWORD));
        long fakeZ = insert("fake-z", FakeConnectorConfig.TYPE, Env.TEST,
                Map.of("url", FAKE_URL, "region", "cn-east", "zones", " a, b ,", "note", "fake-note-zz"),
                Map.of("password", "fake-Secret-z"));
        long fakeW = insert("fake-w", FakeConnectorConfig.TYPE, Env.TEST, Map.of("url", FAKE_URL), Map.of());
        ReadGrants.replace(permissions, TOKEN_A, Set.of(pre, prod, redisY));
        ReadGrants.replace(permissions, TOKEN_B, Set.of(down));
        ReadGrants.replace(permissions, TOKEN_C, Set.of(pre, fakeZ, fakeW));
        runtime.refreshNow();
        prepared = true;
    }

    private long insert(String code, String type, Env env, Map<String, String> config, Map<String, String> secrets) {
        return datasources.insert(new DatasourceDef(0, code, code + " 名称", type, env, code + " 备注", config, secrets,
                GuardOverrides.none(), true, false, 0));
    }

    private static Map<String, String> mysqlConfig() {
        return Map.of("host", MYSQL.getHost(), "port", String.valueOf(MYSQL.getMappedPort(3306)),
                "defaultSchema", "app", "allowedSchemas", "app", "username", RO_USER);
    }

    private static Map<String, String> redisConfig() {
        return Map.of("nodes", REDIS_HOST + ":" + REDIS_PORT, "username", REDIS_USER);
    }

    private static Caller callerA() {
        return new Caller(TOKEN_A, "u-" + UUID.randomUUID());
    }

    private DispatchOutcome call(Caller caller, String tool, Map<String, Object> args) {
        return dispatcher.dispatch(tool, args, caller, "10.0.0.8");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> content(DispatchOutcome o) {
        return (Map<String, Object>) o.content();
    }

    private static String error(DispatchOutcome o) {
        assertTrue(o.error());
        return (String) content(o).get("error");
    }

    // 等异步审计落库，返回该使用者唯一的一条记录
    private AuditView auditOf(Caller caller) {
        var q = new AuditQuery(null, null, null, caller.userName(), null, null, null, 1, 10);
        await().atMost(Duration.ofSeconds(10)).until(() -> audit.search(q).total() >= 1);
        List<AuditView> rows = audit.search(q).items();
        assertEquals(1, rows.size());
        return rows.getFirst();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(DispatchOutcome o) {
        assertFalse(o.error());
        return (List<Map<String, Object>>) content(o).get("result");
    }

    private static Set<String> codes(DispatchOutcome o) {
        return items(o).stream().map(m -> (String) m.get("code")).collect(Collectors.toSet());
    }

    @Test
    void listDatasourcesShowsOnlyGranted() {
        Caller a = callerA();
        DispatchOutcome o = call(a, "list_datasources", Map.of());
        assertEquals(Set.of("mysql-pre", "mysql-prod", "redis-y"), codes(o));
        // MySQL 带上声明为公开的默认库和允许访问的库，以及调用方的有效权限；Redis 没有公开字段，只带可查的 key 前缀
        Set<String> base = Set.of("code", "name", "type", "env", "toolGroup", "remark");
        Set<String> mysqlKeys = new HashSet<>(base);
        mysqlKeys.addAll(Set.of("defaultSchema", "allowedSchemas", "permission"));
        Set<String> redisKeys = new HashSet<>(base);
        redisKeys.add("permission");
        for (Map<String, Object> item : items(o)) {
            assertEquals(item.get("type").equals("mysql") ? mysqlKeys : redisKeys, item.keySet());
        }
        Map<String, Object> kv = items(o).stream().filter(m -> m.get("code").equals("redis-y")).findFirst().orElseThrow();
        assertEquals(Map.of("readKeyPrefixes", List.of()), kv.get("permission"));
        Map<String, Object> pre = items(o).stream().filter(m -> m.get("code").equals("mysql-pre")).findFirst().orElseThrow();
        assertEquals("mysql", pre.get("type"));
        assertEquals("pre", pre.get("env"));
        assertEquals("sql", pre.get("toolGroup"));
        assertEquals("mysql-pre 名称", pre.get("name"));
        assertEquals("mysql-pre 备注", pre.get("remark"));
        assertEquals("app", pre.get("defaultSchema"));
        assertEquals(List.of("app"), pre.get("allowedSchemas"));
        // 只读授权、不限可查的库：可查的库回退为数据源允许的库
        assertEquals(Map.of("statements", List.of("SELECT", "SHOW", "DESCRIBE", "EXPLAIN"), "readSchemas",
                List.of("app"), "writeSchemas", List.of(), "allowUnconditional", false, "readSystemSchemas", false),
                pre.get("permission"));
        String text = json.writeValueAsString(o.content());
        for (String secret : List.of(MYSQL.getHost(), String.valueOf(MYSQL.getMappedPort(3306)), RO_USER, RO_PASSWORD,
                REDIS_HOST, REDIS_PORT, REDIS_USER, REDIS_PASSWORD)) {
            assertFalse(text.contains(secret), secret);
        }
        AuditView row = auditOf(a);
        assertEquals("list_datasources", row.tool());
        assertEquals("SUCCESS", row.outcome());
        assertEquals(3, row.rowCount());
    }

    @Test
    void listDatasourcesReturnsExposedFieldsOnly() {
        DispatchOutcome o = call(new Caller(TOKEN_C, "u-" + UUID.randomUUID()), "list_datasources", Map.of());
        assertEquals(Set.of("mysql-pre", "fake-z", "fake-w"), codes(o));
        Map<String, Map<String, Object>> byCode = new HashMap<>();
        items(o).forEach(m -> byCode.put((String) m.get("code"), m));
        // MySQL：只返回公开的默认库和允许访问的库（拆成数组），没有提示
        Map<String, Object> pre = byCode.get("mysql-pre");
        assertEquals("app", pre.get("defaultSchema"));
        assertEquals(List.of("app"), pre.get("allowedSchemas"));
        assertFalse(pre.containsKey("host"));
        assertFalse(pre.containsKey("port"));
        assertFalse(pre.containsKey("username"));
        assertFalse(pre.containsKey("notice"));
        // 假连接器：公开字段原样返回，LIST 拆成去空白的数组，带上连接器提示
        Map<String, Object> fake = byCode.get("fake-z");
        assertEquals(Set.of("code", "name", "type", "env", "toolGroup", "remark", "region", "zones", "notice"),
                fake.keySet());
        assertEquals("fake", fake.get("toolGroup"));
        assertEquals("cn-east", fake.get("region"));
        assertEquals(List.of("a", "b"), fake.get("zones"));
        assertEquals(FakeConnectorConfig.NOTICE, fake.get("notice"));
        // 未设置的公开字段为 null
        Map<String, Object> bare = byCode.get("fake-w");
        assertTrue(bare.containsKey("region"));
        assertNull(bare.get("region"));
        assertNull(bare.get("zones"));
        // 连接地址、普通字段和密文都不返回
        String text = json.writeValueAsString(o.content());
        for (String hidden : List.of(FAKE_URL, "fake-note-zz", "fake-Secret-z", MYSQL.getHost(), RO_USER)) {
            assertFalse(text.contains(hidden), hidden);
        }
    }

    @Test
    void listDatasourcesFilters() {
        assertEquals(Set.of("mysql-prod"), codes(call(callerA(), "list_datasources", Map.of("env", "prod"))));
        assertEquals(Set.of("redis-y"), codes(call(callerA(), "list_datasources", Map.of("type", "redis"))));
    }

    @Test
    void querySucceedsAndAudited() {
        Caller a = callerA();
        String sql = "SELECT id, name FROM t ORDER BY id";
        DispatchOutcome o = call(a, "sql_query", Map.of("datasource", "mysql-pre", "sql", sql));
        assertFalse(o.error(), String.valueOf(o.content()));
        assertEquals(2, content(o).get("rowCount"));
        assertFalse(content(o).containsKey("warnings"));
        AuditView row = auditOf(a);
        assertEquals("SUCCESS", row.outcome());
        assertEquals(a.userName(), row.userName());
        assertEquals(TOKEN_A, row.tokenId());
        assertEquals("sql_query", row.tool());
        assertEquals("mysql-pre", row.datasourceCode());
        assertEquals("pre", row.env());
        assertEquals(sql, row.statement());
        assertEquals(2, row.rowCount());
        assertEquals("10.0.0.8", row.clientIp());
    }

    @Test
    void notGrantedIsDenied() {
        Caller a = callerA();
        DispatchOutcome o = call(a, "redis_command", Map.of("datasource", "redis-x", "command", "GET", "args", List.of("k")));
        assertEquals("数据源 redis-x 不存在、已停用或无权访问", error(o));
        AuditView row = auditOf(a);
        assertEquals("DENIED", row.outcome());
        assertEquals("redis-x", row.datasourceCode());
        assertEquals("GET k", row.statement());
    }

    @Test
    void notGrantedWithWrongToolGroupRevealsNothing() {
        Caller a = callerA();
        String message = error(call(a, "sql_query", Map.of("datasource", "redis-x", "sql", "SELECT 1")));
        assertEquals("数据源 redis-x 不存在、已停用或无权访问", message);
        assertFalse(message.replace("redis-x", "").contains("redis"), message);
        AuditView row = auditOf(a);
        assertEquals("DENIED", row.outcome());
        assertEquals("redis-x", row.datasourceCode());
    }

    @Test
    void unknownDatasource() {
        Caller a = callerA();
        assertEquals("数据源 nope 不存在、已停用或无权访问",
                error(call(a, "sql_query", Map.of("datasource", "nope", "sql", "SELECT 1"))));
        assertEquals("ERROR", auditOf(a).outcome());
    }

    @Test
    void c6DeniedAndMissingLookTheSame() {
        // 未授权与不存在返回同一句话（只差编码本身），调用方无法据此枚举数据源编码；审计仍分别记 DENIED 和 ERROR
        Caller a = callerA();
        Caller b = callerA();
        String denied = error(call(a, "sql_query", Map.of("datasource", "redis-x", "sql", "SELECT 1")));
        String missing = error(call(b, "sql_query", Map.of("datasource", "no-such-ds", "sql", "SELECT 1")));
        assertEquals(denied.replace("redis-x", "?"), missing.replace("no-such-ds", "?"));
        assertEquals("DENIED", auditOf(a).outcome());
        assertEquals("ERROR", auditOf(b).outcome());
    }

    @Test
    void wrongToolGroup() {
        assertEquals("数据源 redis-y 是 redis 类型，请使用 redis_* 工具",
                error(call(callerA(), "sql_query", Map.of("datasource", "redis-y", "sql", "SELECT 1"))));
    }

    @Test
    void unknownToolIsRejected() {
        assertEquals("未知工具 nope_tool", error(call(callerA(), "nope_tool", Map.of())));
    }

    @Test
    void guardRejectionAudited() {
        Caller a = callerA();
        DispatchOutcome o = call(a, "sql_query", Map.of("datasource", "mysql-pre", "sql", "DELETE FROM t"));
        assertTrue(o.error());
        assertEquals("STATEMENT_TYPE", content(o).get("rule"));
        AuditView row = auditOf(a);
        assertEquals("REJECTED", row.outcome());
        assertEquals("STATEMENT_TYPE", row.rule());
        assertEquals("DELETE FROM t", row.statement());
    }

    @Test
    void missingArgsAreClear() {
        assertEquals("缺少参数 datasource", error(call(callerA(), "sql_query", Map.of("sql", "SELECT 1"))));
        assertEquals("缺少参数 sql", error(call(callerA(), "sql_query", Map.of("datasource", "mysql-pre", "sql", ""))));
        assertEquals("参数 args 必须是数组", error(call(callerA(), "redis_command",
                Map.of("datasource", "redis-y", "command", "GET", "args", "k"))));
    }

    @Test
    void connectionFailureSanitized() {
        Caller b = new Caller(TOKEN_B, "u-" + UUID.randomUUID());
        Logger dispatcherLog = (Logger) LoggerFactory.getLogger(ToolDispatcher.class);
        Logger hikariLog = (Logger) LoggerFactory.getLogger("com.zaxxer.hikari");
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        // 预期内的错误日志只收集、不打印，保持测试输出干净
        dispatcherLog.addAppender(captured);
        dispatcherLog.setAdditive(false);
        hikariLog.setLevel(Level.OFF);
        String message;
        try {
            message = error(call(b, "sql_query", Map.of("datasource", "mysql-down", "sql", "SELECT 1")));
        } finally {
            dispatcherLog.detachAppender(captured);
            dispatcherLog.setAdditive(true);
            hikariLog.setLevel(null);
        }
        assertTrue(message.startsWith("数据源连接或执行失败，请联系管理员查看服务端日志"), message);
        Matcher m = REQUEST_ID.matcher(message);
        assertTrue(m.find(), message);
        for (String secret : List.of("127.0.0.1", String.valueOf(downPort), DOWN_USER, DOWN_PASSWORD)) {
            assertFalse(message.contains(secret), secret);
        }
        assertEquals(1, captured.list.size());
        ILoggingEvent event = captured.list.getFirst();
        assertEquals(Level.ERROR, event.getLevel());
        assertTrue(event.getFormattedMessage().contains(m.group(1)));
        AuditView row = auditOf(b);
        assertEquals("ERROR", row.outcome());
        assertEquals(message, row.errorMessage());
    }

    @Test
    void auditStatementTruncated() {
        Caller a = callerA();
        String sql = "SELECT '" + "a".repeat(8986) + "' AS v";
        assertEquals(9000, sql.length());
        call(a, "sql_query", Map.of("datasource", "mysql-pre", "sql", sql));
        assertEquals(8000, auditOf(a).statement().length());
    }
}
