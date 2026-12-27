package com.mcphub.server.mcp;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.server.runtime.DatasourceRuntime;
import com.mcphub.server.store.AdminRepository;
import com.mcphub.server.store.AuditQuery;
import com.mcphub.server.store.AuditRepository;
import com.mcphub.server.store.AuditView;
import com.mcphub.server.store.DatasourceRepository;
import com.mcphub.server.store.PermissionRepository;
import com.mcphub.server.store.PermissionRow;
import com.mcphub.server.store.SubjectType;
import com.mcphub.server.store.TokenRepository;
import com.mcphub.server.support.MySqlTestBase;
import com.mcphub.server.token.IssuedToken;
import com.mcphub.server.token.TokenService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 按人分配的数据权限经 /mcp 端到端生效：写工具、只读的人发写语句、数据源列表里的权限、审计里的写操作信息、未授权与不存在等价。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "hub.master-key=" + MySqlTestBase.TEST_MASTER_KEY,
        "spring.ai.mcp.server.modern.request-state-secret=" + McpEndpointIT.STATE_SECRET,
        "spring.main.banner-mode=off"
})
class McpPermissionIT extends MySqlTestBase {

    private static final String DATASOURCE = "perm-it-mysql";
    // 被管理库：可查可改的库和只能查的另一个库；平台库是容器默认的 test 库，不拿来当被管理库
    private static final String APP = "perm_app";
    private static final String OTHER = "perm_other";
    private static final String RW_USER = "perm_rw";
    private static final String RW_PASSWORD = "perm-rw-Secret-1";
    private static final String PROTOCOL = "2026-07-28";
    private static final String UNAVAILABLE = "数据源 %s 不存在、已停用或无权访问";

    private static long datasourceId;

    @LocalServerPort
    int port;

    @Autowired
    DatasourceRepository datasources;

    @Autowired
    DatasourceRuntime runtime;

    @Autowired
    TokenService tokenService;

    @Autowired
    TokenRepository tokens;

    @Autowired
    PermissionRepository permissions;

    @Autowired
    AdminRepository admins;

    @Autowired
    AuditRepository audit;

    @Autowired
    JsonMapper json;

    private RestClient http;
    private final List<Long> tokenIds = new ArrayList<>();
    private final List<Long> adminIds = new ArrayList<>();

    @BeforeEach
    void prepare() throws Exception {
        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE IF NOT EXISTS " + APP);
            s.execute("CREATE DATABASE IF NOT EXISTS " + OTHER);
            s.execute("CREATE TABLE IF NOT EXISTS " + APP + ".t (id int PRIMARY KEY, name varchar(32))");
            s.execute("CREATE TABLE IF NOT EXISTS " + OTHER + ".o (id int PRIMARY KEY)");
            // 每个用例从相同的数据开始
            s.execute("REPLACE INTO " + APP + ".t VALUES (1, 'a'), (2, 'b')");
            s.execute("CREATE USER IF NOT EXISTS '" + RW_USER + "'@'%' IDENTIFIED BY '" + RW_PASSWORD + "'");
            s.execute("GRANT SELECT, UPDATE ON " + APP + ".* TO '" + RW_USER + "'@'%'");
            s.execute("GRANT SELECT ON " + OTHER + ".* TO '" + RW_USER + "'@'%'");
        }
        // 数据源只建一次，同一个上下文里的用例共用
        if (datasourceId == 0) {
            Map<String, String> config = Map.of("host", MYSQL.getHost(),
                    "port", String.valueOf(MYSQL.getMappedPort(3306)), "defaultSchema", APP,
                    "allowedSchemas", APP + "," + OTHER, "username", RW_USER);
            datasourceId = datasources.insert(new DatasourceDef(0, DATASOURCE, "权限端到端测试库", "mysql", Env.PRE, null,
                    config, Map.of("password", RW_PASSWORD), GuardOverrides.none(), true, false, 0));
        }
        runtime.refreshNow();
        // 4xx/5xx 不抛异常，由用例断言
        http = RestClient.builder().baseUrl("http://localhost:" + port)
                .defaultStatusHandler(status -> true, (request, response) -> {
                })
                .build();
    }

    @AfterEach
    void cleanUp() {
        // 共用一个库，只删本测试建的令牌、账号和它们的权限行
        tokenIds.forEach(id -> {
            permissions.deleteAll(SubjectType.TOKEN, id);
            jdbc.sql("DELETE FROM hub_token WHERE id = ?").param(id).update();
        });
        adminIds.forEach(id -> {
            permissions.deleteAll(SubjectType.ADMIN, id);
            jdbc.sql("DELETE FROM hub_admin WHERE id = ?").param(id).update();
        });
    }

    // 账号 A：测试库上可查、可改 perm_app，令牌关联到它
    private long writerAccount() {
        long id = admins.insert("pa" + UUID.randomUUID().toString().substring(0, 8), "hash");
        adminIds.add(id);
        permissions.replaceAll(SubjectType.ADMIN, id, List.of(new PermissionRow(SubjectType.ADMIN, id, datasourceId,
                Set.of("SELECT", "UPDATE"), Set.of(), Set.of(APP), false)));
        return id;
    }

    // 签发一个令牌，使用者名唯一，便于按使用者查审计
    private IssuedToken token() {
        IssuedToken t = tokenService.issue("perm-u-" + UUID.randomUUID(), null, null);
        tokenIds.add(t.id());
        return t;
    }

    private IssuedToken linkedTo(long account) {
        IssuedToken t = token();
        tokens.setAdmin(t.id(), account);
        return t;
    }

    // 独立令牌，在测试库上的权限按给定的语句和可查的库
    private IssuedToken standalone(Set<String> statements, Set<String> readSchemas) {
        IssuedToken t = token();
        permissions.replaceAll(SubjectType.TOKEN, t.id(), List.of(new PermissionRow(SubjectType.TOKEN, t.id(),
                datasourceId, statements, readSchemas, Set.of(), false)));
        return t;
    }

    private String userOf(IssuedToken t) {
        return tokens.findById(t.id()).orElseThrow().userName();
    }

    private ResponseEntity<String> rpc(String rawToken, String method, Map<String, Object> params) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM));
        headers.set("MCP-Protocol-Version", PROTOCOL);
        headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + rawToken);
        // 新协议要求请求头镜像方法名和工具名，参数 _meta 里带协议版本和客户端能力
        headers.set("Mcp-Method", method);
        Map<String, Object> p = new LinkedHashMap<>(params);
        if (p.get("name") instanceof String name) {
            headers.set("Mcp-Name", name);
        }
        p.put("_meta", Map.of("io.modelcontextprotocol/protocolVersion", PROTOCOL,
                "io.modelcontextprotocol/clientCapabilities", Map.of()));
        Map<String, Object> body = Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", p);
        return http.post().uri("/mcp").headers(h -> h.addAll(headers)).body(json.writeValueAsString(body))
                .retrieve().toEntity(String.class);
    }

    private JsonNode result(ResponseEntity<String> response) {
        assertEquals(200, response.getStatusCode().value(), response.getBody());
        JsonNode root = json.readTree(response.getBody());
        assertTrue(root.has("result"), response.getBody());
        return root.get("result");
    }

    // 调用工具，返回工具结果里唯一一段文本内容解析出的 JSON
    private JsonNode call(IssuedToken t, String tool, Map<String, Object> args) {
        JsonNode content = result(rpc(t.rawToken(), "tools/call", Map.of("name", tool, "arguments", args)))
                .get("content");
        assertEquals(1, content.size(), content.toString());
        return json.readTree(content.get(0).get("text").asString());
    }

    private JsonNode sql(IssuedToken t, String tool, String sql) {
        return call(t, tool, Map.of("datasource", DATASOURCE, "sql", sql));
    }

    private AuditView auditOf(String userName) {
        var q = new AuditQuery(null, null, null, userName, null, null, null, 1, 10);
        await().atMost(Duration.ofSeconds(10)).until(() -> audit.search(q).total() >= 1);
        List<AuditView> rows = audit.search(q).items();
        assertEquals(1, rows.size());
        return rows.getFirst();
    }

    // 平台库账号看不到被管理库，用 root 直接读
    private static String nameOf(long id) throws Exception {
        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement s = c.createStatement();
             var rs = s.executeQuery("SELECT name FROM " + APP + ".t WHERE id = " + id)) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }

    @Test
    void writerCanUpdateTest() throws Exception {
        long account = writerAccount();
        IssuedToken t = linkedTo(account);
        JsonNode r = sql(t, "sql_execute", "UPDATE " + APP + ".t SET name = 'x' WHERE id = 1");
        assertEquals(1, r.get("result").get("affectedRows").asLong(), r.toString());
        assertEquals(1, r.get("rowCount").asInt(), r.toString());
        assertEquals("x", nameOf(1));
        AuditView row = auditOf(userOf(t));
        assertEquals("sql_execute", row.tool());
        assertEquals("SUCCESS", row.outcome());
        assertEquals("UPDATE", row.statementKind());
        assertEquals(1L, row.affectedRows());
        assertEquals(account, row.adminId());
        assertEquals(admins.findById(account).orElseThrow().operatorName(), row.adminName());
    }

    @Test
    void readQueryAuditsStatementKindWithoutAffectedRows() {
        IssuedToken t = standalone(Set.of("SELECT"), Set.of());
        JsonNode r = sql(t, "sql_query", "SELECT id FROM t ORDER BY id");
        assertEquals(2, r.get("rowCount").asInt(), r.toString());
        AuditView row = auditOf(userOf(t));
        assertEquals("SELECT", row.statementKind());
        assertNull(row.affectedRows());
        // 独立令牌不关联账号
        assertNull(row.adminId());
        assertNull(row.adminName());
    }

    @Test
    void readerCannotWrite() throws Exception {
        IssuedToken t = standalone(Set.of("SELECT"), Set.of());
        JsonNode viaExecute = sql(t, "sql_execute", "UPDATE " + APP + ".t SET name = 'x' WHERE id = 1");
        assertEquals("STATEMENT_TYPE", viaExecute.get("rule").asString(), viaExecute.toString());
        JsonNode viaQuery = sql(t, "sql_query", "UPDATE " + APP + ".t SET name = 'x' WHERE id = 1");
        assertEquals("STATEMENT_TYPE", viaQuery.get("rule").asString(), viaQuery.toString());
        assertEquals("a", nameOf(1));
    }

    @Test
    void writerCannotUseQueryForWrites() throws Exception {
        IssuedToken t = linkedTo(writerAccount());
        // 有写权限也不能用 sql_query 写
        JsonNode r = sql(t, "sql_query", "UPDATE " + APP + ".t SET name = 'x' WHERE id = 1");
        assertEquals("STATEMENT_TYPE", r.get("rule").asString(), r.toString());
        assertEquals("a", nameOf(1));
    }

    @Test
    void toolsListIncludesSqlExecute() {
        JsonNode tools = result(rpc(token().rawToken(), "tools/list", Map.of())).get("tools");
        JsonNode execute = null;
        for (JsonNode tool : tools) {
            String name = tool.get("name").asString();
            if ("sql_execute".equals(name)) {
                execute = tool;
            } else {
                // 其他工具仍是只读
                assertTrue(tool.get("annotations").get("readOnlyHint").asBoolean(), name);
            }
        }
        assertTrue(execute != null, tools.toString());
        assertTrue(execute.get("description").asString()
                .contains("执行一条写语句（INSERT、UPDATE、DELETE），会真正修改数据；需要对应的写权限；返回影响行数。"));
        assertFalse(execute.get("annotations").get("readOnlyHint").asBoolean());
        assertTrue(execute.get("annotations").get("destructiveHint").asBoolean());
        assertTrue(execute.get("inputSchema").get("properties").has("params"));
    }

    @Test
    void listDatasourcesShowsPermission() {
        IssuedToken t = linkedTo(writerAccount());
        JsonNode item = itemOf(call(t, "list_datasources", Map.of()));
        JsonNode p = item.get("permission");
        assertEquals(json.valueToTree(List.of(APP)), p.get("writeSchemas"));
        assertEquals(Set.of("SELECT", "UPDATE"), strings(p.get("statements")));
        // 可查的库为空时返回数据源允许的全部库
        assertEquals(Set.of(APP, OTHER), strings(p.get("readSchemas")));
        assertFalse(p.get("allowUnconditional").asBoolean());
        // 指定了可查的库时原样返回
        IssuedToken reader = standalone(Set.of("SELECT"), Set.of(APP));
        JsonNode rp = itemOf(call(reader, "list_datasources", Map.of())).get("permission");
        assertEquals(Set.of(APP), strings(rp.get("readSchemas")));
        assertEquals(0, rp.get("writeSchemas").size());
    }

    // 列表里本测试的数据源
    private static JsonNode itemOf(JsonNode listed) {
        for (JsonNode item : listed.get("result")) {
            if (DATASOURCE.equals(item.get("code").asString())) {
                return item;
            }
        }
        throw new AssertionError("列表里没有 " + DATASOURCE + "：" + listed);
    }

    private static Set<String> strings(JsonNode array) {
        Set<String> out = new java.util.HashSet<>();
        array.forEach(n -> out.add(n.asString()));
        return out;
    }

    @Test
    void sqlRowWithoutStatementsIsDenied() {
        IssuedToken t = standalone(Set.of(), Set.of());
        JsonNode r = sql(t, "sql_query", "SELECT 1");
        assertEquals(UNAVAILABLE.formatted(DATASOURCE), r.get("error").asString());
        assertEquals("DENIED", auditOf(userOf(t)).outcome());
        // 数据源列表里也看不到它
        JsonNode listed = call(t, "list_datasources", Map.of()).get("result");
        listed.forEach(item -> assertFalse(DATASOURCE.equals(item.get("code").asString()), listed.toString()));
    }

    @Test
    void unauthorizedStillDenied() {
        IssuedToken t = token();
        JsonNode denied = sql(t, "sql_query", "SELECT 1");
        assertEquals(UNAVAILABLE.formatted(DATASOURCE), denied.get("error").asString());
        assertFalse(denied.has("rule"));
        AuditView row = auditOf(userOf(t));
        assertEquals("DENIED", row.outcome());
        assertNull(row.statementKind());
        // 与数据源不存在时的响应形态一致：只有错误文案，编码换成调用方给的
        String missing = "perm-it-missing";
        JsonNode absent = call(t, "sql_query", Map.of("datasource", missing, "sql", "SELECT 1"));
        assertEquals(UNAVAILABLE.formatted(missing), absent.get("error").asString());
        List<String> deniedKeys = new ArrayList<>(denied.propertyNames());
        List<String> absentKeys = new ArrayList<>(absent.propertyNames());
        assertEquals(absentKeys, deniedKeys);
        // 写工具同样按未授权处理
        JsonNode write = sql(t, "sql_execute", "UPDATE " + APP + ".t SET name = 'x' WHERE id = 1");
        assertEquals(UNAVAILABLE.formatted(DATASOURCE), write.get("error").asString());
    }

    @Test
    void helperToolsLimitedOnlyByReadSchemas() throws Exception {
        // 只有 SELECT、只能查 perm_app：sql_explain 不要求 EXPLAIN 语句，但库范围按可查的库
        IssuedToken t = standalone(Set.of("SELECT"), Set.of(APP));
        JsonNode explained = sql(t, "sql_explain", "SELECT * FROM t WHERE id = 1");
        assertTrue(explained.has("result"), explained.toString());
        JsonNode otherExplain = sql(t, "sql_explain", "SELECT * FROM " + OTHER + ".o");
        assertEquals("SCHEMA_DENIED", otherExplain.get("rule").asString(), otherExplain.toString());
        // sql_explain 只解释查询，写语句仍被拒
        JsonNode writeExplain = sql(t, "sql_explain", "UPDATE t SET name = 'x' WHERE id = 1");
        assertEquals("STATEMENT_TYPE", writeExplain.get("rule").asString(), writeExplain.toString());
        assertEquals("a", nameOf(1));
        // 列表和表结构：可查的库放行，其他库拒绝
        JsonNode tables = call(t, "sql_list_tables", Map.of("datasource", DATASOURCE));
        assertTrue(tables.has("result"), tables.toString());
        JsonNode otherTables = call(t, "sql_list_tables", Map.of("datasource", DATASOURCE, "schema", OTHER));
        assertEquals("SCHEMA_DENIED", otherTables.get("rule").asString(), otherTables.toString());
        JsonNode described = call(t, "sql_describe_table", Map.of("datasource", DATASOURCE, "table", "t"));
        assertTrue(described.has("result"), described.toString());
        JsonNode otherDescribed = call(t, "sql_describe_table",
                Map.of("datasource", DATASOURCE, "table", OTHER + ".o"));
        assertEquals("SCHEMA_DENIED", otherDescribed.get("rule").asString(), otherDescribed.toString());
        // 可查的库不限时，数据源允许的库都能看
        IssuedToken all = standalone(Set.of("SELECT"), Set.of());
        JsonNode allTables = call(all, "sql_list_tables", Map.of("datasource", DATASOURCE, "schema", OTHER));
        assertTrue(allTables.has("result"), allTables.toString());
    }
}
