package com.mcphub.nacos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.mcphub.core.ToolUserException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 2.x 实例查询的纵深防御：服务端返回的服务或实例不属于所查分组时不返回。
 */
class NacosV2ApiTest {

    private HttpServer server;
    private volatile String serviceGroup = "DEFAULT_GROUP";
    private volatile String instanceService = "DEFAULT_GROUP@@svc";
    // 配置接口收到的查询串
    private final java.util.List<String> configQueries = new java.util.concurrent.CopyOnWriteArrayList<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/nacos/v1/ns/catalog/service", ex -> respond(ex,
                "{\"service\":{\"name\":\"svc\",\"groupName\":\"" + serviceGroup + "\"},"
                        + "\"clusters\":[{\"name\":\"DEFAULT\"}]}"));
        server.createContext("/nacos/v1/ns/catalog/instances", ex -> respond(ex,
                "{\"list\":[{\"ip\":\"10.0.0.1\",\"port\":80,\"weight\":1.0,\"healthy\":true,\"enabled\":true,"
                        + "\"ephemeral\":true,\"clusterName\":\"DEFAULT\",\"serviceName\":\"" + instanceService
                        + "\",\"metadata\":{}}],\"count\":1}"));
        server.createContext("/nacos/v1/cs/configs", ex -> {
            configQueries.add(ex.getRequestURI().getRawQuery());
            respond(ex, ex.getRequestURI().getRawQuery().contains("pageNo")
                    ? "{\"totalCount\":0,\"pageItems\":[]}" : "k=v");
        });
        server.createContext("/nacos/v3/admin/cs/config/list", ex -> {
            configQueries.add(ex.getRequestURI().getRawQuery());
            respond(ex, "{\"code\":0,\"data\":{\"totalCount\":0,\"pageItems\":[]}}");
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static void respond(HttpExchange ex, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(200, b.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(b);
        }
    }

    private NacosV2Api api() {
        return new NacosV2Api(new NacosHttp(List.of(URI.create("http://127.0.0.1:" + server.getAddress().getPort()
                + "/nacos")), null, null, "/v1/auth/login", 5), "");
    }

    private String base() {
        return "127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void b6PublicNamespaceIsTheDefaultNamespaceOnV2() {
        var http = new NacosHttp(List.of(URI.create("http://" + base() + "/nacos")), null, null, "/v1/auth/login", 5);
        var api = new NacosV2Api(http, "public");
        api.listConfigs(null, null, 1, 10);
        api.getConfig("a", "DEFAULT_GROUP");
        // 2.x 的默认命名空间在库里是空串，按 public 查列表会是空的
        for (String q : configQueries) {
            org.junit.jupiter.api.Assertions.assertTrue(q.contains("tenant=&") || q.endsWith("tenant="), q);
        }
    }

    @Test
    void b6TestConnectionAlsoNormalizesPublic() {
        var def = new com.mcphub.core.DatasourceDef(1, "n", "n", "nacos", com.mcphub.core.Env.TEST, null,
                java.util.Map.of("serverAddr", base(), "version", "2", "namespace", "public"), java.util.Map.of(),
                com.mcphub.core.GuardOverrides.none(), true, false, 1);
        var policy = new com.mcphub.core.GuardPolicy(200, 1000, 5, com.mcphub.core.PrecheckMode.OFF, 100000L, 1000,
                2000, 256 * 1024, true, List.of());
        try (var h = new NacosConnector().open(def, policy)) {
            h.ping();
        }
        assertEquals(1, configQueries.size());
        org.junit.jupiter.api.Assertions.assertTrue(configQueries.getFirst().contains("tenant=&"),
                configQueries.getFirst());
    }

    @Test
    void b6V3KeepsPublic() {
        var http = new NacosHttp(List.of(URI.create("http://" + base() + "/nacos")), null, null,
                "/v3/auth/user/login", 5);
        new NacosV3Api(http, "public").listConfigs(null, null, 1, 10);
        org.junit.jupiter.api.Assertions.assertTrue(configQueries.getFirst().contains("namespaceId=public"),
                configQueries.getFirst());
    }

    @Test
    void matchingGroupReturnsInstances() {
        assertEquals("10.0.0.1", api().listInstances("svc", "DEFAULT_GROUP").getFirst().ip());
    }

    @Test
    void serviceFromOtherGroupIsGenericError() {
        serviceGroup = "OTHER_GROUP";
        RuntimeException e = assertThrows(RuntimeException.class, () -> api().listInstances("svc", "DEFAULT_GROUP"));
        assertFalse(e instanceof ToolUserException, e.toString());
    }

    @Test
    void instanceFromOtherServiceIsGenericError() {
        instanceService = "OTHER_GROUP@@svc";
        RuntimeException e = assertThrows(RuntimeException.class, () -> api().listInstances("svc", "DEFAULT_GROUP"));
        assertFalse(e instanceof ToolUserException, e.toString());
    }
}
