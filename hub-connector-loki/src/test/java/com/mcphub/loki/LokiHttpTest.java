package com.mcphub.loki;

import static com.mcphub.loki.LokiTestSupport.POLICY;
import static com.mcphub.loki.LokiTestSupport.call;
import static com.mcphub.loki.LokiTestSupport.def;
import static com.mcphub.loki.LokiTestSupport.policy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolUserException;
import com.mcphub.core.monitoring.MonitoringHttp;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class LokiHttpTest {

    private static final String OK = "{\"status\":\"success\",\"data\":[]}";
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicInteger requests = new AtomicInteger();
    private volatile HttpHandler handler = exchange -> respond(exchange, 200, OK);
    private volatile HttpExchange last;
    private HttpServer server;
    private String url;
    private DatasourceDef ds;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                last = exchange;
                handler.handle(exchange);
            }
        });
        server.setExecutor(workers);
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/gateway";
        ds = def(url, Map.of("tenantId", "abc", "maxRangeHours", "2"), Map.of("password", "fixture-token"));
    }

    @AfterEach
    void stop() {
        server.stop(0);
        workers.shutdownNow();
        workers.close();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Test
    void pingUsesTheAuthenticatedLabelsEndpointAndSupportsAllAuthModes() {
        try (var h = new LokiConnector().open(ds, POLICY)) {
            h.ping();
            h.ping();
        }
        assertEquals(2, requests.get());
        assertEquals("GET", last.getRequestMethod());
        assertEquals("/gateway/loki/api/v1/labels", last.getRequestURI().getPath());
        assertEquals("abc", last.getRequestHeaders().getFirst("X-Scope-OrgID"));
        assertEquals("Bearer fixture-token", last.getRequestHeaders().getFirst("Authorization"));

        var basic = def(url, Map.of("username", "user"), Map.of("password", "p:ä ss"));
        call(basic, POLICY, "label_values", Map.of("name", "service_name"));
        assertEquals("/gateway/loki/api/v1/label/service_name/values", last.getRequestURI().getPath());
        String encoded = Base64.getEncoder().encodeToString("user:p:ä ss".getBytes(StandardCharsets.UTF_8));
        assertEquals("Basic " + encoded, last.getRequestHeaders().getFirst("Authorization"));
        assertNull(last.getRequestHeaders().getFirst("X-Scope-OrgID"));

        call(def(url, Map.of(), Map.of()), POLICY, "labels", Map.of());
        assertNull(last.getRequestHeaders().getFirst("Authorization"));
        assertNull(last.getRequestHeaders().getFirst("X-Scope-OrgID"));
    }

    @Test
    void fractionalMetricTimesDoNotLosePrecisionWhenParsedFromJson() {
        handler = exchange -> respond(exchange, 200, """
                {"status":"success","data":{"resultType":"vector","result":[
                    {"metric":{},"value":[1700000000.123456789,"1"]}]}}
                """);
        var value = call(ds, POLICY, "query", Map.of("query", "sum(count_over_time({job=\"abc\"}[5m]))"));
        assertTrue(value.content().toString().contains("2023-11-14T22:13:20.123456789Z"));
    }

    @Test
    void disallowsOverridingTheDatasourceOrItsRangeBeforeAnyHttpCall() {
        for (String key : new String[]{"tenantId", "headers", "url", "path", "method", "authorization"}) {
            assertThrows(ToolUserException.class, () -> call(ds, POLICY, "labels", Map.of(key, "override")));
        }
        assertThrows(GuardRejectedException.class,
                () -> call(ds, POLICY, "labels", Map.of("start", "now-3h")));
        assertEquals(0, requests.get());
    }

    @Test
    void neverFollowsRedirectsOrReturnsErrorBodies() {
        for (int status : new int[]{302, 400, 401, 403, 404, 414, 422, 429, 503}) {
            handler = exchange -> {
                exchange.getResponseHeaders().add("Location", url + "/other");
                respond(exchange, status, "private message: fixture-token");
            };
            var error = assertThrows(RuntimeException.class, () -> call(ds, POLICY, "labels", Map.of()));
            assertFalse(error.getMessage().contains("private") || error.getMessage().contains("fixture-token"));
            assertNull(error.getCause());
        }
        assertEquals(9, requests.get());
        for (String body : new String[]{"<html>fixture-token</html>", OK + OK,
                "{\"status\":\"error\",\"error\":\"fixture-token\"}", "[".repeat(25) + "]".repeat(25)}) {
            handler = exchange -> respond(exchange, 200, body);
            var error = assertThrows(IllegalStateException.class, () -> call(ds, POLICY, "labels", Map.of()));
            assertFalse(error.getMessage().contains("fixture-token"));
            assertNull(error.getCause());
        }
    }

    @Test
    void rejectsOversizedBodiesWithOrWithoutContentLength() {
        for (int length : new int[]{MonitoringHttp.MAX_BODY + 1, 0}) {
            handler = exchange -> {
                exchange.sendResponseHeaders(200, length);
                exchange.getResponseBody().write(new byte[MonitoringHttp.MAX_BODY + 1]);
            };
            var error = assertThrows(ToolUserException.class, () -> call(ds, POLICY, "labels", Map.of()));
            assertTrue(error.getMessage().contains("4 MB"));
        }
    }

    @Test
    @Timeout(10)
    void timeoutAlsoCoversSlowChunkedResponses() {
        CountDownLatch release = new CountDownLatch(1);
        handler = exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            try {
                release.await(8, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        try {
            var error = assertThrows(ToolUserException.class,
                    () -> call(ds, policy(100, 500, 1), "labels", Map.of()));
            assertTrue(error.getMessage().contains("超时"));
            assertEquals(1, requests.get());
        } finally {
            release.countDown();
        }
        handler = exchange -> respond(exchange, 200, OK);
        assertEquals(0, call(ds, POLICY, "labels", Map.of()).rowCount());
    }
}
