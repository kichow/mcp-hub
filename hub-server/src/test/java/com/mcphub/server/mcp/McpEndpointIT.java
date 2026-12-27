package com.mcphub.server.mcp;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.HubTool;
import com.mcphub.server.runtime.ConnectorRegistry;
import com.mcphub.server.runtime.DatasourceRuntime;
import com.mcphub.server.store.AdminRepository;
import com.mcphub.server.store.AdminStatus;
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
import com.sun.net.httpserver.HttpServer;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * /mcp 端点的端到端测试：同一组用例分别按 2026-07-28 协议（MODERN）和上一版无状态协议（STATELESS）跑一遍。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "hub.master-key=" + MySqlTestBase.TEST_MASTER_KEY,
        "spring.ai.mcp.server.modern.request-state-secret=" + McpEndpointIT.STATE_SECRET,
        "spring.main.banner-mode=off"
})
class McpEndpointIT extends MySqlTestBase {

    // 请求状态签名密钥，至少 32 字节；正式运行时由 main 从主密钥派生
    static final String STATE_SECRET = "mcp-endpoint-it-request-state-secret-0123456789";
    private static final String DATASOURCE = "mcp-it-mysql";
    private static final String RO_USER = "mcp_ro";
    private static final String RO_PASSWORD = "mcp-ro-Secret-1";
    private static final String UNAUTHORIZED_BODY = "{\"error\":\"令牌无效、已停用或已过期\"}";
    private static final List<String> TOOL_NAMES = List.of("list_datasources", "sql_query", "sql_execute",
            "sql_list_tables", "sql_describe_table", "sql_explain", "redis_command", "redis_key_info", "nacos_list_configs",
            "nacos_get_config", "nacos_list_services", "nacos_list_instances", "loki_labels", "loki_label_values",
            "loki_series", "loki_index_stats", "loki_query_range", "loki_query",
            "kafka_list_topics", "kafka_describe_topic", "kafka_list_consumer_groups", "kafka_consumer_group_lag",
            "kafka_read_messages", "prometheus_query", "prometheus_query_range", "prometheus_labels",
            "prometheus_label_values", "prometheus_series", "prometheus_alerts", "prometheus_targets",
            "rocketmq_list_topics", "rocketmq_describe_topic", "rocketmq_list_consumer_groups",
            "rocketmq_consumer_group_lag", "rocketmq_query_messages",
            "trace_search", "trace_get", "trace_list_services", "trace_slow_queries", "trace_errors",
            "xxljob_list_executors", "xxljob_list_jobs", "xxljob_get_job", "xxljob_list_logs", "xxljob_get_log",
            "xxljob_failed_jobs");

    private static long datasourceId;

    @BeforeEach
    void prepareManagedDatabase() throws Exception {
        // 平台库和被管理库是同一个容器，两种协议的上下文共用，只建一次
        if (datasourceId != 0) {
            return;
        }
        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE IF NOT EXISTS mcp_app");
            s.execute("CREATE TABLE IF NOT EXISTS mcp_app.t (id int PRIMARY KEY, name varchar(32))");
            s.execute("INSERT IGNORE INTO mcp_app.t VALUES (1, 'a'), (2, 'b')");
            s.execute("CREATE USER IF NOT EXISTS '" + RO_USER + "'@'%' IDENTIFIED BY '" + RO_PASSWORD + "'");
            s.execute("GRANT SELECT ON mcp_app.* TO '" + RO_USER + "'@'%'");
        }
        Map<String, String> config = Map.of("host", MYSQL.getHost(), "port", String.valueOf(MYSQL.getMappedPort(3306)),
                "defaultSchema", "mcp_app", "allowedSchemas", "mcp_app", "username", RO_USER);
        datasourceId = datasources.insert(new DatasourceDef(0, DATASOURCE, "MCP 端点测试库", "mysql", Env.PRE, null,
                config, Map.of("password", RO_PASSWORD), GuardOverrides.none(), true, false, 0));
    }

    @Autowired
    DatasourceRepository datasources;

    @Nested
    class Modern extends Cases {

        @Override
        String protocolVersion() {
            return "2026-07-28";
        }

        // 新协议要求请求头镜像方法名和工具名，参数 _meta 里带协议版本和客户端能力
        @Override
        void decorate(HttpHeaders headers, Map<String, Object> params, String method) {
            headers.set("Mcp-Method", method);
            if (params.get("name") instanceof String name) {
                headers.set("Mcp-Name", name);
            }
            params.put("_meta", Map.of("io.modelcontextprotocol/protocolVersion", protocolVersion(),
                    "io.modelcontextprotocol/clientCapabilities", Map.of()));
        }

        @Override
        SdkView viaSdkClient(String rawToken, Map<String, Object> callArgs) {
            HttpClientMcpTransport transport = HttpClientMcpTransport.builder(baseUrl() + "/mcp")
                    .requestCustomizer(McpHttpRequestCustomizer.fromSync(
                            (request, headers, ctx) -> headers.set("Authorization", "Bearer " + rawToken)))
                    .build();
            McpSyncClient client = McpClient.sync(transport).build();
            var tools = client.tools().list().tools();
            var result = client.tool("sql_query").arguments(callArgs).call();
            return new SdkView(tools.stream().map(t -> t.name()).toList(),
                    tools.stream().map(t -> t.annotations().readOnlyHint()).toList(),
                    Boolean.TRUE.equals(result.isError()),
                    ((io.modelcontextprotocol.modern.McpSchema.TextContent) result.content().getFirst()).text());
        }
    }

    @Nested
    @TestPropertySource(properties = "spring.ai.mcp.server.protocol=STATELESS")
    class Stateless extends Cases {

        @Override
        String protocolVersion() {
            return "2025-11-25";
        }

        // 上一版无状态协议只看请求体，不需要额外的请求头和 _meta
        @Override
        void decorate(HttpHeaders headers, Map<String, Object> params, String method) {
        }

        @Override
        SdkView viaSdkClient(String rawToken, Map<String, Object> callArgs) {
            HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport.builder(baseUrl())
                    .endpoint("/mcp")
                    .requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer " + rawToken))
                    .build();
            try (var client = io.modelcontextprotocol.client.McpClient.sync(transport).build()) {
                client.initialize();
                var tools = client.listTools().tools();
                var result = client.callTool(new McpSchema.CallToolRequest("sql_query", callArgs));
                return new SdkView(tools.stream().map(McpSchema.Tool::name).toList(),
                        tools.stream().map(t -> t.annotations().readOnlyHint()).toList(),
                        Boolean.TRUE.equals(result.isError()),
                        ((McpSchema.TextContent) result.content().getFirst()).text());
            }
        }
    }

    /**
     * 两种协议共用的用例；子类只负责按各自协议组装请求。
     */
    abstract class Cases {

        @LocalServerPort
        int port;

        @Autowired
        TokenService tokenService;

        @Autowired
        TokenRepository tokens;

        @Autowired
        PermissionRepository permissions;

        @Autowired
        AdminRepository admins;

        @Autowired
        DatasourceRuntime runtime;

        @Autowired
        AuditRepository audit;

        @Autowired
        ConnectorRegistry registry;

        @Autowired
        JsonMapper json;

        RestClient http;

        abstract String protocolVersion();

        abstract void decorate(HttpHeaders headers, Map<String, Object> params, String method);

        abstract SdkView viaSdkClient(String rawToken, Map<String, Object> callArgs);

        @BeforeEach
        void setUpClient() {
            // 每个上下文各有一份运行时快照，立即加载测试数据源
            runtime.refreshNow();
            // 4xx/5xx 不抛异常，由用例断言状态码
            http = RestClient.builder().baseUrl(baseUrl())
                    .defaultStatusHandler(status -> true, (request, response) -> {
                    })
                    .build();
        }

        String baseUrl() {
            return "http://localhost:" + port;
        }

        // 签发一个只授权测试数据源的令牌，使用者名唯一，便于按使用者查审计
        IssuedToken issue() {
            IssuedToken t = tokenService.issue("u-" + UUID.randomUUID(), null, null);
            permissions.replaceAll(SubjectType.TOKEN, t.id(), List.of(readRow(SubjectType.TOKEN, t.id())));
            return t;
        }

        // 测试数据源上的只读权限行
        PermissionRow readRow(SubjectType type, long subjectId) {
            return new PermissionRow(type, subjectId, datasourceId, Set.of("SELECT", "SHOW", "DESCRIBE", "EXPLAIN"),
                    Set.of(), Set.of(), false);
        }

        // 新建一个已通过的账号，登录名唯一
        long account() {
            return admins.insert("mcp" + UUID.randomUUID().toString().substring(0, 8), "hash");
        }

        // 删除测试建的账号和它的权限行
        void dropAccount(long id) {
            permissions.deleteAll(SubjectType.ADMIN, id);
            jdbc.sql("DELETE FROM hub_admin WHERE id = ?").param(id).update();
        }

        // 按 sql_query 调用测试数据源，返回工具结果里的文本 JSON
        JsonNode query(IssuedToken t) {
            return textContent(result(callTool(t.rawToken(), "sql_query",
                    Map.of("datasource", DATASOURCE, "sql", "SELECT 1 AS v"), Map.of())));
        }

        String userOf(IssuedToken t) {
            return tokens.findById(t.id()).orElseThrow().userName();
        }

        ResponseEntity<String> rpc(String authorization, String method, Map<String, Object> params,
                                   Map<String, String> extraHeaders) {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setAccept(List.of(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM));
            headers.set("MCP-Protocol-Version", protocolVersion());
            if (authorization != null) {
                headers.set(HttpHeaders.AUTHORIZATION, authorization);
            }
            extraHeaders.forEach(headers::set);
            Map<String, Object> p = new LinkedHashMap<>(params);
            decorate(headers, p, method);
            Map<String, Object> body = Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", p);
            return http.post().uri("/mcp").headers(h -> h.addAll(headers)).body(json.writeValueAsString(body))
                    .retrieve().toEntity(String.class);
        }

        ResponseEntity<String> listTools(String authorization) {
            return rpc(authorization, "tools/list", Map.of(), Map.of());
        }

        ResponseEntity<String> callTool(String rawToken, String tool, Map<String, Object> args,
                                        Map<String, String> extraHeaders) {
            return rpc("Bearer " + rawToken, "tools/call", Map.of("name", tool, "arguments", args), extraHeaders);
        }

        // JSON-RPC 成功响应的 result 节点
        JsonNode result(ResponseEntity<String> response) {
            assertEquals(200, response.getStatusCode().value(), response.getBody());
            JsonNode root = json.readTree(response.getBody());
            assertTrue(root.has("result"), response.getBody());
            return root.get("result");
        }

        // 工具结果里唯一的一段文本内容
        JsonNode textContent(JsonNode result) {
            JsonNode content = result.get("content");
            assertEquals(1, content.size(), result.toString());
            assertEquals("text", content.get(0).get("type").asString());
            return json.readTree(content.get(0).get("text").asString());
        }

        void assertUnauthorized(ResponseEntity<String> response) {
            assertEquals(401, response.getStatusCode().value());
            assertEquals("application/json;charset=UTF-8", response.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE));
            assertEquals(UNAUTHORIZED_BODY, response.getBody());
        }

        AuditView auditOf(String userName) {
            var q = new AuditQuery(null, null, null, userName, null, null, null, 1, 10);
            await().atMost(Duration.ofSeconds(10)).until(() -> audit.search(q).total() >= 1);
            List<AuditView> rows = audit.search(q).items();
            assertEquals(1, rows.size());
            return rows.getFirst();
        }

        @Test
        void c7OversizedBodyIs413() {
            // 3 MB 的请求体超过 /mcp 的 2 MB 上限，鉴权通过后直接 413，不交给 MCP 传输层
            String big = "x".repeat(3 * 1024 * 1024);
            ResponseEntity<String> r = callTool(issue().rawToken(), "sql_query",
                    Map.of("datasource", DATASOURCE, "sql", "SELECT '" + big + "'"), Map.of());
            assertEquals(413, r.getStatusCode().value(),
                    () -> String.valueOf(r.getBody()).substring(0, Math.min(100, String.valueOf(r.getBody()).length())));
            // 未带令牌时仍是 401，不暴露上限
            assertEquals(401, http.post().uri("/mcp").body(big).retrieve().toEntity(String.class)
                    .getStatusCode().value());
        }

        @Test
        void c7SqlOverLimitRejectedByDispatcher() {
            IssuedToken t = issue();
            String sql = "SELECT 1 /*" + "x".repeat(262_144) + "*/";
            JsonNode text = textContent(result(callTool(t.rawToken(), "sql_query",
                    Map.of("datasource", DATASOURCE, "sql", sql), Map.of())));
            assertEquals("PARSE_ERROR", text.get("rule").asString());
            assertTrue(text.get("error").asString().contains("262144"), text.toString());
            assertEquals("REJECTED", auditOf(userOf(t)).outcome());
        }

        @Test
        void noTokenIs401() {
            assertUnauthorized(listTools(null));
        }

        @Test
        void badTokenIs401() {
            assertUnauthorized(listTools("Bearer hub_xxx"));
            assertUnauthorized(listTools("Bearer "));
            assertUnauthorized(listTools("Basic " + issue().rawToken()));
        }

        @Test
        void schemeCaseInsensitive() {
            String raw = issue().rawToken();
            assertTrue(result(listTools("bearer " + raw)).has("tools"));
            assertTrue(result(listTools("BEARER " + raw)).has("tools"));
        }

        @Test
        void everyMcpPathNeedsToken() {
            for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.DELETE, HttpMethod.POST, HttpMethod.PUT)) {
                for (String path : List.of("/mcp", "/mcp/", "/mcp;x=1", "/mcp/anything", "/MCP", "//mcp", "/%6Dcp")) {
                    // 原样发出路径，不让客户端再编码
                    var response = http.method(method).uri(URI.create(baseUrl() + path)).retrieve()
                            .toEntity(String.class);
                    assertEquals(401, response.getStatusCode().value(), method + " " + path);
                }
            }
            // 只拦 MCP 入口，其他路径不要求令牌
            assertEquals(404, http.get().uri("/no-such-page").retrieve().toEntity(String.class)
                    .getStatusCode().value());
        }

        @Test
        void toolsListed() {
            JsonNode tools = result(listTools("Bearer " + issue().rawToken())).get("tools");
            List<String> names = new ArrayList<>();
            for (JsonNode tool : tools) {
                String name = tool.get("name").asString();
                names.add(name);
                HubTool hubTool = registry.tool(name).orElseThrow();
                assertEquals(hubTool.description(), tool.get("description").asString(), name);
                assertEquals(json.valueToTree(hubTool.inputSchema()), tool.get("inputSchema"), name);
                // 只有写工具 sql_execute 不是只读
                assertEquals(!"sql_execute".equals(name), tool.get("annotations").get("readOnlyHint").asBoolean(),
                        name);
            }
            // MODERN 的列表按名称排序，STATELESS 保留服务端注册顺序。
            List<String> registered = registry.tools().stream().map(HubTool::name).toList();
            assertEquals("list_datasources", registered.getFirst());
            assertEquals(this instanceof Modern ? registered.stream().sorted().toList() : registered, names);
            String description = tools.get(names.indexOf("list_datasources")).get("description").asString();
            for (String usage : List.of("sql（MySQL、达梦、ClickHouse）用 sql_* 工具", "nacos（Nacos）用 nacos_* 工具",
                    "loki（Loki）用 loki_* 工具", "kafka（Kafka）用 kafka_* 工具", "prometheus（Prometheus）用 prometheus_* 工具",
                    "rocketmq（RocketMQ）用 rocketmq_* 工具", "trace（Tempo、SkyWalking）用 trace_* 工具",
                    "xxljob（XXL-JOB）用 xxljob_* 工具")) {
                assertTrue(description.contains(usage), description);
            }
            assertTrue(description.contains("readTopicPrefixes"));
            assertTrue(description.contains("readAppNamePrefixes"));
            assertEquals(Set.copyOf(TOOL_NAMES), Set.copyOf(names));
            assertEquals(TOOL_NAMES.size(), names.size());
        }

        @Test
        void callReachesDispatcherWithCaller() {
            IssuedToken t = issue();
            JsonNode result = result(callTool(t.rawToken(), "sql_query",
                    Map.of("datasource", DATASOURCE, "sql", "SELECT id, name FROM t ORDER BY id"),
                    Map.of("X-Forwarded-For", "203.0.113.7, 10.0.0.1")));
            assertFalse(result.path("isError").asBoolean(false), result.toString());
            JsonNode text = textContent(result);
            assertTrue(text.has("result"), text.toString());
            assertEquals(2, text.get("rowCount").asInt());
            AuditView row = auditOf(userOf(t));
            assertEquals(t.id(), row.tokenId());
            assertEquals("sql_query", row.tool());
            assertEquals("SUCCESS", row.outcome());
            assertEquals("203.0.113.7", row.clientIp());
        }

        @ParameterizedTest
        @ValueSource(strings = {"loki", "prometheus"})
        void monitoringEnforcesGrantsAndOmitsRawQueriesFromAudit(String type) throws Exception {
            boolean logs = type.equals("loki");
            String tool = type + "_query_range";
            String code = "logs-" + UUID.randomUUID().toString().substring(0, 8);
            AtomicInteger hits = new AtomicInteger();
            HttpServer gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            gateway.createContext(logs ? "/loki/api/v1/query_range" : "/api/v1/query_range", exchange -> {
                hits.incrementAndGet();
                boolean auth = "Bearer fixture-key".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        && "fixture-tenant".equals(exchange.getRequestHeaders().getFirst("X-Scope-OrgID"));
                byte[] body = (logs ? """
                        {"status":"success","data":{"resultType":"streams","result":[
                          {"stream":{"job":"demo"},"values":[["1770000000000000001","fixture-line"]]}]}}
                        """ : """
                        {"status":"success","data":{"resultType":"matrix","result":[
                          {"metric":{"job":"demo"},"values":[[1770000000,"2"]]}]}}
                        """).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(auth ? 200 : 401, body.length);
                try (var output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            gateway.start();
            IssuedToken t = issue();
            try {
                Map<String, String> config = Map.of("baseUrl", "http://127.0.0.1:" + gateway.getAddress().getPort(),
                        "tenantId", "fixture-tenant", "maxRangeHours", "2");
                long id = datasources.insert(new DatasourceDef(0, code, "测试监控", type, Env.TEST, null, config,
                        Map.of("password", "fixture-key"), GuardOverrides.none(), true, false, 0));
                runtime.refreshNow();
                Map<String, Object> args = Map.of("datasource", code, "query", logs
                        ? "{job=\"demo\"} |= \"private-filter\"" : "up{job=\"private-filter\"}");
                assertTrue(textContent(result(callTool(t.rawToken(), tool, args, Map.of()))).has("error"));
                assertEquals(0, hits.get());
                permissions.replaceAll(SubjectType.TOKEN, t.id(), List.of(new PermissionRow(SubjectType.TOKEN, t.id(),
                        id, Set.of(), Set.of(), Set.of(), false)));
                JsonNode listing = textContent(result(callTool(t.rawToken(), "list_datasources",
                        Map.of("type", type), Map.of()))).get("result");
                assertEquals(1, listing.size());
                assertEquals(type, listing.get(0).get("toolGroup").asString());
                assertEquals("2", listing.get(0).get("maxRangeHours").asString());
                for (String hidden : List.of("fixture-tenant", "fixture-key", "127.0.0.1")) {
                    assertFalse(listing.toString().contains(hidden));
                }
                JsonNode reply = textContent(result(callTool(t.rawToken(), tool, args, Map.of())));
                assertEquals(1, reply.path("rowCount").asInt(), reply.toString());
                assertEquals(logs ? "fixture-line" : "2", reply.get("result").get("items").get(0).get(logs ? "line" : "value").asString());
                var longQuery = new LinkedHashMap<>(args);
                longQuery.put("start", "now-3h");
                assertEquals(logs ? "LOKI_TIME_RANGE" : "PROMETHEUS_TIME_RANGE", textContent(result(callTool(t.rawToken(), tool,
                        longQuery, Map.of()))).get("rule").asString());
                permissions.deleteAll(SubjectType.TOKEN, t.id());
                assertTrue(textContent(result(callTool(t.rawToken(), tool, args, Map.of()))).has("error"));
                assertEquals(1, hits.get());
                var q = new AuditQuery(null, null, t.id(), null, code, tool, null, 1, 10);
                await().atMost(Duration.ofSeconds(10)).until(() -> audit.search(q).total() == 4);
                var rows = audit.search(q).items();
                assertEquals(List.of("DENIED", "DENIED", "REJECTED", "SUCCESS"),
                        rows.stream().map(AuditView::outcome).sorted().toList());
                assertEquals(1, rows.stream().filter(r -> "SUCCESS".equals(r.outcome())).findFirst().orElseThrow().rowCount());
                assertFalse(rows.toString().contains("private-filter"));
                assertFalse(rows.toString().contains("fixture-line"));
                assertFalse(rows.toString().contains("fixture-key"));
            } finally {
                gateway.stop(0);
                permissions.deleteAll(SubjectType.TOKEN, t.id());
                jdbc.sql("DELETE FROM hub_datasource WHERE code = ?").param(code).update();
                runtime.refreshNow();
            }
        }

        @Test
        void schedulerScopeAndRevocationAreEffectiveForEachMcpCall() throws Exception {
            try (var conn = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                 var stmt = conn.createStatement()) {
                stmt.execute("CREATE DATABASE IF NOT EXISTS mcp_jobs");
                stmt.execute("CREATE TABLE IF NOT EXISTS mcp_jobs.xxl_job_group (id INT PRIMARY KEY, app_name VARCHAR(64),"
                        + " name VARCHAR(64), address_type TINYINT, address_list TEXT, update_time DATETIME)");
                stmt.execute("CREATE TABLE IF NOT EXISTS mcp_jobs.xxl_job_info (id INT PRIMARY KEY, name VARCHAR(255))");
                stmt.execute("INSERT IGNORE INTO mcp_jobs.xxl_job_group VALUES"
                        + " (1,'shop-private','demo',0,'private-url',NOW()), (2,'shop-other','invisible',1,NULL,NULL)");
                stmt.execute("GRANT SELECT ON mcp_jobs.* TO '" + RO_USER + "'@'%'");
            }
            IssuedToken t = issue();
            String code = "schedule-" + UUID.randomUUID().toString().substring(0, 8);
            Map<String, String> config = Map.of("host", MYSQL.getHost(), "port", MYSQL.getMappedPort(3306).toString(),
                    "database", "mcp_jobs", "username", RO_USER, "allowedAppNamePrefixes", "shop-", "maxRangeHours", "1");
            long id = datasources.insert(new DatasourceDef(0, code, "定时任务", "xxljob", Env.TEST, null, config,
                    Map.of("password", RO_PASSWORD), GuardOverrides.none(), true, false, 0));
            runtime.refreshNow();
            var args = Map.<String, Object>of("datasource", code);
            String list = "xxljob_list_executors";
            try {
                assertTrue(textContent(result(callTool(t.rawToken(), list, args, Map.of()))).has("error"));
                permissions.replaceAll(SubjectType.TOKEN, t.id(), List.of(new PermissionRow(SubjectType.TOKEN, t.id(),
                        id, Set.of(), Set.of("shop-private"), Set.of(), false)));
                var ds = textContent(result(callTool(t.rawToken(), "list_datasources", Map.of("type", "xxljob"), Map.of())))
                        .get("result").get(0);
                assertEquals("shop-private", ds.get("permission").get("readAppNamePrefixes").get(0).asString());
                for (String k : List.of("host", "port", "database", "username", "password", "allowedAppNamePrefixes")) {
                    assertFalse(ds.has(k));
                }
                var reply = textContent(result(callTool(t.rawToken(), list, args, Map.of())));
                assertEquals(1, reply.path("rowCount").asInt(), reply.toString());
                assertEquals("shop-private", reply.get("result").get("items").get(0).get("appName").asString());
                assertFalse(reply.toString().contains("private-url"));
                var denied = textContent(result(callTool(t.rawToken(), list,
                        Map.of("datasource", code, "appName", "shop-other"), Map.of())));
                assertEquals("XXLJOB_APP_SCOPE", denied.get("rule").asString());
                assertTrue(textContent(result(callTool(t.rawToken(), "sql_query",
                        Map.of("datasource", code, "sql", "SELECT 1"), Map.of()))).has("error"));
                permissions.deleteAll(SubjectType.TOKEN, t.id());
                assertTrue(textContent(result(callTool(t.rawToken(), list, args, Map.of()))).has("error"));
                var q = new AuditQuery(null, null, t.id(), null, code, list, null, 1, 10);
                await().atMost(Duration.ofSeconds(10)).until(() -> audit.search(q).total() == 4);
                var rows = audit.search(q).items();
                assertEquals(List.of("DENIED", "DENIED", "REJECTED", "SUCCESS"),
                        rows.stream().map(AuditView::outcome).sorted().toList());
                assertFalse(rows.toString().contains("shop-other"));
                assertFalse(rows.toString().contains("shop-private"));
            } finally {
                permissions.deleteAll(SubjectType.TOKEN, t.id());
                jdbc.sql("DELETE FROM hub_datasource WHERE code = ?").param(code).update();
                runtime.refreshNow();
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"tempo", "skywalking"})
        void traceQueryUsesTheGrantedBackendAndDoesNotAuditIdentifiers(String type) throws Exception {
            boolean tempo = type.equals("tempo");
            String code = "traces-" + UUID.randomUUID().toString().substring(0, 8);
            String traceId = "0edcf12b4ec26ae40160187e33c11678";
            var hits = new AtomicInteger();
            HttpServer gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            gateway.createContext(tempo ? "/api/v2/traces/" + traceId : "/graphql", exchange -> {
                hits.incrementAndGet();
                String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                boolean auth = "Bearer fixture-key".equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        && (tempo ? "fixture-tenant".equals(exchange.getRequestHeaders().getFirst("X-Scope-OrgID"))
                        : request.contains(traceId) && request.contains("queryTrace"));
                byte[] body = (tempo ? """
                        {"trace":{"resourceSpans":[{"scopeSpans":[{"spans":[{"traceId":"%s",
                        "spanId":"1234567890abcdef","name":"POST /check?a=private-arg","status":{"message":"private-body"},
                        "startTimeUnixNano":"1700000000123000000","endTimeUnixNano":"1700000000130000000"}]}]}]}}
                        """ : """
                        {"data":{"queryTrace":{"spans":[{"traceId":"%s","segmentId":"abc","spanId":0,"parentSpanId":-1,
                        "refs":[],"serviceCode":"orders","endpointName":"POST /check?a=private-arg","type":"Entry",
                        "startTime":1700000000123,"endTime":1700000000130,"isError":false,"logs":[{"data":"private-body"}]}]}}}
                        """).formatted(traceId).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(auth ? 200 : 401, body.length);
                try (var output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            gateway.start();
            IssuedToken t = issue();
            try {
                var cfg = new LinkedHashMap<>(Map.of("baseUrl", "http://127.0.0.1:" + gateway.getAddress().getPort(),
                        "maxRangeHours", "2"));
                if (tempo) {
                    cfg.put("tenantId", "fixture-tenant");
                }
                long id = datasources.insert(new DatasourceDef(0, code, "测试链路", type, Env.TEST, null, cfg,
                        Map.of("password", "fixture-key"), GuardOverrides.none(), true, false, 0));
                runtime.refreshNow();
                var args = Map.<String, Object>of("datasource", code, "traceId", traceId);
                assertTrue(textContent(result(callTool(t.rawToken(), "trace_get", args, Map.of()))).has("error"));
                assertEquals(0, hits.get());
                permissions.replaceAll(SubjectType.TOKEN, t.id(), List.of(new PermissionRow(SubjectType.TOKEN, t.id(),
                        id, Set.of(), Set.of(), Set.of(), false)));
                JsonNode listing = textContent(result(callTool(t.rawToken(), "list_datasources",
                        Map.of("type", type), Map.of()))).get("result");
                assertEquals(1, listing.size());
                assertEquals("trace", listing.get(0).get("toolGroup").asString());
                assertEquals("2", listing.get(0).get("maxRangeHours").asString());
                for (String hidden : List.of("fixture-tenant", "fixture-key", "127.0.0.1")) {
                    assertFalse(listing.toString().contains(hidden));
                }
                var reply = textContent(result(callTool(t.rawToken(), "trace_get", args, Map.of())));
                assertEquals(1, reply.path("rowCount").asInt(), reply.toString());
                assertEquals("POST /check", reply.get("result").get("items").get(0).get("endpoint").asString());
                assertFalse(reply.toString().contains("private"));
                var longQuery = Map.<String, Object>of("datasource", code, "start", "now-3h", "service", "private-svc");
                assertEquals("TRACE_TIME_RANGE", textContent(result(callTool(t.rawToken(), "trace_search",
                        longQuery, Map.of()))).get("rule").asString());
                permissions.deleteAll(SubjectType.TOKEN, t.id());
                assertTrue(textContent(result(callTool(t.rawToken(), "trace_get", args, Map.of()))).has("error"));
                assertEquals(1, hits.get());
                var q = new AuditQuery(null, null, t.id(), null, code, null, null, 1, 10);
                await().atMost(Duration.ofSeconds(10)).until(() -> audit.search(q).total() == 4);
                var rows = audit.search(q).items();
                assertEquals(List.of("DENIED", "DENIED", "REJECTED", "SUCCESS"),
                        rows.stream().map(AuditView::outcome).sorted().toList());
                for (String sensitive : List.of(traceId, "fixture-key", "POST /check", "private")) {
                    assertFalse(rows.toString().contains(sensitive));
                }
            } finally {
                gateway.stop(0);
                permissions.deleteAll(SubjectType.TOKEN, t.id());
                jdbc.sql("DELETE FROM hub_datasource WHERE code = ?").param(code).update();
                runtime.refreshNow();
            }
        }

        @ParameterizedTest
        @ValueSource(strings = {"kafka", "rocketmq"})
        void messageBrokersHideConnectionInfoAndCheckGrantsBeforeConnecting(String type) {
            boolean kafka = type.equals("kafka");
            String readTool = kafka ? "kafka_read_messages" : "rocketmq_query_messages";
            String rule = kafka ? "KAFKA" : "ROCKETMQ";
            String code = "bus-" + UUID.randomUUID().toString().substring(0, 8);
            IssuedToken token = issue();
            String raw = token.rawToken();
            try {
                var config = new LinkedHashMap<>(Map.of("allowedTopicPrefixes", "pay_,trade_",
                        "allowedGroupPrefixes", "worker-", "allowMessageRead", "false"));
                config.putAll(kafka
                        ? Map.of("bootstrapServers", "127.0.0.1:1", "securityProtocol", "SASL_SSL", "username", "fixture-reader")
                        : Map.of("namesrvAddr", "127.0.0.1:1", "brokerAddresses", "broker-a=hidden:10911", "accessKey", "fixture-reader"));
                var secrets = Map.of(kafka ? "password" : "secretKey", "fixture-credential");
                long id = datasources.insert(new DatasourceDef(0, code, "测试消息", type, Env.TEST, null, config,
                        secrets, GuardOverrides.none(), true, false, 0));
                runtime.refreshNow();
                Map<String, Object> args = new LinkedHashMap<>(Map.of("datasource", code,
                        "topic", "pay_order_created", "key", "private-key"));
                if (kafka) {
                    args.put("partition", 0);
                }
                assertTrue(textContent(result(callTool(raw, readTool, args, Map.of()))).has("error"));
                permissions.replaceAll(SubjectType.TOKEN, token.id(), List.of(new PermissionRow(SubjectType.TOKEN, token.id(),
                        id, Set.of(), Set.of("pay_order_"), Set.of(), false)));
                JsonNode listing = textContent(result(callTool(raw, "list_datasources", Map.of("type", type), Map.of())))
                        .get("result").get(0);
                assertEquals("pay_order_", listing.get("permission").get("readTopicPrefixes").get(0).asString());
                assertEquals("worker-", listing.get("allowedGroupPrefixes").get(0).asString());
                assertEquals("false", listing.get("allowMessageRead").asString());
                for (String hidden : List.of("fixture-reader", "fixture-credential", "127.0.0.1", "trade_", "hidden:10911")) {
                    assertFalse(listing.toString().contains(hidden));
                }
                assertEquals(rule + "_TOPIC_SCOPE", textContent(result(callTool(raw, type + "_describe_topic",
                        Map.of("datasource", code, "topic", "pay_secret"), Map.of()))).get("rule").asString());
                assertEquals(rule + "_MESSAGE_READ", textContent(result(callTool(raw, readTool,
                        args, Map.of()))).get("rule").asString());
                permissions.deleteAll(SubjectType.TOKEN, token.id());
                assertTrue(textContent(result(callTool(raw, readTool, args, Map.of()))).has("error"));
                var q = new AuditQuery(null, null, token.id(), null, code, readTool, null, 1, 10);
                await().atMost(Duration.ofSeconds(10)).until(() -> audit.search(q).total() == 3);
                var rows = audit.search(q).items();
                assertEquals(List.of("DENIED", "DENIED", "REJECTED"), rows.stream().map(AuditView::outcome).sorted().toList());
                assertFalse(rows.toString().contains("private-key"));
                assertFalse(rows.toString().contains("fixture-credential"));
            } finally {
                permissions.deleteAll(SubjectType.TOKEN, token.id());
                jdbc.sql("DELETE FROM hub_datasource WHERE code = ?").param(code).update();
                runtime.refreshNow();
            }
        }

        @Test
        void catalogPagingChecksAccessAgainWhenResuming() {
            IssuedToken t = issue();
            var prefix = "pg-" + UUID.randomUUID() + "-";
            var codes = List.of(prefix + "a", prefix + "b", prefix + "c");
            try {
                List<PermissionRow> grants = new ArrayList<>();
                // 故意反向插入。中间一行不授权，不能影响游标、条数或可见项。
                for (String code : codes.reversed()) {
                    long id = datasources.insert(new DatasourceDef(0, code, code, "tempo", Env.TEST, null,
                            Map.of("baseUrl", "http://internal-address"), Map.of("password", "private-value"),
                            GuardOverrides.none(), true, false, 0));
                    if (!code.equals(codes.get(1))) {
                        grants.add(new PermissionRow(SubjectType.TOKEN, t.id(), id, Set.of(), Set.of(), Set.of(), false));
                    }
                }
                runtime.refreshNow();
                permissions.replaceAll(SubjectType.TOKEN, t.id(), grants);
                var legacy = textContent(result(callTool(t.rawToken(), "list_datasources",
                        Map.of("codePrefix", prefix), Map.of()))).get("result");
                assertTrue(legacy.isArray());
                assertEquals(2, legacy.size());
                assertEquals(codes.getFirst(), legacy.get(0).get("code").asString());
                var page = textContent(result(callTool(t.rawToken(), "list_datasources",
                        Map.of("codePrefix", prefix, "limit", 1, "compact", true), Map.of())));
                assertEquals(1, page.get("rowCount").asInt());
                var first = page.get("result");
                assertTrue(first.get("truncated").asBoolean());
                assertEquals(codes.getFirst(), first.get("nextCursor").asString());
                assertFalse(first.get("items").get(0).has("notice"));
                assertEquals(legacy.get(0).get("notice"), first.get("notices").get("tempo"));
                assertFalse(first.toString().contains("internal-address"));
                assertFalse(first.toString().contains("private-value"));
                var next = Map.<String, Object>of("cursor", first.get("nextCursor").asString(),
                        "codePrefix", prefix, "limit", 1);
                var last = textContent(result(callTool(t.rawToken(), "list_datasources", next, Map.of()))).get("result");
                assertEquals(legacy.get(1), last.get("items").get(0));
                assertFalse(last.has("nextCursor"));
                permissions.deleteAll(SubjectType.TOKEN, t.id());
                var revoked = textContent(result(callTool(t.rawToken(), "list_datasources", next, Map.of())));
                assertEquals(0, revoked.get("rowCount").asInt());
                assertTrue(revoked.get("result").get("items").isEmpty());
                assertFalse(revoked.get("result").get("truncated").asBoolean());
            } finally {
                permissions.deleteAll(SubjectType.TOKEN, t.id());
                jdbc.sql("DELETE FROM hub_datasource WHERE code IN (:codes)").param("codes", codes).update();
                runtime.refreshNow();
            }
        }

        @Test
        void clientIpFallsBackToRemoteAddress() {
            IssuedToken t = issue();
            result(callTool(t.rawToken(), "list_datasources", Map.of(), Map.of()));
            assertEquals("127.0.0.1", auditOf(userOf(t)).clientIp());
        }

        @Test
        void errorResultFlagged() {
            JsonNode result = result(callTool(issue().rawToken(), "sql_query",
                    Map.of("datasource", DATASOURCE, "sql", "DELETE FROM t"), Map.of()));
            assertTrue(result.get("isError").asBoolean(), result.toString());
            assertEquals("STATEMENT_TYPE", textContent(result).get("rule").asString());
        }

        @Test
        void disabledTokenRejectedImmediately() {
            IssuedToken t = issue();
            assertTrue(result(listTools("Bearer " + t.rawToken())).has("tools"));
            tokens.setEnabled(t.id(), false);
            assertUnauthorized(listTools("Bearer " + t.rawToken()));
        }

        @Test
        void disabledAccountInvalidatesTokens() {
            long account = account();
            try {
                permissions.replaceAll(SubjectType.ADMIN, account, List.of(readRow(SubjectType.ADMIN, account)));
                IssuedToken t = tokenService.issue("u-" + UUID.randomUUID(), null, null);
                tokens.setAdmin(t.id(), account);
                assertTrue(query(t).has("result"));
                // 账号停用后名下令牌下一次请求就是 401
                admins.updateStatus(account, AdminStatus.ACTIVE, AdminStatus.DISABLED);
                assertUnauthorized(listTools("Bearer " + t.rawToken()));
                assertUnauthorized(callTool(t.rawToken(), "sql_query",
                        Map.of("datasource", DATASOURCE, "sql", "SELECT 1"), Map.of()));
            } finally {
                dropAccount(account);
            }
        }

        @Test
        void relinkTakesEffectImmediately() {
            long granted = account();
            long empty = account();
            try {
                permissions.replaceAll(SubjectType.ADMIN, granted, List.of(readRow(SubjectType.ADMIN, granted)));
                // 独立令牌原本有权限，关联到没有权限的账号后立即无权访问
                IssuedToken t = issue();
                assertTrue(query(t).has("result"));
                tokens.setAdmin(t.id(), empty);
                JsonNode denied = query(t);
                assertTrue(denied.get("error").asString().contains("无权访问"), denied.toString());
                // 改关联到有权限的账号，下一次调用就能查
                tokens.setAdmin(t.id(), granted);
                assertTrue(query(t).has("result"));
                // 取消关联后按令牌自己的权限，关联时它自己的行已被删掉
                tokens.setAdmin(t.id(), null);
                assertTrue(query(t).get("error").asString().contains("无权访问"));
            } finally {
                dropAccount(granted);
                dropAccount(empty);
            }
        }

        @Test
        void realSdkClientListsAndCalls() {
            IssuedToken t = issue();
            SdkView view = viaSdkClient(t.rawToken(), Map.of("datasource", DATASOURCE, "sql", "SELECT 1 AS v"));
            assertEquals(Set.copyOf(TOOL_NAMES), Set.copyOf(view.toolNames()));
            // 只有写工具 sql_execute 不是只读
            for (int i = 0; i < view.toolNames().size(); i++) {
                assertEquals(!"sql_execute".equals(view.toolNames().get(i)), view.readOnly().get(i),
                        view.toolNames().get(i));
            }
            assertFalse(view.error(), view.text());
            assertTrue(json.readTree(view.text()).has("result"), view.text());
            assertEquals(userOf(t), auditOf(userOf(t)).userName());
        }
    }

    /**
     * 真实 SDK 客户端看到的工具列表和一次 sql_query 调用结果。
     */
    record SdkView(List<String> toolNames, List<Boolean> readOnly, boolean error, String text) {
    }
}
