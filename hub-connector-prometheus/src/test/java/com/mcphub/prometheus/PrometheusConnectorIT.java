package com.mcphub.prometheus;

import static com.mcphub.prometheus.PrometheusTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.ConnectorContractTest;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolUserException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;

@Testcontainers
class PrometheusConnectorIT extends ConnectorContractTest {
    private static final String CONFIG = """
            global:
              scrape_interval: 1s
              scrape_timeout: 1s
              evaluation_interval: 1s
            scrape_configs:
              - job_name: hub-test
                static_configs:
                  - targets: ['127.0.0.1:9090']
            rule_files: ['/etc/prometheus/rules.yml']
            """;
    private static final String RULES = """
            groups:
              - name: demo
                rules:
                  - alert: FixtureAlert
                    expr: vector(1)
                    annotations:
                      message: private-message
            """;

    @Container
    static final GenericContainer<?> PROM = new GenericContainer<>("prom/prometheus:v3.5.1")
            .withExposedPorts(9090)
            .withCopyToContainer(Transferable.of(CONFIG, 0644), "/etc/prometheus/prometheus.yml")
            .withCopyToContainer(Transferable.of(RULES, 0644), "/etc/prometheus/rules.yml")
            .waitingFor(Wait.forHttp("/-/ready").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(2)));

    @Override
    protected PrometheusConnector connector() {
        return new PrometheusConnector();
    }

    @Override
    protected DatasourceDef reachableDef() {
        return def("http://" + PROM.getHost() + ":" + PROM.getMappedPort(9090), Map.of(), Map.of());
    }

    @Override
    protected DatasourceDef unreachableDef() {
        return def("http://127.0.0.1:1", Map.of(), Map.of());
    }

    private JsonNode query(String op, Map<String, Object> params) {
        var reply = call(reachableDef(), POLICY, op, params);
        JsonNode content = JSON.valueToTree(reply.content());
        assertEquals(reply.rowCount(), content.get("items").size());
        return content;
    }

    @Test
    void instantAndRangePreserveSampleSemantics() {
        var vector = query("query", Map.of("query", "vector(2)"));
        assertEquals("vector", vector.get("resultType").asString());
        assertEquals("2", vector.get("items").get(0).get("value").asString());
        var scalar = query("query", Map.of("query", "0/0"));
        assertEquals("NaN", scalar.get("items").get(0).get("value").asString());
        var params = Map.<String, Object>of("query", "vector(7)", "step", "1m", "start", "now-3m");
        var range = query("query_range", params);
        assertEquals("matrix", range.get("resultType").asString());
        assertEquals(4, range.get("items").size());
        assertFalse(range.get("truncated").asBoolean());
        assertThrows(ToolUserException.class, () -> query("query", Map.of("query", "invalid(")));
    }

    @Test
    void rangeUsesAnInclusiveMillisecondGridForFractionalStarts() {
        String start = "2026-05-20T00:00:00.000500Z";
        var samples = query("query_range", Map.of("query", "vector(1)", "step", "1ms",
                "start", start, "end", "2026-05-20T00:00:00.101Z")).get("items");
        assertEquals(102, samples.size());
        assertEquals("2026-05-20T00:00:00Z", samples.get(0).get("timestamp").asString());
        assertEquals("2026-05-20T00:00:00.101Z", samples.get(101).get("timestamp").asString());
        assertEquals("PROMETHEUS_STEPS", assertThrows(GuardRejectedException.class, () ->
                query("query_range", Map.of("query", "vector(1)", "step", "1ms",
                        "start", start, "end", "2026-05-20T00:00:11Z"))).rule());
    }

    @Test
    void sparseSamplesAndTimesNearTheNanosecondLimitAreNotSilentlyMisreported() {
        var sparse = call(reachableDef(), POLICY, "query_range", Map.of(
                "query", "vector(time()) % 3600 < 1", "start", "now-90m", "step", "500ms"));
        assertTrue(sparse.rowCount() > 0 && sparse.rowCount() < 10);
        assertTrue(sparse.warnings().stream().anyMatch(w -> w.contains("序列上限")));
        var result = query("query", Map.of("query", "vector(7)", "time", "9223372036.125"));
        assertEquals("2262-04-11T23:47:16.125Z", result.get("items").get(0).get("timestamp").asString());
        assertThrows(ToolUserException.class, () -> query("query", Map.of("query", "vector(7)", "time", "9999999999.125")));
    }

    @Test
    void realScrapeDiscoveryAlertsAndStatus() throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < until && (query("query", Map.of("query", "up")).get("items").isEmpty()
                || query("alerts", Map.of()).get("items").isEmpty())) {
            Thread.sleep(250);
        }
        var match = Map.<String, Object>of("match", List.of("up{job=\"hub-test\"}"));
        assertTrue(query("labels", match).get("items").toString().contains("instance"));
        var values = query("label_values", Map.of("name", "job", "match", List.of("up")));
        assertEquals("hub-test", values.get("items").get(0).asString());
        assertEquals(1, query("series", match).get("items").size());
        var target = query("targets", Map.of("health", "up"));
        assertEquals(1, target.get("items").size());
        assertFalse(target.toString().contains("scrapeUrl"));
        var alerts = query("alerts", Map.of("state", "firing"));
        assertTrue(alerts.get("items").toString().contains("FixtureAlert"));
        assertFalse(alerts.toString().contains("private-message"));
    }
}
