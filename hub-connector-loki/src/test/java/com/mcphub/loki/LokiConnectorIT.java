package com.mcphub.loki;

import static com.mcphub.loki.LokiTestSupport.POLICY;
import static com.mcphub.loki.LokiTestSupport.def;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.ConnectorContractTest;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.ToolUserException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;

/** 仅在隔离容器里用写接口准备样本。产品代码没有写接口。 */
@Testcontainers
class LokiConnectorIT extends ConnectorContractTest {

    private static final String TENANT = "hub-test";
    private static final String SELECTOR = "{job=\"checkout\"}";

    @Container
    static final GenericContainer<?> LOKI = new GenericContainer<>("grafana/loki:3.7.11")
            .withCommand("-config.file=/etc/loki/local-config.yaml", "-auth.enabled=true",
                    "-ingester.min-ready-duration=0s", "-reporting.enabled=false")
            .withExposedPorts(3100)
            .waitingFor(Wait.forHttp("/ready").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(2)));

    private static String url() {
        return "http://" + LOKI.getHost() + ":" + LOKI.getMappedPort(3100);
    }

    @BeforeAll
    static void addLogs() throws Exception {
        long t = Instant.now().minusSeconds(90).getEpochSecond() * 1_000_000_000L;
        Map<?, ?> streamA = Map.of("stream", Map.of("job", "checkout", "node", "a"),
                "values", List.of(List.of(String.valueOf(t), "first"),
                        List.of(String.valueOf(t + 2), "ERROR third")));
        Map<?, ?> streamB = Map.of("stream", Map.of("job", "checkout", "node", "b"),
                "values", List.of(List.of(String.valueOf(t + 1), "password=hidden-in-fixture")));
        String body = LokiTestSupport.JSON.writeValueAsString(Map.of("streams", List.of(streamA, streamB)));
        var request = HttpRequest.newBuilder(URI.create(url() + "/loki/api/v1/push"))
                .header("X-Scope-OrgID", TENANT).header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(204, response.statusCode(), response.body());
        }
    }

    @Override
    protected LokiConnector connector() {
        return new LokiConnector();
    }

    @Override
    protected DatasourceDef reachableDef() {
        return def(url(), Map.of("tenantId", TENANT), Map.of());
    }

    @Override
    protected DatasourceDef unreachableDef() {
        return def("http://127.0.0.1:1", Map.of(), Map.of());
    }

    private JsonNode call(String name, Map<String, Object> args) {
        return LokiTestSupport.JSON.valueToTree(LokiTestSupport.call(reachableDef(), POLICY, name, args).content());
    }

    @Test
    void discoversLabelsValuesAndStreams() {
        assertTrue(call("labels", Map.of()).get("items").toString().contains("\"job\""));
        assertEquals("[\"checkout\"]", call("label_values", Map.of("name", "job", "query", SELECTOR))
                .get("items").toString());
        assertEquals(2, call("series", Map.of("match", List.of(SELECTOR))).get("items").size());
    }

    @Test
    void discoveryHandlesEmptyAndMultipleSelectors() {
        String missing = "{job=\"missing\"}";
        assertEquals(0, call("labels", Map.of("query", missing)).get("items").size());
        assertEquals(0, call("label_values", Map.of("name", "job", "query", missing)).get("items").size());
        assertEquals(0, call("series", Map.of("match", List.of(missing))).get("items").size());
        var streams = call("series", Map.of("match", List.of("{node=\"a\"}", "{node=\"b\"}")));
        assertEquals(2, streams.get("items").size());
    }

    @Test
    void ordersLogsAcrossStreamsAndPreservesNanoseconds() {
        var rows = call("query_range", Map.of("query", SELECTOR)).get("items");
        assertEquals(3, rows.size(), rows.toString());
        assertEquals("ERROR third", rows.get(0).get("line").asString());
        assertEquals("******", rows.get(1).get("line").asString());
        assertFalse(rows.toString().contains("hidden-in-fixture"));
        assertEquals("first", rows.get(2).get("line").asString());
        assertEquals(2, rows.get(0).get("timestampNs").asLong() - rows.get(2).get("timestampNs").asLong());
        assertEquals("first", call("query_range", Map.of("query", SELECTOR, "direction", "forward", "limit", 1))
                .get("items").get(0).get("line").asString());
        assertEquals(1, call("query_range", Map.of("query", SELECTOR + " |= \"ERROR\"", "start", "now-5m"))
                .get("items").size());
    }

    @Test
    void instantAndRangeMetricsAndIndexStats() {
        String query = "sum(count_over_time(" + SELECTOR + "[10m]))";
        var vector = call("query", Map.of("query", query));
        assertEquals("vector", vector.get("resultType").asString());
        assertEquals("3", vector.get("items").get(0).get("value").asString());
        var matrix = call("query_range", Map.of("query", query, "start", "now-2m", "step", "30s"));
        assertEquals("matrix", matrix.get("resultType").asString());
        assertFalse(matrix.get("items").isEmpty());
        var stats = call("index_stats", Map.of("query", SELECTOR));
        assertTrue(stats.has("streams") && stats.has("chunks") && stats.has("entries") && stats.has("bytes"));
    }

    @Test
    void tenantIsRequiredAndIsolated() {
        try (var handle = connector().open(def(url(), Map.of(), Map.of()), POLICY)) {
            assertTrue(assertThrows(IllegalStateException.class, handle::ping).getMessage().contains("401"));
        }
        var other = def(url(), Map.of("tenantId", "other"), Map.of());
        assertEquals(0, LokiTestSupport.call(other, POLICY, "query_range", Map.of("query", SELECTOR)).rowCount());
        assertThrows(ToolUserException.class, () -> call("query", Map.of("query", SELECTOR)));
    }
}
