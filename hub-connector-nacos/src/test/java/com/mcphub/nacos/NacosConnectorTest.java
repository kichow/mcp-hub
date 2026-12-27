package com.mcphub.nacos;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class NacosConnectorTest {

    private final NacosConnector connector = new NacosConnector();

    private static Set<String> keys(List<FieldSpec> fields, java.util.function.Predicate<FieldSpec> p) {
        return fields.stream().filter(p).map(FieldSpec::key).collect(Collectors.toSet());
    }

    @Test
    void identity() {
        assertEquals("nacos", connector.type());
        assertEquals("Nacos", connector.displayName());
        assertEquals("nacos", connector.toolGroup());
        assertNull(connector.notice());
    }

    @Test
    void onlyTimeoutOverrideApplies() {
        // 行数、预检、脱敏都是 SQL 数据源的护栏，对 Nacos 不生效
        assertEquals(Set.of("timeoutSeconds"), connector.guardOverrideKeys());
    }

    @Test
    void fieldsInDesignOrder() {
        assertEquals(List.of("serverAddr", "contextPath", "version", "namespace", "username", "password",
                        "allowedGroups", "extraSecretKeys"),
                connector.configFields().stream().map(FieldSpec::key).toList());
    }

    @Test
    void endpointExposedAndSecretKeySets() {
        List<FieldSpec> f = connector.configFields();
        // 少标一个连接地址字段，改了它之后旧密码就会被带到新的地址
        assertEquals(Set.of("serverAddr", "contextPath", "version", "username"), keys(f, FieldSpec::endpoint));
        assertEquals(Set.of("namespace", "allowedGroups"), keys(f, FieldSpec::exposed));
        assertEquals(Set.of("password"), keys(f, FieldSpec::secret));
    }

    @Test
    void fieldTypesAndDefaults() {
        Map<String, FieldSpec> f = connector.configFields().stream()
                .collect(Collectors.toMap(FieldSpec::key, x -> x));
        assertTrue(f.get("serverAddr").required());
        assertEquals("/nacos", f.get("contextPath").defaultValue());
        assertEquals(FieldType.SELECT, f.get("version").type());
        assertEquals(List.of("2", "3"), f.get("version").options());
        assertEquals("2", f.get("version").defaultValue());
        assertEquals(FieldType.LIST, f.get("allowedGroups").type());
        assertEquals(FieldType.LIST, f.get("extraSecretKeys").type());
        assertEquals(FieldType.STRING, f.get("password").type());
    }

    @Test
    void basesFromValidatedParts() {
        assertEquals(List.of(URI.create("http://10.0.0.5:8848/nacos")), NacosConnector.bases("10.0.0.5", "/nacos"));
        assertEquals(List.of(URI.create("https://nacos.example.com:443"),
                        URI.create("http://my-nacos-2:9000")),
                NacosConnector.bases(" https://nacos.example.com:443 , HTTP://my-nacos-2:9000 ,", ""));
        assertEquals(List.of(URI.create("http://[::1]:8848/a/b")), NacosConnector.bases("[::1]", "a/b/"));
        assertEquals(List.of(URI.create("http://h:8848/nacos")), NacosConnector.bases("http://h:8848/", "/nacos"));
    }

    @Test
    void rejectsAddressesThatCouldRedirectRequests() {
        for (String bad : List.of("", " , ", "user:pw@h:8848", "http://user:pw@h", "h:8848/x", "h:abc", "h:99999",
                "h:0", "h?x=1", "h#f", "ftp://h", "h:8848:1", "[::1", "h h", "http://", "//h", "h\\x", "h%2f",
                "evil.com。cn", "my_nacos:8848")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> NacosConnector.bases(bad, "/nacos"), bad);
            // 提示不回显填写的值
            if (bad.length() > 3) {
                assertFalse(e.getMessage().contains(bad.trim()), e.getMessage());
            }
        }
    }

    @Test
    void underscoreHostExplained() {
        // JDK 的 HTTP 客户端不接受带下划线的主机名，保存时就要说明
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> NacosConnector.bases("nacos_1:8848", "/nacos"));
        assertTrue(e.getMessage().contains("下划线"), e.getMessage());
        assertFalse(e.getMessage().contains("nacos_1"), e.getMessage());
    }

    @Test
    void rejectsBadContextPath() {
        for (String bad : List.of("/na cos", "/nacos?x", "/a/../b", "/./a", "//a", "/a#b", "/%2e%2e", "@h")) {
            assertThrows(IllegalArgumentException.class, () -> NacosConnector.bases("h", bad), bad);
        }
    }

    @Test
    void openValidatesVersionAndRegexWithoutConnecting() {
        Map<String, String> cfg = new HashMap<>(Map.of("serverAddr", "127.0.0.1:1", "version", "4"));
        assertThrows(IllegalArgumentException.class, () -> open(cfg));
        cfg.put("version", "3");
        cfg.put("extraSecretKeys", "ok,(unclosed");
        assertThrows(IllegalArgumentException.class, () -> open(cfg));
        cfg.remove("extraSecretKeys");
        // 打开不连服务端，不可达的地址也能打开
        assertDoesNotThrow(() -> open(cfg).close());
        cfg.remove("version");
        assertDoesNotThrow(() -> open(cfg).close());
    }

    @Test
    void rootContextPathIsSlashNotEmpty() throws Exception {
        // 通用保存把空值当未填，读到 null 会回落成 /nacos；根路径要填 /，提示也这么写
        FieldSpec f = connector.configFields().stream().filter(x -> x.key().equals("contextPath")).findFirst()
                .orElseThrow();
        assertTrue(f.hint().contains("填 /"), f.hint());
        assertFalse(f.hint().contains("留空"), f.hint());
        assertEquals(List.of(URI.create("http://h:8848")), NacosConnector.bases("h", "/"));

        List<String> paths = new java.util.concurrent.CopyOnWriteArrayList<>();
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            paths.add(ex.getRequestURI().getPath());
            byte[] b = "{\"totalCount\":0,\"pageItems\":[]}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        server.start();
        try {
            Map<String, String> cfg = new HashMap<>(Map.of("serverAddr",
                    "127.0.0.1:" + server.getAddress().getPort(), "contextPath", "/"));
            try (NacosHandle h = open(cfg)) {
                h.ping();
            }
        } finally {
            server.stop(0);
        }
        assertEquals(List.of("/v1/cs/configs"), paths);
    }

    private NacosHandle open(Map<String, String> cfg) {
        DatasourceDef def = new DatasourceDef(1, "n", "n", "nacos", Env.TEST, null, cfg, Map.of(),
                GuardOverrides.none(), true, false, 1);
        GuardPolicy policy = GuardPolicy.resolve(new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024,
                List.of(), 8L * 1024 * 1024, null), GuardOverrides.none(), Env.TEST, "nacos");
        return (NacosHandle) connector.open(def, policy);
    }
}
