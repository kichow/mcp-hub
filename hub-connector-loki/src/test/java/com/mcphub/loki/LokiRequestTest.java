package com.mcphub.loki;

import static com.mcphub.loki.LokiTestSupport.POLICY;
import static com.mcphub.loki.LokiTestSupport.tool;
import static com.mcphub.loki.LokiToolProvider.Operation.INDEX_STATS;
import static com.mcphub.loki.LokiToolProvider.Operation.LABELS;
import static com.mcphub.loki.LokiToolProvider.Operation.LABEL_VALUES;
import static com.mcphub.loki.LokiToolProvider.Operation.QUERY;
import static com.mcphub.loki.LokiToolProvider.Operation.QUERY_RANGE;
import static com.mcphub.loki.LokiToolProvider.Operation.SERIES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolUserException;
import com.mcphub.loki.LokiToolProvider.Operation;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LokiRequestTest {

    private static final Instant NOW = Instant.ofEpochSecond(1_700_000_000, 123456789);
    private static final String EXPR = "{app=\"api\"}";

    private static LokiRequest request(Operation op, Map<String, Object> args) {
        return LokiRequest.of(op, args, POLICY, 24, NOW);
    }

    @Test
    void normalizesGatewayPrefixesWithoutMistakingHostForPath() {
        assertEquals("http://loki/loki/api/v1", new LokiConnector().apiBase("http://loki/"));
        assertEquals("http://[::1]:3100/loki/api/v1", new LokiConnector().apiBase("http://[::1]:3100"));
        for (String suffix : List.of("", "/", "/loki", "/loki/", "/loki/api/v1", "/loki/api/v1/")) {
            assertEquals("https://logs.example.com/gw/loki/api/v1",
                    new LokiConnector().apiBase("https://logs.example.com/gw" + suffix));
        }
        for (String url : List.of("", "file:///local", "http://", "http://logs:0", "http://logs:65536",
                "http://logs/#bad", "https://user:sensitive@logs", "http://logs/?key=sensitive",
                "https://logs/gw/../path", "http://logs/%2f", "http://logs:")) {
            var e = assertThrows(IllegalArgumentException.class, () -> new LokiConnector().apiBase(url), url);
            assertFalse(e.getMessage().contains("sensitive"));
        }
    }

    @Test
    void rejectsInvalidTenantsCredentialsAndRangeSettings() {
        var connector = new LokiConnector();
        for (String tenant : List.of(".", "..", "a|b", "a\r\nb", "a b", "a".repeat(151))) {
            assertThrows(IllegalArgumentException.class,
                    () -> connector.validateConfig(Map.of("baseUrl", "https://logs", "tenantId", tenant)));
        }
        for (String hours : List.of("0", "745", "12.5", "1d", "-1", "10000000000000")) {
            assertThrows(IllegalArgumentException.class,
                    () -> connector.validateConfig(Map.of("baseUrl", "https://logs", "maxRangeHours", hours)));
        }
        assertThrows(IllegalArgumentException.class,
                () -> connector.validateConfig(Map.of("baseUrl", "https://logs", "username", "user:x")));
        assertThrows(IllegalArgumentException.class, () -> connector.validateSecrets(Map.of("username", "u"), Map.of()));
        for (String secret : List.of("Bearer abc", "abc\nxyz", "x y")) {
            assertThrows(IllegalArgumentException.class,
                    () -> connector.validateSecrets(Map.of(), Map.of("password", secret)));
        }
    }

    @Test
    void relativeAndAbsoluteTimesShareAnAnchorAndPreserveNanoseconds() {
        assertEquals("labels?start=1699996400123456789&end=1700000000123456789",
                request(LABELS, Map.of()).path());
        assertEquals("labels?start=1699995500123456789&end=1699999100123456789",
                request(LABELS, Map.of("end", "now-15m")).path());
        assertTrue(request(LABELS, Map.of("start", "now-1d", "end", "now"))
                .path().contains("start=1699913600123456789"));
        for (Object t : List.of(1700000000L, "1700000000000", 1700000000000000L, "1700000000000000000",
                "2023-11-15T06:13:20+08:00")) {
            assertTrue(request(QUERY, Map.of("query", EXPR, "time", t)).path().endsWith("&time=1700000000000000000"));
        }
        assertTrue(request(QUERY, Map.of("query", EXPR, "time", "2023-11-14T22:13:20.123456789Z"))
                .path().endsWith("&time=1700000000123456789"));
    }

    @Test
    void rejectsBadRangesAndOverflowBeforeQuerying() {
        var denied = assertThrows(GuardRejectedException.class,
                () -> request(INDEX_STATS, Map.of("query", EXPR, "start", "now-25h")));
        assertEquals("LOKI_TIME_RANGE", denied.rule());
        assertThrows(ToolUserException.class, () -> request(LABELS, Map.of("end", Instant.MIN.toString())));
        for (String s : List.of("now", "now+1h", "2023-09-01", "9999999999999999999", "17000000000", "now-0h")) {
            assertThrows(ToolUserException.class, () -> request(LABELS, Map.of("start", s)));
        }
        for (String t : List.of("1969-12-31T23:59:59Z", "2300-01-01T00:00:00Z", "now-99999999w")) {
            assertThrows(ToolUserException.class, () -> request(QUERY, Map.of("query", "1", "time", t)));
        }
    }

    @Test
    void encodesSelectorsAsValuesAndKeepsQueriesOutOfDiagnostics() {
        String expression = EXPR + " |= \"用户&limit=9+#\"";
        var req = request(QUERY_RANGE, Map.of("query", expression, "limit", 2001, "interval", 0.5, "step", "1m"));
        assertTrue(req.path().contains("%E7%94%A8%E6%88%B7%26limit%3D9%2B%23"));
        assertTrue(req.path().endsWith("&direction=backward&limit=1000&step=1m&interval=0.5"));
        assertTrue(req.clamped());
        assertFalse(req.toString().contains("limit%3D9"));
        assertTrue(request(SERIES, Map.of("match", List.of(EXPR, EXPR)))
                .path().startsWith("series?match%5B%5D=%7Bapp%3D%22api%22%7D&match%5B%5D="));
        String audit = tool("query_range").auditText(Map.of("query", expression, "tenantId", "private",
                "start", "now-1h", "end", "private", "limit", 17));
        assertTrue(audit.contains("queryChars") && audit.contains("now-1h") && audit.contains("17"));
        assertFalse(audit.contains("用户") || audit.contains("private"));
        String series = tool("series").auditText(Map.of("match", List.of(EXPR)));
        assertTrue(series.contains("selectorCount"));
        assertFalse(series.contains("app"));
    }

    @Test
    void validatesOperationSpecificArguments() {
        for (Object name : List.of("../push", "/values", "a:b", "1name", "a".repeat(257), List.of("name"))) {
            assertThrows(ToolUserException.class, () -> request(LABEL_VALUES, Map.of("name", name)));
        }
        for (Object match : List.of(EXPR, List.of(), List.of(1), Collections.nCopies(11, EXPR))) {
            assertThrows(ToolUserException.class, () -> request(SERIES, Map.of("match", match)));
        }
        for (Object limit : List.of(0, -1, 1.1, 2147483648L, "1e5", true)) {
            assertThrows(ToolUserException.class, () -> request(LABELS, Map.of("limit", limit)));
        }
        for (Object step : List.of("0s", "0.0", "2x", -1, true)) {
            assertThrows(ToolUserException.class, () -> request(QUERY_RANGE, Map.of("query", EXPR, "step", step)));
        }
        assertThrows(ToolUserException.class, () -> request(QUERY_RANGE, Map.of("query", EXPR, "direction", "other")));
        assertThrows(ToolUserException.class, () -> request(INDEX_STATS, Map.of()));
        assertThrows(ToolUserException.class, () -> request(QUERY, Map.of("query", " ")));
        assertThrows(ToolUserException.class, () -> request(QUERY, Map.of("query", "日".repeat(2000))));
    }
}
