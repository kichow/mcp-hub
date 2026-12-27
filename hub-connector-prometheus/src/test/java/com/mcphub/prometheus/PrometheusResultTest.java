package com.mcphub.prometheus;

import static com.mcphub.prometheus.PrometheusTestSupport.*;
import static com.mcphub.prometheus.PrometheusToolProvider.Operation.*;
import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.SensitiveText;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import com.mcphub.prometheus.PrometheusToolProvider.Operation;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class PrometheusResultTest {
    private static ToolResult read(Operation operation, Map<String, Object> args, GuardPolicy policy, String json) {
        var req = PrometheusRequest.of(operation, args, policy, 24, Instant.now());
        return new PrometheusResult(req, policy, new SensitiveText(policy)).read(JSON.readTree(json));
    }

    @Test
    void sparseRangeWarnsWhenTheSeriesBudgetIsReachedBeforeTheRowLimit() {
        String body = """
                {"status":"success","data":{"resultType":"matrix","result":[
                  {"metric":{"job":"web"},"values":[[1700000000,"1"]]}]}}""";
        // 10801 个时间点时只能向上游取 1 条序列，稀疏序列可能只有 1 个实际样本。
        var sparse = read(QUERY_RANGE, Map.of("query", "up", "start", "now-3h", "step", "1s"), POLICY, body);
        assertEquals(1, sparse.rowCount());
        assertTrue(sparse.warnings().stream().anyMatch(w -> w.contains("序列")));
        var shortRange = read(QUERY_RANGE, Map.of("query", "up", "start", "now-3m", "step", "1s"), POLICY, body);
        assertTrue(shortRange.warnings().isEmpty());
    }

    @Test
    void unixFractionalSecondsHaveTheSameRangeAsTheCorrespondingIsoTime() {
        String body = """
                {"status":"success","data":{"resultType":"scalar","result":[9223372036.125,"1"]}}""";
        var value = read(QUERY, Map.of("query", "time()", "time", "9223372036.125"), POLICY, body);
        assertEquals(Instant.ofEpochSecond(9_223_372_036L, 125_000_000).toString(),
                JSON.valueToTree(value.content()).get("items").get(0).get("timestamp").asString());
        for (String invalid : List.of("9999999999.1234567891", "999999999999.25")) {
            assertThrows(ToolUserException.class, () -> read(QUERY, Map.of("query", "time()", "time", invalid), POLICY, body));
        }
    }

    @Test
    void sensitiveValuesAreMaskedBeforeCharacterLimitsInLabelQueries() {
        var result = read(LABEL_VALUES, Map.of("name", "access_token"), policy(8, 4096, 3),
                "{\"status\":\"success\",\"data\":[\"raw-private-text\"]}");
        assertEquals("******", JSON.valueToTree(result.content()).get("items").get(0).asString());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("脱敏")));
    }

    @Test
    void handlesMatrixIncludingHistogramAndScalarSpecialValues() {
        String body = """
                {"status":"success","data":{"resultType":"matrix","result":[{"metric":{"job":"web","token":"private"},
                  "values":[[1700000000.125,"NaN"],[1700000002,"+Inf"]],
                  "histograms":[[1700000001,{"count":"12","sum":"14","buckets":[[1,"0","1","2"]]}]]}]},
                  "warnings":["private-query"],"infos":["private"]}""";
        var result = read(QUERY_RANGE, Map.of("query", "up"), POLICY, body);
        JsonNode value = JSON.valueToTree(result.content());
        var items = value.get("items");
        assertEquals(3, result.rowCount());
        assertEquals("matrix", value.get("resultType").asString());
        assertEquals("2023-11-14T22:13:20.125Z", items.get(0).get("timestamp").asString());
        assertEquals("NaN", items.get(0).get("value").asString());
        assertEquals("12", items.get(1).get("histogram").get("count").asString());
        assertEquals("+Inf", items.get(2).get("value").asString());
        assertEquals("******", items.get(0).get("labels").get("token").asString());
        assertFalse(result.toString().contains("private"));
        assertFalse(result.warnings().isEmpty());
        for (String type : List.of("scalar", "string")) {
            var scalar = read(QUERY, Map.of("query", "1"), POLICY,
                    "{\"status\":\"success\",\"data\":{\"resultType\":\"" + type + "\",\"result\":[1,\"42\"]}}");
            assertEquals(1, scalar.rowCount());
        }
    }

    @Test
    void budgetsCountSamplesAcrossSeriesAndCapFieldsAndSerializedBytes() {
        String samples = """
                {"status":"success","data":{"resultType":"matrix","result":[
                  {"metric":{"i":"1"},"values":[[1,"3"],[2,"4"]]},
                  {"metric":{"i":"2"},"values":[[3,"5"],[4,"6"]]}]}}""";
        var result = read(QUERY_RANGE, Map.of("query", "up", "limit", 3), POLICY, samples);
        assertEquals(3, result.rowCount());
        assertTrue(JSON.valueToTree(result.content()).get("truncated").asBoolean());
        String labels = "{\"status\":\"success\",\"data\":[\"abc🙂d\",\"other\"]}";
        var clipped = read(LABELS, Map.of("limit", 2000), policy(4, 60, 3), labels);
        assertTrue(JSON.writeValueAsBytes(clipped.content()).length <= 60);
        assertTrue(clipped.warnings().stream().anyMatch(w -> w.contains("1000")));
        assertTrue(clipped.content().toString().contains("abc🙂"));
        assertFalse(read(LABEL_VALUES, Map.of("name", "access_token"), POLICY, labels).toString().contains("other"));
        assertThrows(ToolUserException.class, () -> read(QUERY_RANGE, Map.of("query", "up"), policy(99, 30, 3), samples));
    }

    @Test
    void restrictsTargetAndAlertDetailsToSafeFields() {
        String targets = """
                {"status":"success","data":{"activeTargets":[
                  {"labels":{"job":"web","password":"private"},"health":"down","scrapeUrl":"private",
                   "discoveredLabels":{"private":"private"},"lastError":"private","lastScrape":"2026-01-10T00:03:00Z",
                   "lastScrapeDuration":0.1},{"labels":{"job":"other"},"health":"up"}],
                  "droppedTargets":[{"scrapeUrl":"private"}]}}""";
        var target = read(TARGETS, Map.of("health", "down"), POLICY, targets);
        assertEquals(1, target.rowCount());
        assertFalse(target.toString().contains("private"));
        assertTrue(target.content().toString().contains("web"));
        String alerts = """
                {"status":"success","data":{"alerts":[
                  {"state":"firing","labels":{"alertname":"test"},"annotations":{"summary":"private"},"value":"1"},
                  {"state":"pending","labels":{"alertname":"private"}}]}}""";
        var alert = read(ALERTS, Map.of("state", "firing"), POLICY, alerts);
        assertEquals(1, alert.rowCount());
        assertFalse(alert.toString().contains("private"));
        assertTrue(alert.content().toString().contains("test"));
    }

    @Test
    void badPayloadsNeverReachToolResponses() {
        for (String data : List.of("{}", "{\"resultType\":\"vector\",\"result\":[{}]}",
                "{\"resultType\":\"vector\",\"result\":[{\"metric\":{},\"value\":[1,{\"private\":1}]}]}",
                "{\"resultType\":\"scalar\",\"result\":[1,\"private\",0]}", "{\"resultType\":\"private\",\"result\":[]}")) {
            String body = "{\"status\":\"success\",\"data\":" + data + "}";
            var ex = assertThrows(IllegalStateException.class, () -> read(QUERY, Map.of("query", "up"), POLICY, body));
            assertFalse(ex.getMessage().contains("private"));
        }
    }
}
