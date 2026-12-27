package com.mcphub.prometheus;

import static com.mcphub.prometheus.PrometheusTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolUserException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PrometheusHttpTest {
    private HttpServer gateway;
    private String url;
    private DatasourceDef ds;
    private final AtomicInteger requests = new AtomicInteger();
    private volatile String body = "{\"status\":\"success\",\"data\":[]}";
    private volatile String authorization, tenant, method, uri, form;
    private volatile int status = 200;

    @BeforeEach
    void start() throws Exception {
        gateway = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        gateway.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                uri = exchange.getRequestURI().toString();
                method = exchange.getRequestMethod();
                authorization = exchange.getRequestHeaders().getFirst("Authorization");
                tenant = exchange.getRequestHeaders().getFirst("X-Scope-OrgID");
                form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Location", url + "/other");
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        gateway.start();
        url = "http://127.0.0.1:" + gateway.getAddress().getPort() + "/gw";
        ds = def(url, Map.of("tenantId", "t1", "maxRangeHours", "1"), Map.of("password", "test-token"));
    }

    @AfterEach
    void stop() {
        gateway.stop(0);
    }

    @Test
    void pingTestsTheQueryRouteAndCredentials() {
        body = """
                {"status":"success","data":{"resultType":"vector","result":[{"metric":{},"value":[1700000000.125,"1"]}]}}
                """;
        try (var handle = new PrometheusConnector().open(ds, POLICY)) {
            handle.ping();
        }
        assertEquals("POST", method);
        assertEquals("/gw/api/v1/query", uri);
        assertEquals("Bearer test-token", authorization);
        assertEquals("t1", tenant);
        assertTrue(form.contains("query=vector%281%29"));
        body = "{\"status\":\"success\",\"data\":[\"web\"]}";
        call(def(url, Map.of("username", "reader"), Map.of("password", "p: ä")), POLICY, "label_values",
                Map.of("name", "job", "match", List.of("up", "go_info")));
        assertEquals("GET", method);
        assertTrue(uri.startsWith("/gw/api/v1/label/job/values?"));
        assertTrue(uri.contains("match%5B%5D=up&match%5B%5D=go_info"));
        assertEquals("Basic " + Base64.getEncoder().encodeToString("reader:p: ä".getBytes(StandardCharsets.UTF_8)), authorization);
        assertNull(tenant);
        call(def(url, Map.of(), Map.of()), POLICY, "labels", Map.of());
        assertNull(authorization);
        assertNull(tenant);
    }

    @Test
    void rejectsEndpointOverridesAndDoesNotRevealUpstreamErrors() {
        for (String key : List.of("tenantId", "headers", "baseUrl", "method", "timeout", "path")) {
            assertThrows(ToolUserException.class, () -> call(ds, POLICY, "query", Map.of("query", "up", key, "x")));
        }
        assertThrows(GuardRejectedException.class, () -> call(ds, POLICY, "query_range", Map.of("query", "up", "start", "now-3h")));
        assertEquals(0, requests.get());
        body = "{\"status\":\"error\",\"error\":\"private-error\"}";
        for (int code : List.of(200, 302, 401, 403, 422, 429, 500)) {
            status = code;
            var ex = assertThrows(RuntimeException.class, () -> call(ds, POLICY, "query", Map.of("query", "private-query")));
            assertFalse(ex.getMessage().contains("private"));
            assertNull(ex.getCause());
        }
        assertEquals(7, requests.get());
    }
}
