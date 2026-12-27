package com.mcphub.loki;

import static com.mcphub.loki.LokiTestSupport.JSON;
import static com.mcphub.loki.LokiTestSupport.POLICY;
import static com.mcphub.loki.LokiTestSupport.policy;
import static com.mcphub.loki.LokiToolProvider.Operation.INDEX_STATS;
import static com.mcphub.loki.LokiToolProvider.Operation.LABELS;
import static com.mcphub.loki.LokiToolProvider.Operation.LABEL_VALUES;
import static com.mcphub.loki.LokiToolProvider.Operation.QUERY_RANGE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.SensitiveText;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import com.mcphub.loki.LokiToolProvider.Operation;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class LokiResultTest {

    private static final Map<String, Object> SELECTOR = Map.of("query", "{job=\"web\"}");

    private static ToolResult read(Operation op, Map<String, Object> args, GuardPolicy policy, String body) {
        var req = LokiRequest.of(op, args, policy, 24, Instant.now());
        return new LokiResult(req, policy, new SensitiveText(policy)).read(JSON.readTree(body));
    }

    @Test
    void sensitiveTextIsDetectedBeforeTruncationAndInLabelLookups() {
        var redactor = new SensitiveText(POLICY);
        for (String line : List.of("request password = value with spaces", "{\"apiKey\":\"secret\"}",
                "session_id: 'something'", "Authorization: Bearer access", "Basic YTpi",
                "https://someone:pass@host", "cookie=session", "-----BEGIN RSA PRIVATE KEY-----",
                "eyJh.eyJi.abcd", "{\"nested\":\"{\\\"passwd\\\":\\\"private\\\"}\"}")) {
            assertEquals("******", redactor.clean(null, line), line);
        }
        assertEquals("authentication failed", redactor.clean(null, "authentication failed"));
        String body = "{\"status\":\"success\",\"data\":[\"private\"]}";
        var labels = read(LABEL_VALUES, Map.of("name", "access_token"), POLICY, body);
        assertFalse(labels.content().toString().contains("private"));
        assertTrue(labels.warnings().stream().anyMatch(w -> w.contains("脱敏")));
    }

    @Test
    void masksExtractedLabelsAndMetadataAndOnlyReturnsWhitelistedFields() {
        var policy = new GuardPolicy(10, 20, 5, PrecheckMode.OFF, 1, 1, 2000, 4096, true,
                List.of(new MaskRule("email", MaskStrategy.EMAIL)));
        String body = """
                {"status":"success","data":{"resultType":"streams","stats":{"secret":"private"},"result":[
                  {"stream":{"job":"orders","email":"private@example.org","api_key":"private"},
                   "values":[["1700000000123456789","hello",{"trace_id":"trace-x","authorization":"private"}]]}
                ]}}
                """;
        var result = read(QUERY_RANGE, SELECTOR, policy, body);
        assertEquals(1, result.rowCount());
        assertFalse(result.content().toString().contains("private"));
        JsonNode item = JSON.valueToTree(result.content()).get("items").get(0);
        assertEquals("2023-11-14T22:13:20.123456789Z", item.get("time").asString());
        assertEquals("***@example.org", item.get("labels").get("email").asString());
        assertEquals("trace-x", item.get("metadata").get("trace_id").asString());
        assertEquals("******", item.get("metadata").get("authorization").asString());
    }

    @Test
    void measuresUtf8BytesIncludesJsonFramingAndTruncatesByCodePoint() {
        String body = "{\"status\":\"success\",\"data\":[\"😀订单\",\"处理完成\"]}";
        var first = read(LABELS, Map.of("limit", 1), POLICY, body);
        assertTrue(JSON.valueToTree(first.content()).get("truncated").asBoolean());
        int size = JSON.writeValueAsBytes(first.content()).length;
        var byBytes = read(LABELS, Map.of(), policy(100, size + 1, 5), body);
        assertEquals(first.content(), byBytes.content());
        assertThrows(ToolUserException.class, () -> read(LABELS, Map.of(), policy(100, size - 1, 5), body));
        var clipped = read(LABELS, Map.of("limit", 5000), policy(2, 512, 5), body);
        assertEquals(2, clipped.rowCount());
        assertTrue(clipped.content().toString().contains("😀订…(共 3 字符)"));
        assertTrue(clipped.warnings().stream().anyMatch(w -> w.contains("1000")));
    }

    @Test
    void sortsMatrixAcrossSeriesAndLimitsSamplesInsteadOfGroups() {
        String matrix = """
                {"status":"success","data":{"resultType":"matrix","result":[
                  {"metric":{"job":"a"},"values":[[1.25,"+Inf"],[5,"2"]]},
                  {"metric":{"job":"b"},"values":[[2,"NaN"],[3,"0.100"]]}
                ]}}
                """;
        var result = read(QUERY_RANGE, Map.of("query", "sum(count_over_time({job=\"x\"}[2m]))", "limit", 3),
                POLICY, matrix);
        assertEquals(3, result.rowCount());
        JsonNode data = JSON.valueToTree(result.content());
        assertTrue(data.get("truncated").asBoolean());
        assertEquals("1970-01-01T00:00:01.250Z", data.get("items").get(0).get("time").asString());
        assertEquals("NaN", data.get("items").get(1).get("value").asString());
        assertEquals("0.100", data.get("items").get(2).get("value").asString());
    }

    @Test
    void indexStatsPreserveLargeCountersAndDropOtherFields() {
        String body = """
                {"streams":0,"chunks":2,"entries":9007199254740993,"bytes":18446744073709551615,"message":"private"}
                """;
        var stats = read(INDEX_STATS, SELECTOR, POLICY, body);
        assertEquals(Map.of("streams", 0L, "chunks", 2L, "entries", "9007199254740993",
                "bytes", "18446744073709551615"), stats.content());
        assertEquals(1, stats.rowCount());
        assertThrows(IllegalStateException.class, () -> read(INDEX_STATS, SELECTOR, POLICY, body.replace(":0", ":-1")));
    }

    @Test
    void rejectsMalformedSamplesWithoutReturningTheOffendingData() {
        String template = """
                {"status":"success","data":{"resultType":"streams","result":[{"stream":{},"values":[%s]}]}}
                """;
        for (String sample : List.of("[]", "null", "[\"private\",\"line\"]", "[\"1\",{\"key\":\"private\"}]",
                "[\"1\",\"line\",[\"private\"]]")) {
            var ex = assertThrows(IllegalStateException.class,
                    () -> read(QUERY_RANGE, SELECTOR, POLICY, template.formatted(sample)));
            assertFalse(ex.getMessage().contains("private"));
        }
    }
}
