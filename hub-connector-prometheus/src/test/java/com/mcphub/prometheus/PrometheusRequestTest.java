package com.mcphub.prometheus;

import static com.mcphub.prometheus.PrometheusTestSupport.*;
import static com.mcphub.prometheus.PrometheusToolProvider.Operation.*;
import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolUserException;
import com.mcphub.prometheus.PrometheusToolProvider.Operation;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PrometheusRequestTest {
    private static final Instant NOW = Instant.parse("2026-05-20T12:05:00Z");

    private static PrometheusRequest req(Operation op, Map<String, Object> args) {
        return PrometheusRequest.of(op, args, POLICY, 24, NOW);
    }

    @Test
    void readOnlyToolsAndAuditExcludeQueriesAndSelectors() {
        var tools = new PrometheusToolProvider().tools();
        assertEquals(7, tools.size());
        for (var t : tools) {
            assertTrue(t.readOnly());
            assertEquals("prometheus", t.toolGroup());
            assertEquals(false, t.inputSchema().get("additionalProperties"));
            String audit = t.auditText(Map.of("query", "private", "match", List.of("private"), "step", "private",
                    "name", "private", "time", "private", "tenantId", "private", "limit", 5));
            assertFalse(audit.contains("private"));
            assertTrue(audit.contains("limit"));
        }
    }

    @Test
    void instantAndRangeUseEncodedPromqlAndBoundedEvaluation() {
        String query = "sum(rate(http_requests_total{job=\"a&b+服务\"}[5m]))";
        var instant = req(QUERY, Map.of("time", 1700000000.125, "query", query));
        assertEquals("query", instant.path());
        assertFalse(instant.toString().contains("http_requests"));
        String form = URLDecoder.decode(instant.form(), StandardCharsets.UTF_8);
        assertTrue(form.contains("query=" + query));
        assertTrue(form.contains("time=2023-11-14T22:13:20.125Z"));
        assertTrue(form.contains("timeout=5s"));
        var range = req(QUERY_RANGE, Map.of("start", "now-5m", "query", "up", "step", 1.5, "limit", 4));
        String encoded = URLDecoder.decode(range.form(), StandardCharsets.UTF_8);
        assertTrue(encoded.contains("start=2026-05-20T12:00:00Z"));
        assertTrue(encoded.contains("end=2026-05-20T12:05:00Z"));
        assertTrue(encoded.contains("step=1500ms"));
        assertTrue(encoded.contains("limit=5"));
        assertEquals("15s", req(QUERY_RANGE, Map.of("query", "up")).step());
        assertEquals("PROMETHEUS_TIME_RANGE", assertThrows(GuardRejectedException.class,
                () -> req(QUERY_RANGE, Map.of("query", "up", "start", "now-25h"))).rule());
        assertThrows(GuardRejectedException.class, () -> req(LABELS, Map.of("start", "now-2d")));
        assertEquals("PROMETHEUS_STEPS", assertThrows(GuardRejectedException.class, () ->
                req(QUERY_RANGE, Map.of("query", "up", "start", "now-6h", "step", "1s"))).rule());
    }

    @Test
    void fractionalStartCountsBothEndsOfTheMillisecondGrid() {
        String start = "2026-05-20T00:00:00.000500Z";
        var allowed = req(QUERY_RANGE, Map.of("query", "up", "step", "1ms",
                "start", start, "end", "2026-05-20T00:00:10.999999Z"));
        assertEquals(1, allowed.upstreamLimit());
        assertEquals("PROMETHEUS_STEPS", assertThrows(GuardRejectedException.class, () ->
                req(QUERY_RANGE, Map.of("query", "up", "step", "1ms",
                        "start", start, "end", "2026-05-20T00:00:11Z"))).rule());
    }

    @Test
    void seriesBudgetAccountsForEveryPointOnTheMillisecondGrid() {
        var range = req(QUERY_RANGE, Map.of("query", "up", "step", "1ms",
                "start", "2026-05-20T00:00:00.000500Z", "end", "2026-05-20T00:00:00.101Z"));
        assertEquals(196, range.upstreamLimit()); // 每序列 102 点，197 条会超过 20000 点。
    }

    @Test
    void automaticStepUsesTheMillisecondGridButRangeValidationKeepsNanoseconds() {
        String start = "2026-05-20T00:00:00.000500Z";
        assertEquals("2s", req(QUERY_RANGE, Map.of("query", "up",
                "start", start, "end", "2026-05-20T00:01:00.001Z")).step());
        assertEquals("PROMETHEUS_TIME_RANGE", assertThrows(GuardRejectedException.class, () ->
                req(QUERY_RANGE, Map.of("query", "up", "start", start, "end", "2026-05-21T00:00:00.000500001Z"))).rule());
    }

    @Test
    void allTimeFormatsRespectTheSignedNanosecondBoundary() {
        var last = Instant.ofEpochSecond(0, Long.MAX_VALUE);
        String expected = req(QUERY, Map.of("query", "up", "time", last.toString())).form();
        for (Object time : List.of("9223372036.854775807", Long.MAX_VALUE, new java.math.BigDecimal("9223372036.854775807"))) {
            assertEquals(expected, req(QUERY, Map.of("query", "up", "time", time)).form());
        }
        for (Object time : List.of(last.plusNanos(1).toString(), "9223372036.854775808", 9_999_999_999L,
                9_999_999_999_125L, "9999999999.125", "9999-12-31T00:00:00Z")) {
            assertThrows(ToolUserException.class, () -> req(QUERY, Map.of("query", "up", "time", time)));
            assertThrows(ToolUserException.class, () -> req(LABELS, Map.of("end", time)));
        }
    }

    @Test
    void validatesAllInputsBeforeSending() {
        for (Object bad : List.of("0", "-1", "1e9", "1s&other", "2x", true, 0.0001, "100000000000000000h")) {
            assertThrows(ToolUserException.class, () -> req(QUERY_RANGE, Map.of("query", "up", "step", bad)));
        }
        for (String name : List.of("x/y", "../query", "a%2Fb", "x?query=up", "a".repeat(257))) {
            assertThrows(ToolUserException.class, () -> req(LABEL_VALUES, Map.of("name", name)));
        }
        for (Object match : List.of(List.of(), List.of(1), List.of(""), "metric", java.util.Collections.nCopies(11, "up"))) {
            assertThrows(ToolUserException.class, () -> req(SERIES, Map.of("match", match)));
        }
        assertThrows(ToolUserException.class, () -> req(QUERY, Map.of("query", " ")));
        assertThrows(ToolUserException.class, () -> req(QUERY, Map.of("query", "测".repeat(2000))));
        assertThrows(ToolUserException.class, () -> req(QUERY, Map.of("query", "up", "time", "not-time")));
        assertThrows(ToolUserException.class, () -> req(QUERY_RANGE, Map.of("query", "up", "start", "now")));
        assertThrows(ToolUserException.class, () -> req(TARGETS, Map.of("health", "anything")));
        assertThrows(ToolUserException.class, () -> req(ALERTS, Map.of("state", "private")));
    }

    @Test
    void validatesGatewayAndCredentials() {
        var c = new PrometheusConnector();
        assertEquals("https://prom/gateway/api/v1", new PrometheusConnector().apiBase("https://prom/gateway/api/v1/"));
        assertEquals("http://prom:9090/api/v1", new PrometheusConnector().apiBase("http://prom:9090"));
        for (String url : List.of("file:///data", "http://user:private@prom", "http://prom:65536", "https://prom?x=private",
                "http://prom/a/../other", "http://prom/#x", "http://prom/%2f")) {
            var thrown = assertThrows(IllegalArgumentException.class, () -> c.validateConfig(Map.of("baseUrl", url)));
            assertFalse(thrown.getMessage().contains("private"));
        }
        for (String tenant : List.of("x|y", "x\ny", "..", "x,y", "a".repeat(151))) {
            assertThrows(IllegalArgumentException.class, () -> c.validateConfig(Map.of("baseUrl", "http://prom", "tenantId", tenant)));
        }
        for (String max : List.of("0", "745", "13h", "90000000000000")) {
            assertThrows(IllegalArgumentException.class, () -> c.validateConfig(Map.of("baseUrl", "http://prom", "maxRangeHours", max)));
        }
        assertThrows(IllegalArgumentException.class, () -> c.validateSecrets(Map.of("username", "u"), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> c.validateSecrets(Map.of(), Map.of("password", "Bearer secret")));
    }
}
