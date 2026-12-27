package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Caller;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.server.crypto.MasterKey;
import com.mcphub.server.crypto.SecretCipher;
import com.mcphub.server.mcp.DispatchOutcome;
import com.mcphub.server.mcp.ToolDispatcher;
import com.mcphub.server.store.PermissionRepository;
import com.mcphub.server.store.PermissionRow;
import com.mcphub.server.store.SubjectType;
import com.mcphub.server.support.FakeConnectorConfig;
import com.mcphub.server.support.ReadGrants;
import com.mcphub.server.store.DatasourceRepository;
import com.mcphub.server.token.IssuedToken;
import com.mcphub.server.token.TokenService;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JsonNode;

class DatasourceApiIT extends AdminApiTestBase {

    private static final String RO_USER = "adm_ro";
    private static final String RO_PASSWORD = "adm-ro-Secret-1";
    private static final String BASE = "/datasources";

    private static boolean prepared;

    @Autowired
    ToolDispatcher dispatcher;

    @Autowired
    TokenService tokens;

    @Autowired
    SecretCipher cipher;

    @Autowired
    PermissionRepository permissions;

    @BeforeEach
    void prepareManagedDatabase() throws Exception {
        // 被管理库就是平台库所在的容器，只建一次
        if (prepared) {
            return;
        }
        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE IF NOT EXISTS adm_app");
            s.execute("CREATE TABLE IF NOT EXISTS adm_app.t (id int PRIMARY KEY, name varchar(32))");
            s.execute("INSERT IGNORE INTO adm_app.t VALUES (1, 'a')");
            s.execute("CREATE USER IF NOT EXISTS '" + RO_USER + "'@'%' IDENTIFIED BY '" + RO_PASSWORD + "'");
            s.execute("GRANT SELECT ON adm_app.* TO '" + RO_USER + "'@'%'");
        }
        prepared = true;
    }

    private static Map<String, String> mysqlConfig(String port) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("host", MYSQL.getHost());
        m.put("port", port);
        m.put("username", RO_USER);
        m.put("defaultSchema", "adm_app");
        return m;
    }

    private static Map<String, String> mysqlConfig() {
        return mysqlConfig(String.valueOf(MYSQL.getMappedPort(3306)));
    }

    private static Map<String, Object> body(String code, Map<String, String> config, Map<String, String> secrets) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("code", code);
        b.put("name", code + " 名称");
        b.put("type", "mysql");
        b.put("env", "test");
        b.put("remark", "备注");
        b.put("config", config);
        b.put("secrets", secrets);
        return b;
    }

    private long create(String code, String password) {
        Resp r = post(BASE, body(code, mysqlConfig(), Map.of("password", password)));
        assertEquals(201, r.status(), r.body());
        return json(r).get("id").asLong();
    }

    private DatasourceDef stored(long id) {
        return datasources.findById(id).orElseThrow();
    }

    private static int closedPort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"loki", "prometheus", "tempo"})
    void validatesCredentialsAfterMergingAndRequiresReentryWhenTenantChanges(String type) {
        String code = uniq("logs");
        var cfg = new LinkedHashMap<>(Map.of("baseUrl", "https://logs.example.org", "username", "reader",
                "tenantId", "orders"));
        var request = body(code, cfg, Map.of());
        request.put("type", type);
        assertEquals(400, post(BASE, request).status());
        request.put("secrets", Map.of("password", "test-only-credential"));
        Resp created = post(BASE, request);
        assertEquals(201, created.status(), created.body());
        assertFalse(created.body().contains("test-only-credential"));
        long id = json(created).get("id").asLong();
        request.put("secrets", Map.of());
        cfg.put("maxRangeHours", "6");
        assertEquals(200, put(BASE + "/" + id, request).status());
        assertEquals("test-only-credential", stored(id).secrets().get("password"));
        cfg.put("tenantId", "another");
        assertEquals(400, put(BASE + "/" + id, request).status());
        request.put("id", id);
        assertEquals(400, post(BASE + "/test", request).status());
        assertEquals("orders", stored(id).config().get("tenantId"));
    }

    @Test
    void xxlJobOnlyAcceptsTypedOptionsAndDoesNotMoveSavedCredentials() {
        var config = new LinkedHashMap<>(Map.of("host", "scheduler-db", "username", "reader",
                "allowedAppNamePrefixes", "pay_,report-"));
        var req = body(uniq("scheduler"), config, Map.of("password", "private-xxljob"));
        req.put("type", "xxljob");
        for (String field : List.of("jdbcParams", "sql", "triggerMsg", "baseUrl")) {
            config.put(field, "private-value");
            assertEquals(400, post(BASE, req).status());
            config.remove(field);
        }
        var created = post(BASE, req);
        assertEquals(201, created.status(), created.body());
        assertFalse(created.body().contains("private-xxljob"));
        long id = json(created).get("id").asLong();
        req.put("secrets", Map.of());
        req.put("clearSecrets", List.of("password"));
        assertEquals(400, put(BASE + "/" + id, req).status());
        req.remove("clearSecrets");
        config.put("database", "xxl_job");
        config.put("timeZone", "UTC");
        assertEquals(200, put(BASE + "/" + id, req).status());
        req.put("id", id);
        for (var changed : Map.of("database", "other", "host", "other", "sslMode", "DISABLED",
                "port", "3307", "username", "other").entrySet()) {
            var copy = new LinkedHashMap<>(config);
            copy.put(changed.getKey(), changed.getValue());
            req.put("config", copy);
            assertEquals(400, post(BASE + "/test", req).status(), changed.getKey());
            assertEquals(400, put(BASE + "/" + id, req).status(), changed.getKey());
        }
        assertEquals("private-xxljob", stored(id).secrets().get("password"));
    }

    @Test
    void skyWalkingBindsCredentialsToOapButNotTimeZone() {
        var config = new LinkedHashMap<>(Map.of("baseUrl", "https://oap.example.org/graphql", "timeZone", "Invalid/Zone"));
        var request = body(uniq("traces"), config, Map.of("password", "fixture-only-token"));
        request.put("type", "skywalking");
        assertEquals(400, post(BASE, request).status());
        config.put("timeZone", "Asia/Shanghai");
        Resp created = post(BASE, request);
        assertEquals(201, created.status(), created.body());
        assertFalse(created.body().contains("fixture-only-token"));
        long id = json(created).get("id").asLong();
        request.put("secrets", Map.of());
        config.put("timeZone", "UTC");
        assertEquals(200, put(BASE + "/" + id, request).status());
        assertEquals("fixture-only-token", stored(id).secrets().get("password"));
        request.put("id", id);
        config.put("baseUrl", "https://other.example.org/graphql");
        assertEquals(400, post(BASE + "/test", request).status());
        assertEquals(400, put(BASE + "/" + id, request).status());
        assertEquals("https://oap.example.org/graphql", stored(id).config().get("baseUrl"));
    }

    @Test
    void kafkaSaslIsEncryptedAndRequiresReentryIfBrokersOrProtocolChange() {
        var cfg = new LinkedHashMap<>(Map.of("bootstrapServers", "broker:9093", "securityProtocol", "SASL_SSL",
                "saslMechanism", "SCRAM-SHA-512", "username", "reader"));
        var request = body(uniq("bus"), cfg, Map.of());
        request.put("type", "kafka");
        assertEquals(400, post(BASE, request).status());
        request.put("secrets", Map.of("password", "test-only-credential"));
        Resp created = post(BASE, request);
        assertEquals(201, created.status(), created.body());
        assertFalse(created.body().contains("test-only-credential"));
        long id = json(created).get("id").asLong();
        request.put("secrets", Map.of());
        cfg.put("allowedTopicPrefixes", "pay.");
        assertEquals(200, put(BASE + "/" + id, request).status());
        assertEquals("test-only-credential", stored(id).secrets().get("password"));
        request.put("id", id);
        for (var change : Map.of("bootstrapServers", "other:9093", "securityProtocol", "SASL_PLAINTEXT",
                "saslMechanism", "PLAIN", "username", "other").entrySet()) {
            String old = cfg.put(change.getKey(), change.getValue());
            assertEquals(400, post(BASE + "/test", request).status(), change.getKey());
            assertEquals(400, put(BASE + "/" + id, request).status(), change.getKey());
            cfg.put(change.getKey(), old);
        }
        assertEquals("broker:9093", stored(id).config().get("bootstrapServers"));
    }

    @Test
    void rocketMQProtectsAclWhenTheDestinationOrIdentityChanges() {
        var cfg = new LinkedHashMap<>(Map.of("namesrvAddr", "ns:9876", "accessKey", "reader", "useTls", "true",
                "brokerAddresses", "broker-a=mq:10911"));
        var request = body(uniq("mq"), cfg, Map.of());
        request.put("type", "rocketmq");
        assertEquals(400, post(BASE, request).status());
        request.put("secrets", Map.of("secretKey", "mq-test-credential"));
        Resp created = post(BASE, request);
        assertEquals(201, created.status(), created.body());
        long id = json(created).get("id").asLong();
        assertFalse(created.body().contains("mq-test-credential"));
        assertTrue(json(created).get("secretsSet").get("secretKey").asBoolean());
        request.put("secrets", Map.of());
        cfg.put("allowedTopicPrefixes", "pay_");
        assertEquals(200, put(BASE + "/" + id, request).status());
        assertEquals("mq-test-credential", stored(id).secrets().get("secretKey"));
        request.put("id", id);
        for (var change : Map.of("namesrvAddr", "other:9876", "useTls", "false", "accessKey", "other",
                "brokerAddresses", "broker-a=other:10911").entrySet()) {
            String old = cfg.put(change.getKey(), change.getValue());
            assertEquals(400, post(BASE + "/test", request).status(), change.getKey());
            assertEquals(400, put(BASE + "/" + id, request).status(), change.getKey());
            cfg.put(change.getKey(), old);
        }
    }

    @Test
    void kafkaAndRocketMqCanDropSavedSecretsOnlyWhenTargetAuthenticationAllowsIt() {
        for (String type : List.of("kafka", "rocketmq")) {
            boolean kafka = type.equals("kafka");
            var key = kafka ? "password" : "secretKey";
            var original = kafka ? Map.of("bootstrapServers", "broker:9093", "securityProtocol", "SASL_SSL",
                    "username", "reader") : Map.of("namesrvAddr", "ns:9876", "accessKey", "reader");
            var anonymous = kafka ? Map.of("bootstrapServers", "other:9093", "securityProtocol", "SSL")
                    : Map.of("namesrvAddr", "other:9876");
            var req = body(uniq(type), original, Map.of(key, "fixture-credential"));
            req.put("type", type);
            var created = post(BASE, req);
            assertEquals(201, created.status(), created.body());
            long id = json(created).get("id").asLong();
            req.put("id", id);
            req.put("secrets", Map.of(key, ""));
            req.put("clearSecrets", List.of(key));
            assertEquals(400, put(BASE + "/" + id, req).status(), "当前模式仍需要认证");
            req.put("config", anonymous);
            req.remove("clearSecrets");
            assertEquals(400, put(BASE + "/" + id, req).status());
            assertEquals(400, post(BASE + "/test", req).status());
            assertEquals("fixture-credential", stored(id).secrets().get(key));
            req.put("clearSecrets", List.of(key));
            var updated = put(BASE + "/" + id, req);
            assertEquals(200, updated.status(), updated.body());
            assertFalse(json(updated).get("secretsSet").get(key).asBoolean());
            assertEquals(anonymous, stored(id).config());
            assertTrue(stored(id).secrets().isEmpty());
            assertEquals(2, stored(id).version());
            String detail = jdbc.sql("SELECT detail FROM hub_admin_log WHERE action = 'DATASOURCE_UPDATE' AND target_id = ?")
                    .param(id).query(String.class).single();
            assertEquals("已清除", mapper.readTree(detail).get("secrets").get(key).asString());
            assertFalse(detail.contains("fixture-credential"));
            assertEquals(400, put(BASE + "/" + id, req).status(), "没有已保存的凭据可清除");
        }
    }

    @Test
    void testingWithoutASavedTokenDoesNotForwardItToTheNewEndpointOrChangeStorage() throws Exception {
        var auth = new AtomicReference<String>("not-called");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v2/search/tag/resource.service.name/values", ex -> {
            try (ex) {
                auth.set(ex.getRequestHeaders().getFirst("Authorization"));
                var bytes = "{\"tagValues\":[]}".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, bytes.length);
                ex.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var original = Map.of("baseUrl", "https://old.example.org");
            var req = body(uniq("apm"), original, Map.of("password", "private-token"));
            req.put("type", "tempo");
            var created = post(BASE, req);
            assertEquals(201, created.status(), created.body());
            long id = json(created).get("id").asLong();
            req.put("id", id);
            req.remove("secrets");
            req.put("config", Map.of("baseUrl", "http://127.0.0.1:" + server.getAddress().getPort()));
            assertEquals(400, post(BASE + "/test", req).status());
            assertEquals("not-called", auth.get());
            req.put("clearSecrets", List.of("password"));
            var tested = post(BASE + "/test", req);
            assertEquals(200, tested.status(), tested.body());
            assertTrue(json(tested).get("ok").asBoolean(), tested.body());
            assertNull(auth.get());
            assertEquals("private-token", stored(id).secrets().get("password"));
            assertEquals(original, stored(id).config());
            assertEquals(1, stored(id).version());
            assertEquals(200, put(BASE + "/" + id, req).status());
            req.remove("clearSecrets");
            auth.set("not-called");
            assertTrue(json(post(BASE + "/test", req)).get("ok").asBoolean());
            assertNull(auth.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsInvalidOrConflictingClearRequestsWithoutChangingSecrets() {
        var req = body(uniq("apm"), Map.of("baseUrl", "http://127.0.0.1:1"), Map.of());
        req.put("type", "tempo");
        req.put("clearSecrets", List.of("password"));
        assertEquals(400, post(BASE, req).status());
        assertEquals(400, post(BASE + "/test", req).status());
        req.remove("clearSecrets");
        req.put("secrets", Map.of("password", "saved-token"));
        var created = post(BASE, req);
        assertEquals(201, created.status(), created.body());
        long id = json(created).get("id").asLong();
        req.put("id", id);
        req.put("clearSecrets", List.of("password"));
        req.put("secrets", Map.of("password", "new-token"));
        var conflict = put(BASE + "/" + id, req);
        assertEquals(400, conflict.status());
        assertFalse(conflict.body().contains("new-token"));
        req.put("secrets", Map.of());
        for (var invalid : List.of(List.of("baseUrl"), List.of("unknown"), List.of("password", "password"),
                java.util.Collections.singletonList(null))) {
            req.put("clearSecrets", invalid);
            assertEquals(400, put(BASE + "/" + id, req).status());
            assertEquals(400, post(BASE + "/test", req).status());
        }
        assertEquals(1, stored(id).version());
        assertEquals("saved-token", stored(id).secrets().get("password"));
    }

    @Test
    void createAndNeverEchoSecrets() {
        String code = uniq("ds");
        Resp created = post(BASE, body(code, mysqlConfig(), Map.of("password", "p@ss")));
        assertEquals(201, created.status(), created.body());
        long id = json(created).get("id").asLong();
        assertFalse(created.body().contains("p@ss"));
        assertTrue(json(created).get("secretsSet").get("password").asBoolean());
        assertFalse(json(created).get("needsSecretReentry").asBoolean());
        assertEquals(code, json(created).get("code").asString());
        assertEquals("test", json(created).get("env").asString());
        assertTrue(json(created).get("enabled").asBoolean());
        assertEquals(1, json(created).get("version").asLong());
        assertTrue(json(created).get("createdAt").asString().endsWith("Z"), created.body());
        assertTrue(json(created).get("updatedAt").asString().endsWith("Z"), created.body());
        assertEquals(RO_USER, json(created).get("config").get("username").asString());

        Resp one = get(BASE + "/" + id);
        assertEquals(200, one.status());
        assertFalse(one.body().contains("p@ss"));
        assertTrue(json(one).get("secretsSet").get("password").asBoolean());

        Resp list = get(BASE);
        assertEquals(200, list.status());
        assertFalse(list.body().contains("p@ss"));
        assertTrue(json(list).valueStream().anyMatch(n -> n.get("code").asString().equals(code)));
        // 库里存的是加密后的值，原文不会落库
        String raw = jdbc.sql("SELECT secret_config FROM hub_datasource WHERE id = ?").param(id).query(String.class).single();
        assertFalse(raw.contains("p@ss"));
    }

    @Test
    void secretsSetFalseWhenNoPassword() {
        String code = uniq("ds");
        Resp r = post(BASE, body(code, mysqlConfig(), Map.of()));
        assertEquals(201, r.status(), r.body());
        assertFalse(json(r).get("secretsSet").get("password").asBoolean());
    }

    @Test
    void requiredFieldsValidated() {
        Map<String, String> cfg = mysqlConfig();
        cfg.remove("host");
        Resp r = post(BASE, body(uniq("ds"), cfg, Map.of("password", "x")));
        assertEquals(400, r.status());
        assertEquals("BAD_REQUEST", json(r).get("error").asString());
        assertTrue(json(r).get("message").asString().contains("host"), r.body());
        cfg = mysqlConfig();
        cfg.put("host", "  ");
        assertEquals(400, post(BASE, body(uniq("ds"), cfg, Map.of())).status());
    }

    @Test
    void dmDefaultSchemaRequiredOnSave() {
        // 达梦没有默认模式时不写模式名的表会绕过模式范围校验，保存时就要拦下
        Map<String, Object> b = body(uniq("dm"), Map.of("host", "127.0.0.1", "username", "ro"),
                Map.of("password", "x"));
        b.put("type", "dm");
        Resp r = post(BASE, b);
        assertEquals(400, r.status());
        assertEquals("缺少必填项 defaultSchema（默认模式）", json(r).get("message").asString(), r.body());
    }

    @Test
    void fieldFormatsValidated() {
        Map<String, String> cfg = mysqlConfig();
        cfg.put("port", "abc");
        Resp r = post(BASE, body(uniq("ds"), cfg, Map.of()));
        assertEquals(400, r.status());
        assertTrue(json(r).get("message").asString().contains("port"), r.body());

        Map<String, Object> redis = body(uniq("rd"), Map.of("nodes", "10.0.0.1:6379", "mode", "bogus"), Map.of());
        redis.put("type", "redis");
        Resp bad = post(BASE, redis);
        assertEquals(400, bad.status());
        assertTrue(json(bad).get("message").asString().contains("mode"), bad.body());

        redis.put("config", Map.of("nodes", "10.0.0.1:6379", "tls", "yes"));
        assertEquals(400, post(BASE, redis).status());

        redis.put("config", Map.of("nodes", "10.0.0.1:6379", "mode", "cluster", "tls", "true", "database", "2"));
        assertEquals(201, post(BASE, redis).status());
    }

    @Test
    void redisHostnameCheckOffRequiresCaOnSave() {
        // 关闭主机名校验又不填 CA 时，任何公共 CA 签发的证书都能通过，保存时就拦下
        Map<String, Object> redis = body(uniq("rd"), Map.of("nodes", "10.0.0.1:6379", "tls", "true",
                "tlsVerifyHostname", "false"), Map.of());
        redis.put("type", "redis");
        Resp r = post(BASE, redis);
        assertEquals(400, r.status());
        assertEquals("关闭主机名校验时必须填写 TLS CA 证书，否则任何公共 CA 签发的证书都会被接受",
                json(r).get("message").asString(), r.body());
    }

    @Test
    void numericJsonValuesAccepted() {
        String code = uniq("ds");
        String json = "{\"code\":\"" + code + "\",\"name\":\"n\",\"type\":\"mysql\",\"env\":\"test\","
                + "\"config\":{\"host\":\"h\",\"port\":3306,\"username\":\"u\"}}";
        Resp r = post(BASE, json);
        assertEquals(201, r.status(), r.body());
        assertEquals("3306", json(r).get("config").get("port").asString());
    }

    @Test
    void unknownKeysAndMisplacedSecretsRejected() {
        Map<String, String> cfg = mysqlConfig();
        cfg.put("bogus", "1");
        Resp unknown = post(BASE, body(uniq("ds"), cfg, Map.of()));
        assertEquals(400, unknown.status());
        assertTrue(json(unknown).get("message").asString().contains("bogus"));

        cfg = mysqlConfig();
        cfg.put("password", "in-config");
        Resp secretInConfig = post(BASE, body(uniq("ds"), cfg, Map.of()));
        assertEquals(400, secretInConfig.status());
        assertFalse(secretInConfig.body().contains("in-config"));

        Resp plainInSecrets = post(BASE, body(uniq("ds"), mysqlConfig(), Map.of("host", "x")));
        assertEquals(400, plainInSecrets.status());
        Resp unknownSecret = post(BASE, body(uniq("ds"), mysqlConfig(), Map.of("token", "leaky-value")));
        assertEquals(400, unknownSecret.status());
        assertFalse(unknownSecret.body().contains("leaky-value"));
    }

    @Test
    void codeFormatAndUniqueness() {
        assertEquals(400, post(BASE, body("Bad Code", mysqlConfig(), Map.of())).status());
        assertEquals(400, post(BASE, body("a", mysqlConfig(), Map.of())).status());
        assertEquals(400, post(BASE, body("-abc", mysqlConfig(), Map.of())).status());
        assertEquals(400, post(BASE, body("a".repeat(65), mysqlConfig(), Map.of())).status());
        String code = uniq("ds");
        assertEquals(201, post(BASE, body(code, mysqlConfig(), Map.of())).status());
        Resp dup = post(BASE, body(code, mysqlConfig(), Map.of()));
        assertEquals(409, dup.status());
        assertEquals("CONFLICT", json(dup).get("error").asString());
    }

    @Test
    void unknownTypeOrEnv400() {
        Map<String, Object> b = body(uniq("ds"), mysqlConfig(), Map.of());
        b.put("type", "oracle");
        assertEquals(400, post(BASE, b).status());
        b.put("type", "mysql");
        b.put("env", "staging");
        assertEquals(400, post(BASE, b).status());
        b.put("env", "test");
        b.put("name", " ");
        assertEquals(400, post(BASE, b).status());
    }

    @Test
    void guardValuesValidated() {
        Map<String, Object> b = body(uniq("ds"), mysqlConfig(), Map.of());
        b.put("guard", Map.of("maxRows", 0));
        assertEquals(400, post(BASE, b).status());
        b.put("guard", Map.of("maxRows", 500, "precheck", "WARN", "maxAffectedRows", 50));
        Resp ok = post(BASE, b);
        assertEquals(201, ok.status(), ok.body());
        assertEquals(500, json(ok).get("guard").get("maxRows").asInt());
        assertEquals("WARN", json(ok).get("guard").get("precheck").asString());
        // 最大影响行数存下来，详情原样返回
        assertEquals(50, json(ok).get("guard").get("maxAffectedRows").asInt());
        long id = json(ok).get("id").asLong();
        assertEquals(50, json(get(BASE + "/" + id)).get("guard").get("maxAffectedRows").asInt());
    }

    @Test
    void guardOverridesAreCapped() {
        // 行数上限最大 10000，超时最大 300 秒，默认行数不能超过生效的行数上限
        assertGuardRejected(Map.of("maxRows", 10001), "护栏 maxRows 不能超过 10000");
        assertGuardRejected(Map.of("timeoutSeconds", 301), "护栏 timeoutSeconds 不能超过 300 秒");
        assertGuardRejected(Map.of("defaultRows", 2000), "护栏 defaultRows 不能大于 maxRows（1000）");
        assertGuardRejected(Map.of("defaultRows", 600, "maxRows", 500), "护栏 defaultRows 不能大于 maxRows（500）");
        assertGuardRejected(Map.of("maxAffectedRows", 0), "护栏 maxAffectedRows 必须大于 0");
        Map<String, Object> b = body(uniq("ds"), mysqlConfig(), Map.of());
        b.put("guard", Map.of("maxRows", 10000, "defaultRows", 2000, "timeoutSeconds", 300));
        Resp ok = post(BASE, b);
        assertEquals(201, ok.status(), ok.body());
        assertEquals(10000, json(ok).get("guard").get("maxRows").asInt());
        assertEquals(300, json(ok).get("guard").get("timeoutSeconds").asInt());
    }

    private void assertGuardRejected(Map<String, Object> guard, String message) {
        Map<String, Object> b = body(uniq("ds"), mysqlConfig(), Map.of());
        b.put("guard", guard);
        Resp r = post(BASE, b);
        assertEquals(400, r.status(), r.body());
        assertEquals(message, json(r).get("message").asString());
    }

    @Test
    void updateKeepsSecretWhenBlank() {
        long id = create(uniq("ds"), RO_PASSWORD);
        DatasourceDef before = stored(id);
        Map<String, Object> b = body(before.code(), mysqlConfig(), Map.of("password", ""));
        b.put("name", "改过的名称");
        Resp r = put(BASE + "/" + id, b);
        assertEquals(200, r.status(), r.body());
        assertEquals("改过的名称", json(r).get("name").asString());
        assertTrue(json(r).get("secretsSet").get("password").asBoolean());
        DatasourceDef after = stored(id);
        assertEquals(RO_PASSWORD, after.secrets().get("password"));
        assertEquals(before.version() + 1, after.version());
        // 缺省 secrets 字段同样保留
        b.remove("secrets");
        assertEquals(200, put(BASE + "/" + id, b).status());
        assertEquals(RO_PASSWORD, stored(id).secrets().get("password"));
        // 保留下来的密码仍能连上
        Resp test = post(BASE + "/test", Map.of("id", id, "type", "mysql", "env", "test", "config", mysqlConfig()));
        assertTrue(json(test).get("ok").asBoolean(), test.body());
    }

    @Test
    void updateReplacesSecretWhenGiven() {
        long id = create(uniq("ds"), "old-secret");
        Resp r = put(BASE + "/" + id, body(stored(id).code(), mysqlConfig(), Map.of("password", RO_PASSWORD)));
        assertEquals(200, r.status(), r.body());
        assertEquals(RO_PASSWORD, stored(id).secrets().get("password"));
        assertFalse(r.body().contains(RO_PASSWORD));
    }

    @Test
    void updateOfBrokenRowRequiresSecretsAgain() {
        // 用另一把主密钥写入的行：解不开
        MasterKey other = MasterKey.fromEnv(Base64.getEncoder().encodeToString(new byte[32]));
        var foreign = new DatasourceRepository(jdbc, mapper, new SecretCipher(other));
        String code = uniq("ds");
        long id = foreign.insert(new DatasourceDef(0, code, "n", "mysql", Env.TEST, null, mysqlConfig(),
                Map.of("password", "foreign-secret"), GuardOverrides.none(), true, false, 0));
        try {
            brokenRowAssertions(code, id);
        } finally {
            jdbc.sql("DELETE FROM hub_datasource WHERE id = ?").param(id).update();
        }
    }

    private void brokenRowAssertions(String code, long id) {
        Resp view = get(BASE + "/" + id);
        assertTrue(json(view).get("needsSecretReentry").asBoolean(), view.body());
        assertFalse(json(view).get("secretsSet").get("password").asBoolean());

        Map<String, Object> b = body(code, mysqlConfig(), Map.of("password", ""));
        Resp rejected = put(BASE + "/" + id, b);
        assertEquals(400, rejected.status());
        assertEquals("该数据源的密码需要重新填写", json(rejected).get("message").asString());
        b.put("clearSecrets", List.of("password"));
        assertEquals(400, put(BASE + "/" + id, b).status());
        b.remove("clearSecrets");
        // 被拒绝的更新不改动任何内容
        assertEquals(1, stored(id).version());
        assertTrue(stored(id).secretsBroken());

        b.put("secrets", Map.of("password", RO_PASSWORD));
        Resp ok = put(BASE + "/" + id, b);
        assertEquals(200, ok.status(), ok.body());
        assertFalse(json(ok).get("needsSecretReentry").asBoolean());
        assertTrue(json(ok).get("secretsSet").get("password").asBoolean());
        assertEquals(RO_PASSWORD, stored(id).secrets().get("password"));
    }

    @Test
    void changedEndpointRequiresPasswordAgain() {
        long id = create(uniq("ds"), RO_PASSWORD);
        String code = stored(id).code();
        // (a) 带 id 测试连接但换了主机、密码留空
        Map<String, String> otherHost = mysqlConfig();
        otherHost.put("host", "10.255.255.1");
        Resp t = post(BASE + "/test", Map.of("id", id, "type", "mysql", "env", "test", "config", otherHost));
        assertEquals(400, t.status());
        assertEquals("修改了连接地址或账号，请重新填写密码", json(t).get("message").asString());
        // (b) 改端口、密码留空
        Map<String, String> otherPort = mysqlConfig("1");
        Resp noPw = put(BASE + "/" + id, body(code, otherPort, Map.of("password", "")));
        assertEquals(400, noPw.status());
        assertEquals("修改了连接地址或账号，请重新填写密码", json(noPw).get("message").asString());
        assertEquals(1, stored(id).version());
        // (c) 改端口并重新填写密码
        Resp withPw = put(BASE + "/" + id, body(code, otherPort, Map.of("password", RO_PASSWORD)));
        assertEquals(200, withPw.status(), withPw.body());
        assertEquals("1", stored(id).config().get("port"));
        // (d) 只改名称、密码留空：照常保留
        Map<String, Object> rename = body(code, otherPort, Map.of("password", ""));
        rename.put("name", "只改名称");
        assertEquals(200, put(BASE + "/" + id, rename).status());
        assertEquals(RO_PASSWORD, stored(id).secrets().get("password"));
        // 密码仍可用（改回真实端口后重填密码，再只改名称）
        assertEquals(200, put(BASE + "/" + id, body(code, mysqlConfig(), Map.of("password", RO_PASSWORD))).status());
        Resp ok = post(BASE + "/test", Map.of("id", id, "type", "mysql", "env", "test", "config", mysqlConfig()));
        assertTrue(json(ok).get("ok").asBoolean(), ok.body());
    }

    @Test
    void changedJdbcParamsModeOrTlsRequiresPasswordAgain() {
        // jdbcParams 能改写连接目标，留空密码时不能沿用旧密码
        long mysqlId = create(uniq("ds"), RO_PASSWORD);
        Map<String, String> withParams = mysqlConfig();
        withParams.put("jdbcParams", "useSSL=false");
        assertEndpointChanged(mysqlId, body(stored(mysqlId).code(), withParams, Map.of("password", "")));
        // Redis 的部署模式和 TLS 改变连接方式，同样要求重填密码
        String redisCode = uniq("rd");
        Map<String, Object> redis = body(redisCode, new LinkedHashMap<>(Map.of("nodes", "10.255.255.1:6390")),
                Map.of("password", "redis-Secret-1"));
        redis.put("type", "redis");
        Resp created = post(BASE, redis);
        assertEquals(201, created.status(), created.body());
        long redisId = json(created).get("id").asLong();
        for (Map<String, String> changed : List.of(Map.of("nodes", "10.255.255.1:6390", "mode", "cluster"),
                Map.of("nodes", "10.255.255.1:6390", "tls", "true"))) {
            Map<String, Object> b = body(redisCode, new LinkedHashMap<>(changed), Map.of("password", ""));
            b.put("type", "redis");
            assertEndpointChanged(redisId, b);
        }
    }

    @Test
    void endpointKeysComeFromFieldSpec() {
        // 假连接器只把 url 标为连接地址，字段名与 MySQL、Redis 都不同
        String code = uniq("fk");
        Map<String, Object> created = fakeBody(code, Map.of("url", "fake://a", "region", "cn", "note", "n1"), "fake-pw");
        Resp r = post(BASE, created);
        assertEquals(201, r.status(), r.body());
        long id = json(r).get("id").asLong();
        // 改 url、密码留空：要求重填
        assertEndpointChanged(id, fakeBody(code, Map.of("url", "fake://b", "region", "cn", "note", "n1"), ""));
        // 改非连接地址的字段（含公开字段）、密码留空：照常保留
        Resp ok = put(BASE + "/" + id, fakeBody(code, Map.of("url", "fake://a", "region", "us", "note", "n2"), ""));
        assertEquals(200, ok.status(), ok.body());
        assertEquals("fake-pw", stored(id).secrets().get("password"));
        assertEquals("n2", stored(id).config().get("note"));
    }

    private static Map<String, Object> fakeBody(String code, Map<String, String> config, String password) {
        Map<String, Object> b = body(code, new LinkedHashMap<>(config), Map.of("password", password));
        b.put("type", FakeConnectorConfig.TYPE);
        return b;
    }

    private void assertEndpointChanged(long id, Map<String, Object> body) {
        Resp r = put(BASE + "/" + id, body);
        assertEquals(400, r.status(), r.body());
        assertEquals("修改了连接地址或账号，请重新填写密码", json(r).get("message").asString());
        assertEquals(1, stored(id).version());
    }

    @Test
    void codeAndTypeImmutable() {
        String code = uniq("ds");
        long id = create(code, "x");
        Map<String, Object> b = body(uniq("other"), mysqlConfig(), Map.of());
        assertEquals(400, put(BASE + "/" + id, b).status());
        b = body(code, mysqlConfig(), Map.of());
        b.put("type", "redis");
        assertEquals(400, put(BASE + "/" + id, b).status());
        assertEquals(404, put(BASE + "/99999999", body(code, mysqlConfig(), Map.of())).status());
        assertEquals(404, get(BASE + "/99999999").status());
        assertEquals(404, post(BASE + "/99999999/enable?version=1", null).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"enable", "disable"})
    void toggleRequiresASinglePositiveVersion(String action) {
        long id = create(uniq("ds"), RO_PASSWORD);
        String path = BASE + "/" + id + "/" + action;
        for (String query : List.of("", "?version=", "?version=0", "?version=-1", "?version=1.5",
                "?version=xyz", "?version=1&version=2", "?version=999999999999999999999")) {
            Resp invalid = post(path + query, null);
            assertEquals(400, invalid.status(), query + " -> " + invalid.body());
            assertEquals("BAD_REQUEST", json(invalid).get("error").asString());
        }
        assertTrue(stored(id).enabled());
        assertEquals(1, stored(id).version());
        assertEquals(List.of(), toggleActions(id));
    }

    @Test
    void staleEnableAndDisableLeaveStateVersionAndLogUntouched() {
        String code = uniq("ds");
        long id = create(code, RO_PASSWORD);
        String path = BASE + "/" + id;
        var edited = body(code, mysqlConfig(), Map.of());
        edited.put("name", "新名称");
        edited.put("env", "prod");
        assertEquals(200, put(path, edited).status());
        assertToggleConflict(post(path + "/disable?version=1", null));
        assertEquals(2, stored(id).version());
        assertTrue(stored(id).enabled());
        assertEquals(List.of(), toggleActions(id));
        assertEquals(204, post(path + "/disable?version=2", null).status());
        assertToggleConflict(post(path + "/disable?version=2", null));

        edited.put("name", "再次改名");
        assertEquals(200, put(path, edited).status());
        assertToggleConflict(post(path + "/enable?version=3", null));
        assertEquals(4, stored(id).version());
        assertFalse(stored(id).enabled());
        assertEquals(List.of("DATASOURCE_DISABLE"), toggleActions(id));
        assertEquals(204, post(path + "/enable?version=4", null).status());
        assertToggleConflict(post(path + "/enable?version=4", null));
        assertTrue(stored(id).enabled());
        assertEquals(5, stored(id).version());
        assertEquals(List.of("DATASOURCE_DISABLE", "DATASOURCE_ENABLE"), toggleActions(id));
    }

    private void assertToggleConflict(Resp stale) {
        assertEquals(409, stale.status(), stale.body());
        assertEquals("VERSION_CONFLICT", json(stale).get("code").asString());
    }

    private List<String> toggleActions(long id) {
        return jdbc.sql("SELECT action FROM hub_admin_log WHERE target_type = 'DATASOURCE' AND target_id = ? "
                        + "AND action IN ('DATASOURCE_DISABLE', 'DATASOURCE_ENABLE') ORDER BY id")
                .param(id).query(String.class).list();
    }

    @Test
    void testConnectionReportsDriverMessage() throws Exception {
        String password = "leak-check-pw-77";
        Resp r = post(BASE + "/test", Map.of("type", "mysql", "env", "test",
                "config", mysqlConfig(String.valueOf(closedPort())), "secrets", Map.of("password", password)));
        assertEquals(200, r.status(), r.body());
        assertFalse(json(r).get("ok").asBoolean());
        String message = json(r).get("message").asString();
        assertFalse(message.isBlank());
        assertFalse("数据源连接失败".equals(message), message);
        assertTrue(message.contains("Communications link failure") || message.contains("Connection refused"), message);
        assertFalse(r.body().contains(password));
        assertTrue(json(r).get("elapsedMs").asLong() >= 0);
    }

    @Test
    void testConnectionWithWrongPasswordNeverEchoesIt() {
        String password = "wrong-pw-Q9";
        Resp r = post(BASE + "/test", Map.of("type", "mysql", "env", "test", "config", mysqlConfig(),
                "secrets", Map.of("password", password)));
        assertFalse(json(r).get("ok").asBoolean(), r.body());
        assertFalse(r.body().contains(password));
    }

    @Test
    void testConnectionWithGivenSecretSucceeds() {
        Resp r = post(BASE + "/test", Map.of("type", "mysql", "env", "test", "config", mysqlConfig(),
                "secrets", Map.of("password", RO_PASSWORD)));
        assertTrue(json(r).get("ok").asBoolean(), r.body());
        assertEquals("连接成功", json(r).get("message").asString());
        // 只授了 SELECT 的账号没有写权限警告
        assertTrue(json(r).get("warnings").isArray(), r.body());
        assertEquals(0, json(r).get("warnings").size(), r.body());
    }

    @Test
    void testConnectionWarnsWhenAccountCanWrite() {
        Map<String, String> cfg = mysqlConfig();
        cfg.put("username", "root");
        Resp r = post(BASE + "/test", Map.of("type", "mysql", "env", "test", "config", cfg,
                "secrets", Map.of("password", MYSQL.getPassword())));
        assertTrue(json(r).get("ok").asBoolean(), r.body());
        assertEquals("连接成功", json(r).get("message").asString());
        assertEquals(1, json(r).get("warnings").size(), r.body());
        String warning = json(r).get("warnings").get(0).asString();
        assertTrue(warning.startsWith("账号有写权限（") && warning.endsWith("），建议改用只读账号"), warning);
        assertTrue(warning.contains("INSERT"), warning);
        assertFalse(r.body().contains(MYSQL.getPassword()));
    }

    @Test
    void writeWarningDroppedOnceSomeoneMayWrite() {
        Map<String, String> cfg = mysqlConfig();
        cfg.put("username", "root");
        long id = insertDatasource(uniq("ds"), "mysql", Env.TEST, cfg, Map.of("password", MYSQL.getPassword()));
        Map<String, Object> req = Map.of("id", id, "type", "mysql", "env", "test", "config", cfg,
                "secrets", Map.of("password", ""));
        assertEquals(1, json(post(BASE + "/test", req)).get("warnings").size());
        // 只读的权限不影响提示
        long reader = tokens.issue(uniq("user"), null, null).id();
        ReadGrants.replace(permissions, reader, Set.of(id));
        assertEquals(1, json(post(BASE + "/test", req)).get("warnings").size());
        // 已有人被允许写这个数据源：账号有写权限是有意为之，不再提示
        long writer = tokens.issue(uniq("user"), null, null).id();
        permissions.replaceAll(SubjectType.TOKEN, writer, List.of(new PermissionRow(SubjectType.TOKEN, writer, id,
                Set.of("SELECT", "UPDATE"), Set.of(), Set.of("adm_app"), false)));
        Resp r = post(BASE + "/test", req);
        assertTrue(json(r).get("ok").asBoolean(), r.body());
        assertEquals(0, json(r).get("warnings").size(), r.body());
        // 不带 id 的测试连接仍然提示
        assertEquals(1, json(post(BASE + "/test", Map.of("type", "mysql", "env", "test", "config", cfg,
                "secrets", Map.of("password", MYSQL.getPassword())))).get("warnings").size());
    }

    @Test
    void failedTestConnectionHasNoWarnings() throws Exception {
        Resp r = post(BASE + "/test", Map.of("type", "mysql", "env", "test",
                "config", mysqlConfig(String.valueOf(closedPort())), "secrets", Map.of("password", "x")));
        assertFalse(json(r).get("ok").asBoolean(), r.body());
        assertEquals(0, json(r).get("warnings").size(), r.body());
    }

    @Test
    void detailShowsLastModifier() {
        long id = create(uniq("ds"), RO_PASSWORD);
        // 另一个管理员修改后，详情显示后改的人
        String other = newAdmin(PASSWORD);
        String otherCookie = loginCookie(other, PASSWORD);
        Map<String, Object> b = body(stored(id).code(), mysqlConfig(), Map.of());
        b.put("name", "改名");
        b.put("version", stored(id).version());
        Resp updated = http(HttpMethod.PUT, "/admin/api" + BASE + "/" + id, otherCookie, b);
        assertEquals(200, updated.status(), updated.body());
        Resp one = get(BASE + "/" + id);
        assertEquals(other, json(one).get("updatedBy").asString(), one.body());
        assertTrue(json(one).get("updatedAt").asString().endsWith("Z"), one.body());
        // 启停也算修改
        assertEquals(204, post(BASE + "/" + id + "/disable?version=2", null).status());
        assertEquals(adminName, json(get(BASE + "/" + id)).get("updatedBy").asString());
        // 列表不带上次修改人
        JsonNode row = json(get(BASE)).valueStream().filter(n -> n.get("id").asLong() == id).findFirst()
                .orElseThrow();
        assertFalse(row.has("updatedBy"), row.toString());
        assertTrue(row.has("updatedAt"), row.toString());
    }

    @Test
    void newDatasourceCountsCreationAsModification() {
        long id = create(uniq("ds"), RO_PASSWORD);
        Resp one = get(BASE + "/" + id);
        assertEquals(adminName, json(one).get("updatedBy").asString(), one.body());
        // 不经接口直接入库、没有操作记录的数据源为 null
        long direct = insertDatasource(uniq("ds"), "mysql", Env.TEST, mysqlConfig(), Map.of());
        Resp raw = get(BASE + "/" + direct);
        assertEquals(200, raw.status(), raw.body());
        assertTrue(json(raw).has("updatedBy"), raw.body());
        assertTrue(json(raw).get("updatedBy").isNull(), raw.body());
    }

    @Test
    void testConnectionUsesStoredSecretWhenIdGiven() {
        long id = create(uniq("ds"), RO_PASSWORD);
        Resp r = post(BASE + "/test", Map.of("id", id, "type", "mysql", "env", "test", "config", mysqlConfig(),
                "secrets", Map.of("password", "")));
        assertTrue(json(r).get("ok").asBoolean(), r.body());
        // 不带 id、也不填密码则用不上库里的密码
        Resp noId = post(BASE + "/test", Map.of("type", "mysql", "env", "test", "config", mysqlConfig()));
        assertFalse(json(noId).get("ok").asBoolean(), noId.body());
        // 带 id 但填了新密码时以新密码为准
        Resp bad = post(BASE + "/test", Map.of("id", id, "type", "mysql", "env", "test", "config", mysqlConfig(),
                "secrets", Map.of("password", "not-the-password")));
        assertFalse(json(bad).get("ok").asBoolean(), bad.body());
        // 测试连接不改动库里的数据
        assertEquals(RO_PASSWORD, stored(id).secrets().get("password"));
    }

    @Test
    void testConnectionValidatesRequest() {
        Resp r = post(BASE + "/test", Map.of("type", "mysql", "env", "test", "config", Map.of("username", "u")));
        assertEquals(400, r.status());
        assertEquals(404, post(BASE + "/test", Map.of("id", 99999999, "type", "mysql", "env", "test",
                "config", mysqlConfig())).status());
    }

    @Test
    void changeVisibleToToolsWithoutRestart() {
        String code = uniq("ds");
        String user = uniq("user");
        IssuedToken token = tokens.issue(user, null, null);
        Caller caller = new Caller(token.id(), user);
        long id = create(code, RO_PASSWORD);
        ReadGrants.replace(permissions, token.id(), Set.of(id));

        assertTrue(listed(caller).contains(code));
        DispatchOutcome query = dispatcher.dispatch("sql_query", Map.of("datasource", code, "sql", "SELECT id FROM t"),
                caller, "127.0.0.1");
        assertFalse(query.error(), String.valueOf(query.content()));

        assertEquals(204, post(BASE + "/" + id + "/disable?version=1", null).status());
        assertFalse(listed(caller).contains(code));
        DispatchOutcome gone = dispatcher.dispatch("sql_query", Map.of("datasource", code, "sql", "SELECT 1"),
                caller, "127.0.0.1");
        assertTrue(gone.error());
        assertEquals("数据源 " + code + " 不存在、已停用或无权访问", ((Map<?, ?>) gone.content()).get("error"));
        assertFalse(json(get(BASE + "/" + id)).get("enabled").asBoolean());

        assertEquals(204, post(BASE + "/" + id + "/enable?version=2", null).status());
        assertTrue(listed(caller).contains(code));
    }

    @SuppressWarnings("unchecked")
    private Set<String> listed(Caller caller) {
        DispatchOutcome o = dispatcher.dispatch("list_datasources", Map.of(), caller, "127.0.0.1");
        List<Map<String, Object>> items = (List<Map<String, Object>>) ((Map<String, Object>) o.content()).get("result");
        return items.stream().map(m -> (String) m.get("code")).collect(Collectors.toSet());
    }

    @Test
    void adminLogWrittenWithoutSecrets() {
        String code = uniq("ds");
        long id = create(code, "p@ss");
        assertEquals(200, put(BASE + "/" + id, body(code, mysqlConfig(), Map.of("password", "p@ss-new"))).status());
        assertEquals(204, post(BASE + "/" + id + "/disable?version=2", null).status());
        List<Map<String, Object>> rows = jdbc.sql("SELECT action, admin_username, target_type, detail FROM hub_admin_log "
                + "WHERE target_type = 'DATASOURCE' AND target_id = ? ORDER BY id").param(id).query().listOfRows();
        assertEquals(List.of("DATASOURCE_CREATE", "DATASOURCE_UPDATE", "DATASOURCE_DISABLE"),
                rows.stream().map(m -> (String) m.get("action")).toList());
        for (Map<String, Object> row : rows) {
            assertEquals(adminName, row.get("admin_username"));
            String detail = String.valueOf(row.get("detail"));
            assertFalse(detail.contains("p@ss"), detail);
            assertFalse(detail.contains(RO_PASSWORD), detail);
        }
        JsonNode create = mapper.readTree(String.valueOf(rows.getFirst().get("detail")));
        assertEquals(code, create.get("code").asString());
        assertEquals("已修改", create.get("secrets").get("password").asString());
        assertEquals(RO_USER, create.get("config").get("username").asString());
        JsonNode update = mapper.readTree(String.valueOf(rows.get(1).get("detail")));
        assertEquals("已修改", update.get("secrets").get("password").asString());
    }

    @Test
    void updateLogOmitsUntouchedSecret() {
        String code = uniq("ds");
        long id = create(code, "p@ss");
        put(BASE + "/" + id, body(code, mysqlConfig(), Map.of("password", "")));
        String detail = jdbc.sql("SELECT detail FROM hub_admin_log WHERE action = 'DATASOURCE_UPDATE' AND target_id = ?")
                .param(id).query(String.class).single();
        assertFalse(mapper.readTree(detail).has("secrets"), detail);
    }

    @Test
    void brokenSecretsFlagged() {
        MasterKey other = MasterKey.fromEnv(Base64.getEncoder().encodeToString(new byte[32]));
        var foreign = new DatasourceRepository(jdbc, mapper, new SecretCipher(other));
        long id = foreign.insert(new DatasourceDef(0, uniq("ds"), "n", "mysql", Env.TEST, null, mysqlConfig(),
                Map.of("password", "foreign-secret"), GuardOverrides.none(), true, false, 0));
        try {
            assertTrue(json(get(BASE + "/" + id)).get("needsSecretReentry").asBoolean());
            JsonNode inList = json(get(BASE)).valueStream().filter(n -> n.get("id").asLong() == id).findFirst().orElseThrow();
            assertTrue(inList.get("needsSecretReentry").asBoolean());
        } finally {
            // 解不开的行会让运行时每次刷新都打警告，用完删除
            jdbc.sql("DELETE FROM hub_datasource WHERE id = ?").param(id).update();
        }
        // 好行不受影响
        long good = create(uniq("ds"), "x");
        assertFalse(json(get(BASE + "/" + good)).get("needsSecretReentry").asBoolean());
    }

    @Test
    void listFilters() {
        String q = uniq("flt");
        long a = create(q + "-a", "x");
        Map<String, Object> redis = body(q + "-b", Map.of("nodes", "10.0.0.1:6379"), Map.of());
        redis.put("type", "redis");
        redis.put("env", "prod");
        assertEquals(201, post(BASE, redis).status());
        assertEquals(2, json(get(BASE + "?q=" + q)).size());
        assertEquals(1, json(get(BASE + "?q=" + q + "&type=redis")).size());
        assertEquals(1, json(get(BASE + "?q=" + q + "&env=prod")).size());
        assertEquals(a, json(get(BASE + "?q=" + q.toUpperCase() + "&type=mysql")).get(0).get("id").asLong());
        assertEquals(0, json(get(BASE + "?q=" + q + "&env=dev")).size());
        assertEquals(400, get(BASE + "?env=bogus").status());
    }

    @Test
    void connectorsListedWithFieldSpecs() {
        Resp r = get("/connectors");
        assertEquals(200, r.status());
        // 保持内置连接器顺序，新增数据源对话框默认选中第一个
        assertEquals(List.of("mysql", "redis", "dm", "nacos", "loki", "clickhouse", "kafka", "prometheus", "rocketmq",
                        "tempo", "skywalking", "xxljob"),
                json(r).valueStream().map(n -> n.get("type").asString())
                .filter(t -> !t.equals(FakeConnectorConfig.TYPE)).toList());
        JsonNode mysql = json(r).valueStream().filter(n -> n.get("type").asString().equals("mysql")).findFirst().orElseThrow();
        assertEquals("MySQL", mysql.get("displayName").asString());
        assertEquals("sql", mysql.get("toolGroup").asString());
        JsonNode password = mysql.get("fields").valueStream().filter(f -> f.get("key").asString().equals("password"))
                .findFirst().orElseThrow();
        assertTrue(password.get("secret").asBoolean());
        assertEquals("STRING", password.get("type").asString());
        assertTrue(json(r).valueStream().anyMatch(n -> n.get("type").asString().equals("redis")));
        // 字段带上连接地址和公开标记，没有提示的连接器 notice 为 null
        JsonNode host = mysql.get("fields").valueStream().filter(f -> f.get("key").asString().equals("host"))
                .findFirst().orElseThrow();
        assertTrue(host.get("endpoint").asBoolean());
        assertFalse(host.get("exposed").asBoolean());
        assertTrue(mysql.get("notice").isNull());
        // 按人设名字前缀：Redis 作用在 key 上，Nacos 作用在 dataId 上，SQL 连接器不支持
        Map<String, String> targets = new java.util.HashMap<>();
        json(r).valueStream().forEach(n -> targets.put(n.get("type").asString(),
                n.get("prefixTarget").isNull() ? null : n.get("prefixTarget").asString()));
        assertEquals("key", targets.get("redis"));
        assertEquals("dataId", targets.get("nacos"));
        assertEquals("appName", targets.get("xxljob"));
        var scheduler = json(r).valueStream().filter(n -> "xxljob".equals(n.get("type").asString())).findFirst().orElseThrow();
        assertFalse(scheduler.get("supportsWrite").asBoolean());
        assertTrue("pay_app".matches(scheduler.get("prefixRule").get("allowed").asString()));
        assertEquals(List.of("maxRangeHours", "allowHandleMessage"), scheduler.get("fields").valueStream()
                .filter(f -> f.get("exposed").asBoolean()).map(f -> f.get("key").asString()).toList());
        assertNull(targets.get("mysql"));
        assertNull(targets.get("dm"));
        JsonNode fake = json(r).valueStream().filter(n -> n.get("type").asString().equals(FakeConnectorConfig.TYPE))
                .findFirst().orElseThrow();
        assertEquals(FakeConnectorConfig.NOTICE, fake.get("notice").asString());
        // 达梦连接器经自动配置注册，带固定提示和与 MySQL 同名的字段
        JsonNode dm = json(r).valueStream().filter(n -> n.get("type").asString().equals("dm")).findFirst()
                .orElseThrow();
        assertEquals("达梦", dm.get("displayName").asString());
        assertEquals("sql", dm.get("toolGroup").asString());
        assertEquals("达梦数据源不做执行计划预检，请使用只读账号并控制超时", dm.get("notice").asString());
        assertEquals(List.of("host", "port", "defaultSchema", "allowedSchemas", "username", "password", "jdbcParams"),
                dm.get("fields").valueStream().map(f -> f.get("key").asString()).toList());
        // Nacos 连接器经自动配置注册，命名空间和分组范围公开，地址和账号属于连接地址
        JsonNode nacos = json(r).valueStream().filter(n -> n.get("type").asString().equals("nacos")).findFirst()
                .orElseThrow();
        assertEquals("Nacos", nacos.get("displayName").asString());
        assertEquals("nacos", nacos.get("toolGroup").asString());
        assertEquals(List.of("serverAddr", "contextPath", "version", "namespace", "username", "password",
                "allowedGroups", "extraSecretKeys"), nacos.get("fields").valueStream().map(f -> f.get("key").asString())
                .toList());
        assertEquals(List.of("namespace", "allowedGroups"), nacos.get("fields").valueStream()
                .filter(f -> f.get("exposed").asBoolean()).map(f -> f.get("key").asString()).toList());
        // 只返回对该连接器生效的护栏覆盖项，管理后台按它显示护栏区
        assertEquals(List.of("defaultRows", "maxRows", "timeoutSeconds", "precheck", "fullScanThreshold",
                "maxAffectedRows", "masking", "extraMaskRules"), keysOf(mysql.get("guardOverrideKeys")));
        assertEquals(keysOf(mysql.get("guardOverrideKeys")), keysOf(fake.get("guardOverrideKeys")));
        assertEquals(List.of("defaultRows", "maxRows", "timeoutSeconds", "masking", "extraMaskRules"),
                keysOf(dm.get("guardOverrideKeys")));
        assertEquals(List.of("timeoutSeconds"), keysOf(nacos.get("guardOverrideKeys")));
        JsonNode loki = json(r).valueStream().filter(n -> n.get("type").asString().equals("loki")).findFirst()
                .orElseThrow();
        assertEquals("Loki", loki.get("displayName").asString());
        assertEquals("loki", loki.get("toolGroup").asString());
        for (String type : List.of("loki", "prometheus", "tempo", "skywalking", "xxljob")) {
            JsonNode connector = json(r).valueStream().filter(n -> type.equals(n.get("type").asString()))
                    .findFirst().orElseThrow();
            assertEquals(List.of("defaultRows", "maxRows", "timeoutSeconds", "extraMaskRules"),
                    keysOf(connector.get("guardOverrideKeys")), type);
        }
        assertEquals(List.of("maxRangeHours"), loki.get("fields").valueStream()
                .filter(f -> f.get("exposed").asBoolean()).map(f -> f.get("key").asString()).toList());
        JsonNode ck = json(r).valueStream().filter(n -> n.get("type").asString().equals("clickhouse")).findFirst()
                .orElseThrow();
        assertEquals("ClickHouse", ck.get("displayName").asString());
        assertEquals("sql", ck.get("toolGroup").asString());
        assertTrue(mysql.get("supportsWrite").asBoolean());
        assertFalse(mysql.get("schemaCaseSensitive").asBoolean());
        assertFalse(ck.get("supportsWrite").asBoolean());
        assertTrue(ck.get("schemaCaseSensitive").asBoolean());
        assertEquals(keysOf(dm.get("guardOverrideKeys")), keysOf(ck.get("guardOverrideKeys")));
        assertEquals(List.of("defaultSchema", "allowedSchemas"), ck.get("fields").valueStream()
                .filter(f -> f.get("exposed").asBoolean()).map(f -> f.get("key").asString()).toList());
        JsonNode redis = json(r).valueStream().filter(n -> n.get("type").asString().equals("redis")).findFirst()
                .orElseThrow();
        // Redis 有超时和值的脱敏（按 hash 字段名、JSON 属性名）
        assertEquals(List.of("timeoutSeconds", "masking", "extraMaskRules"), keysOf(redis.get("guardOverrideKeys")));
        JsonNode kafka = json(r).valueStream().filter(n -> "kafka".equals(n.get("type").asString())).findFirst().orElseThrow();
        assertEquals("topic", kafka.get("prefixTarget").asString());
        assertTrue("pay.shop".matches(kafka.path("prefixRule").path("allowed").asString("")));
        assertEquals("^__", kafka.path("prefixRule").path("excluded").asString(""));
        assertTrue(redis.path("prefixRule").isNull());
        assertEquals("kafka", kafka.get("toolGroup").asString());
        assertFalse(kafka.get("supportsWrite").asBoolean());
        assertEquals("false", kafka.get("fields").valueStream().filter(f -> "allowMessageRead".equals(f.get("key").asString()))
                .findFirst().orElseThrow().get("defaultValue").asString());
        JsonNode prom = json(r).valueStream().filter(n -> "prometheus".equals(n.get("type").asString())).findFirst().orElseThrow();
        assertEquals("Prometheus", prom.get("displayName").asString());
        assertEquals("prometheus", prom.get("toolGroup").asString());
        assertFalse(prom.get("supportsWrite").asBoolean());
        assertEquals(List.of("maxRangeHours"), prom.get("fields").valueStream()
                .filter(f -> f.get("exposed").asBoolean()).map(f -> f.get("key").asString()).toList());
        JsonNode mq = json(r).valueStream().filter(n -> "rocketmq".equals(n.get("type").asString())).findFirst().orElseThrow();
        assertEquals("topic", mq.get("prefixTarget").asString());
        var rule = mq.path("prefixRule");
        assertTrue("pay_shop".matches(rule.path("allowed").asString("")));
        assertFalse("pay_REPLY_TOPIC".matches(rule.get("allowed").asString()));
        assertTrue(rule.get("excluded").asString().contains("%RETRY%"));
        assertTrue(keysOf(rule.get("reservedNames")).contains("TBW102"));
        assertTrue(rule.get("message").asString().contains("RocketMQ"));
        assertEquals("rocketmq", mq.get("toolGroup").asString());
        assertFalse(mq.get("supportsWrite").asBoolean());
        assertEquals("false", mq.get("fields").valueStream().filter(f -> "allowMessageRead".equals(f.get("key").asString()))
                .findFirst().orElseThrow().get("defaultValue").asString());
        assertEquals(List.of("secretKey"), mq.get("fields").valueStream()
                .filter(f -> f.get("secret").asBoolean()).map(f -> f.get("key").asString()).toList());
        for (String type : List.of("tempo", "skywalking")) {
            var tracing = json(r).valueStream().filter(n -> type.equals(n.get("type").asString())).findFirst().orElseThrow();
            assertEquals("trace", tracing.get("toolGroup").asString());
            assertFalse(tracing.get("supportsWrite").asBoolean());
            var fields = tracing.get("fields");
            assertEquals(List.of("maxRangeHours"), fields.valueStream().filter(f -> f.get("exposed").asBoolean())
                    .map(f -> f.get("key").asString()).toList());
            assertEquals(List.of("password"), fields.valueStream().filter(f -> f.get("secret").asBoolean())
                    .map(f -> f.get("key").asString()).toList());
            assertTrue(fields.valueStream().anyMatch(f ->
                    (type.equals("tempo") ? "tenantId" : "timeZone").equals(f.get("key").asString())));
        }
    }

    private static List<String> keysOf(JsonNode array) {
        assertTrue(array != null && array.isArray(), String.valueOf(array));
        return array.valueStream().map(JsonNode::asString).toList();
    }

    @Test
    void malformedRequestsAre400() {
        assertEquals(400, post(BASE, "not json").status());
        assertEquals(400, post(BASE, "{}").status());
        assertEquals(400, get(BASE + "/abc").status());
        assertEquals(400, api(HttpMethod.POST, BASE, null).status());
    }
}
