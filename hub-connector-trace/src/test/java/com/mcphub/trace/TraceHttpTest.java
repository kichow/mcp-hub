package com.mcphub.trace;

import static com.mcphub.trace.TraceSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.Connector;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import com.mcphub.core.monitoring.MonitoringHttp;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

class TraceHttpTest {
    private final TempoConnector tempo = new TempoConnector();
    private final SkyWalkingConnector sky = new SkyWalkingConnector();
    private final AtomicInteger hits = new AtomicInteger();
    private String url;
    private HttpServer server;
    private volatile HttpExchange last;
    private volatile String request;
    private volatile String body = "";
    private volatile List<Long> candidateStarts;
    private volatile int status = 200;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            try (ex) {
                hits.incrementAndGet();
                last = ex;
                request = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (status == 302) {
                    ex.getResponseHeaders().add("Location", url + "/other");
                }
                byte[] bytes = candidateStarts == null ? body.getBytes(StandardCharsets.UTF_8) : searchResponse(ex);
                ex.sendResponseHeaders(status, bytes.length);
                ex.getResponseBody().write(bytes);
            }
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort() + "/proxy";
    }

    // 按连接器实际请求的候选数返回，避免固定响应掩盖本地过滤造成的漏查。
    private byte[] searchResponse(HttpExchange ex) {
        boolean oap = ex.getRequestMethod().equals("POST");
        int size = oap ? JSON.readTree(request).at("/variables/condition/paging/pageSize").asInt()
                : Arrays.stream(ex.getRequestURI().getRawQuery().split("&")).filter(s -> s.startsWith("limit="))
                        .mapToInt(s -> Integer.parseInt(s.substring(6))).findFirst().orElseThrow();
        var rows = new ArrayList<Map<String, Object>>();
        for (long start : candidateStarts.subList(0, Math.min(size, candidateStarts.size()))) {
            String id = Integer.toHexString(rows.size() + 1);
            rows.add(summary(oap, id, start));
        }
        return JSON.writeValueAsBytes(searchPage(oap, rows));
    }

    private static Map<String, Object> summary(boolean oap, String id, long start) {
        return oap ? Map.of("traceIds", List.of(id), "segmentId", "s" + id, "endpointNames", List.of(),
                        "start", start, "duration", 1000, "isError", true)
                : Map.of("traceID", id, "startTimeUnixNano", start * 1_000_000, "durationMs", 1000);
    }

    private static Map<String, ?> searchPage(boolean oap, List<Map<String, Object>> rows) {
        var page = Map.of("traces", rows);
        return oap ? Map.of("data", Map.of("queryBasicTracesByName", page)) : page;
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private JsonNode query(Connector connector, String operation, Map<String, Object> args) {
        var settings = connector == tempo ? Map.of("tenantId", "tenant") :
                Map.of("timeZone", "Asia/Shanghai", "username", "user");
        var result = call(connector, def(connector, url, settings, Map.of("password", "key")), POLICY, operation, args);
        JsonNode value = JSON.valueToTree(result.content());
        assertEquals(result.rowCount(), value.get("items").size());
        assertFalse(value.toString().contains("private"));
        assertFalse(result.warnings().toString().contains("private"));
        return value;
    }

    @Test
    void invalidSecondWindowsNeverReachTheQueryGateway() {
        for (Connector c : List.of(tempo, sky)) {
            for (Map<String, Object> args : List.<Map<String, Object>>of(
                    Map.of("start", 0, "end", 15),
                    Map.of("start", 1700000000123L, "end", 1700000000999L),
                    Map.of("end", "-1000000000-01-01T00:00:00Z"),
                    Map.of("start", "2200-01-01T00:00:00Z", "end", "2200-01-01T00:10:00Z"))) {
                assertThrows(ToolUserException.class, () -> query(c, "search", args));
            }
        }
        assertEquals(0, hits.get());
    }

    @Test
    void fractionalUnixSecondsShareTheSameWindowAsIntegerTimestamps() {
        body = "{\"traces\":[]}";
        for (Object start : List.of(1699999990.5, 1699999990.0, new BigDecimal("1699999990.123456789"),
                "1699999990.5", 1699999990123L)) {
            query(tempo, "search", Map.of("start", start, "end", 1700000010.875));
            assertTrue(last.getRequestURI().getQuery().contains("start=1699999990&end=1700000010"));
        }
        body = "{\"data\":{\"getAllServices\":[]}}";
        query(sky, "list_services", Map.of("start", 1700000000.75, "end", 1700000085.9));
        var sent = JSON.readTree(request).at("/variables/duration");
        assertEquals("2023-11-15 061320", sent.get("start").asString());
        assertEquals("2023-11-15 061445", sent.get("end").asString());
    }

    @Test
    void fractionalTimeCannotBypassPrecisionOrRangeLimits() {
        var ds = def(tempo, url, Map.of("maxRangeHours", "1"), Map.of());
        for (Object start : List.of(Double.NaN, Double.POSITIVE_INFINITY, 1e24, 1700000000.125,
                new BigDecimal("1699999990.0000000001"), "1699999990.0000000001")) {
            assertThrows(ToolUserException.class, () -> call(tempo, ds, POLICY, "search",
                    Map.of("start", start, "end", 1700000000.875)));
        }
        var error = assertThrows(GuardRejectedException.class, () -> call(tempo, ds, POLICY, "search",
                Map.of("start", 1700000000.25, "end", 1700003600.251)));
        assertEquals("TRACE_TIME_RANGE", error.rule());
        assertEquals(0, hits.get());
    }

    @Test
    void traceAndSegmentIdsCanBeReusedUnderAShortDisplayLimit() {
        var small = policy(100, 16, 262144, 3);
        var ds = def(tempo, url, Map.of(), Map.of());
        var range = Map.<String, Object>of("start", 1699999990, "end", 1700000010);
        body = """
                {"traces":[{"traceID":"%s","startTimeUnixNano":"1700000000000000000",
                  "rootServiceName":"a-service-name-longer-than-16"}]}
                """.formatted(ID);
        var hit = JSON.valueToTree(call(tempo, ds, small, "search", range).content()).at("/items/0");
        String id = hit.get("traceId").asString();
        assertEquals(ID, id);
        assertTrue(hit.get("service").asString().contains("…"));
        assertThrows(ToolUserException.class,
                () -> call(tempo, ds, policy(100, 16, 100, 3), "search", range));
        body = "{\"trace\":{}}";
        call(tempo, ds, small, "get", Map.of("traceId", id));
        assertEquals("/proxy/api/v2/traces/" + ID, last.getRequestURI().getPath());

        var oap = def(sky, url, Map.of(), Map.of());
        body = """
                {"data":{"queryBasicTracesByName":{"traces":[{"traceIds":["%s"],"segmentId":"%s.child",
                  "start":1700000000000,"duration":1,"endpointNames":[],"isError":false}]}}}
                """.formatted(SW_ID, SW_ID);
        var page = JSON.valueToTree(call(sky, oap, small, "search", range).content());
        assertEquals(SW_ID, page.at("/items/0/traceId").asString());
        assertEquals(SW_ID + ".child", page.at("/items/0/segmentId").asString());
        assertFalse(page.get("truncated").asBoolean());
        body = """
                {"data":{"queryTrace":{"spans":[{"traceId":"%s","segmentId":"%s.child","spanId":0,"parentSpanId":-1,
                  "serviceCode":"api","startTime":1,"endTime":2,"type":"Entry","isError":false,
                  "refs":[{"parentSegmentId":"%s.parent","parentSpanId":2}]}]}}}
                """.formatted(SW_ID, SW_ID, SW_ID);
        var detail = call(sky, oap, small, "get", Map.of("traceId", page.at("/items/0/traceId").asString()));
        var span = JSON.valueToTree(detail.content()).at("/items/0");
        assertEquals(SW_ID, span.get("traceId").asString());
        assertEquals(SW_ID + ".child", span.get("segmentId").asString());
        assertEquals(SW_ID + ".parent", span.at("/refs/0/parentSegmentId").asString());
    }

    @Test
    void unusableIdentifiersAreOmittedWithAWarnInsteadOfExposingPartialValues() {
        var ds = def(sky, url, Map.of(), Map.of());
        var masked = new GuardPolicy(10, 10, 3, PrecheckMode.OFF, 100000, 1000, 16, 4096,
                true, List.of(new MaskRule("traceId|segmentId", MaskStrategy.FULL)));
        body = """
                {"data":{"queryTrace":{"spans":[{"traceId":"%s","segmentId":"private","spanId":0,"parentSpanId":-1,
                  "serviceCode":"api","startTime":1,"endTime":2,"type":"Entry","isError":false,
                  "refs":[{"parentSegmentId":"private-parent","parentSpanId":2}]}]}}}
                """.formatted(SW_ID);
        var detail = call(sky, ds, masked, "get", Map.of("traceId", SW_ID));
        var span = JSON.valueToTree(detail.content()).at("/items/0");
        assertTrue(span.get("traceId").isNull());
        assertTrue(span.get("segmentId").isNull());
        assertTrue(span.at("/refs/0/parentSegmentId").isNull());
        assertFalse(span.toString().contains("private"));
        assertTrue(detail.warnings().stream().anyMatch(w -> w.contains("脱敏")));

        body = """
                {"data":{"queryBasicTracesByName":{"traces":[{"traceIds":["private/id"],"segmentId":"%s",
                  "start":1700000000000,"duration":1,"endpointNames":[],"isError":false}]}}}
                """.formatted("x".repeat(257));
        var hit = call(sky, ds, POLICY, "search", Map.of("start", 1699999990, "end", 1700000010));
        var row = JSON.valueToTree(hit.content()).at("/items/0");
        assertTrue(row.get("traceId").isNull());
        assertTrue(row.get("segmentId").isNull());
        assertTrue(hit.warnings().stream().anyMatch(w -> w.contains("格式")));
        assertFalse(hit.warnings().toString().contains("private"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "[\"\"]", "[\"   \",\"private\"]"})
    void emptySkyWalkingTraceIdsLeaveOtherRowsAndFieldsIntact(String ids) {
        body = """
                {"data":{"queryBasicTracesByName":{"traces":[
                  {"traceIds":["%s"],"segmentId":"s1","endpointNames":[],"start":1700000000000,"duration":1,"isError":false},
                  {"traceIds":%s,"segmentId":"s2","endpointNames":[],"start":1700000000000,"duration":2,"isError":true},
                  {"traceIds":["other"],"segmentId":"  ","endpointNames":[],"start":1700000000000,"duration":3,"isError":true}
                ]}}}
                """.formatted(SW_ID, ids);
        var result = call(sky, def(sky, url, Map.of(), Map.of()), POLICY, "search",
                Map.of("start", 1699999990, "end", 1700000010));
        var page = JSON.valueToTree(result.content());
        assertEquals(3, result.rowCount());
        assertEquals(SW_ID, page.at("/items/0/traceId").asString());
        assertTrue(page.at("/items/1/traceId").isNull());
        assertEquals("s2", page.at("/items/1/segmentId").asString());
        assertEquals("other", page.at("/items/2/traceId").asString());
        assertTrue(page.at("/items/2/segmentId").isNull());
        assertFalse(page.get("truncated").asBoolean());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("traceId")));
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("segmentId")));
        assertFalse(page.toString().contains("private"));
        assertFalse(result.warnings().toString().contains("private"));
    }

    @Test
    void blankSkyWalkingSpanAndParentIdsPreserveOtherRelationships() {
        body = """
                {"data":{"queryTrace":{"spans":[
                  {"traceId":"%s","segmentId":"child","spanId":0,"parentSpanId":-1,
                   "serviceCode":"api","startTime":1,"endTime":2,"type":"Entry","isError":false,
                   "refs":[{"parentSegmentId":"","parentSpanId":2},{"parentSegmentId":"ok","parentSpanId":3}]},
                  {"traceId":" ","segmentId":"","spanId":1,"parentSpanId":0,
                   "serviceCode":"api","startTime":1,"endTime":2,"type":"Exit","isError":false,"refs":[]}
                ]}}}
                """.formatted(SW_ID);
        var result = call(sky, def(sky, url, Map.of(), Map.of()), POLICY, "get", Map.of("traceId", SW_ID));
        var page = JSON.valueToTree(result.content());
        assertEquals(2, result.rowCount());
        assertTrue(page.at("/items/0/refs/0/parentSegmentId").isNull());
        assertEquals(2, page.at("/items/0/refs/0/parentSpanId").asInt());
        assertEquals("ok", page.at("/items/0/refs/1/parentSegmentId").asString());
        assertTrue(page.at("/items/1/traceId").isNull());
        assertTrue(page.at("/items/1/segmentId").isNull());
        for (String field : List.of("traceId", "segmentId", "parentSegmentId")) {
            assertTrue(result.warnings().stream().anyMatch(w -> w.contains(field)), field);
        }
    }

    @Test
    void skyWalkingStillRejectsInvalidResponseTypesAndTimes() {
        var args = Map.<String, Object>of("start", 1699999990, "end", 1700000010);
        for (String ids : List.of("null", "{}", "\"private\"", "[null]", "[42]", "[\"ok\",{}]")) {
            body = """
                    {"data":{"queryBasicTracesByName":{"traces":[{"traceIds":%s,"segmentId":"s","endpointNames":[],
                      "start":1700000000000,"duration":1,"isError":true}]}}}
                    """.formatted(ids);
            var error = assertThrows(IllegalStateException.class, () -> query(sky, "search", args), ids);
            assertFalse(error.getMessage().contains("private"));
        }
        String detail = """
                {"data":{"queryTrace":{"spans":[{"traceId":"id","segmentId":"s","spanId":0,"parentSpanId":-1,
                  "serviceCode":"api","startTime":1,"endTime":2,"type":"Entry","isError":false,
                  "refs":[{"parentSegmentId":"ref","parentSpanId":2}]}]}}}
                """;
        for (String invalid : List.of(detail.replace("\"s\"", "null"), detail.replace("\"id\"", "1"),
                detail.replace("\"ref\"", "false"), detail.replace("\"startTime\":1", "\"startTime\":3"),
                detail.replace("\"api\"", "\"\""))) {
            body = invalid;
            assertThrows(IllegalStateException.class, () -> query(sky, "get", Map.of("traceId", SW_ID)));
        }
    }

    @Test
    void onlyAmbiguousOapBoundsAreExpandedEvenForHalfHourRollbacks() {
        var ds = def(sky, url, Map.of("timeZone", "Australia/Lord_Howe"), Map.of());
        body = "{\"data\":{\"getAllServices\":[]}}";
        call(sky, ds, POLICY, "list_services", Map.of("start", "2023-04-01T14:10:00Z", "end", "2023-04-01T15:15:00Z"));
        var window = JSON.readTree(request).at("/variables/duration");
        assertEquals("2023-04-02 011000", window.get("start").asString());
        assertEquals("2023-04-02 020000", window.get("end").asString());
        call(sky, ds, POLICY, "list_services", Map.of("start", "2023-04-01T14:50:00Z", "end", "2023-04-01T15:50:00Z"));
        window = JSON.readTree(request).at("/variables/duration");
        assertEquals("2023-04-02 012959", window.get("start").asString());
        assertEquals("2023-04-02 022000", window.get("end").asString());
    }

    @Test
    void skyWalkingQueriesUnambiguousBoundariesAndFiltersBothOccurrencesOfTheRepeatedHour() {
        var ny = def(sky, url, Map.of("timeZone", "America/New_York"), Map.of());
        var args = Map.<String, Object>of("start", "2023-11-05T05:58:00Z", "end", "2023-11-05T06:02:00Z", "limit", 2);
        long fold = Instant.parse("2023-11-05T06:00:00Z").toEpochMilli();
        body = """
                {"data":{"queryBasicTracesByName":{"traces":[
                  {"start":%d,"duration":1},
                  {"traceIds":["a"],"segmentId":"s1","endpointNames":[],"start":%d,"duration":1,"isError":false},
                  {"traceIds":["b"],"segmentId":"s2","endpointNames":[],"start":%d,"duration":1,"isError":false},
                  {"start":%d,"duration":1}]}}}
                """.formatted(fold + 300000, fold + 60000, fold - 60000, fold - 300000);
        var result = call(sky, ny, POLICY, "search", args);
        var sent = JSON.readTree(request).at("/variables/condition");
        assertEquals("2023-11-05 005959", sent.at("/queryDuration/start").asString());
        assertEquals("2023-11-05 020000", sent.at("/queryDuration/end").asString());
        assertEquals(200, sent.at("/paging/pageSize").asInt());
        assertEquals(2, result.rowCount());
        assertEquals("s1", JSON.valueToTree(result.content()).at("/items/0/segmentId").asString());
        assertEquals("s2", JSON.valueToTree(result.content()).at("/items/1/segmentId").asString());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("回拨")));
        body = "{\"data\":{\"getAllServices\":[]}}";
        var directory = call(sky, ny, POLICY, "list_services", args);
        assertEquals(sent.get("queryDuration"), JSON.readTree(request).at("/variables/duration"));
        assertTrue(directory.warnings().stream().anyMatch(w -> w.contains("服务")));
        assertEquals(2, hits.get());
    }

    @Test
    void skyWalkingDoesNotExceedGuardOrClaimCompleteResultsDuringClockRollback() {
        var args = Map.<String, Object>of("start", "2023-11-05T06:10:00Z", "end", "2023-11-05T06:11:00Z", "limit", 1);
        var limited = def(sky, url, Map.of("timeZone", "America/New_York", "maxRangeHours", "1"), Map.of());
        var error = assertThrows(GuardRejectedException.class, () -> call(sky, limited, POLICY, "list_services", args));
        assertEquals("TRACE_TIME_RANGE", error.rule());
        assertEquals(0, hits.get());
        var ny = def(sky, url, Map.of("timeZone", "America/New_York"), Map.of());
        body = "{\"data\":{\"queryBasicTracesByName\":{\"traces\":["
                + String.join(",", Collections.nCopies(200, "{\"start\":1699165200000,\"duration\":1}"))
                + "]}}}";
        var result = call(sky, ny, POLICY, "errors", args);
        assertEquals(0, result.rowCount());
        assertTrue(JSON.valueToTree(result.content()).get("truncated").asBoolean());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("上游")));
    }

    @Test
    void onlyOverlappingTracesAndSegmentsAreReported() {
        var range = Map.<String, Object>of("start", 1700000000, "end", 1700000060);
        body = """
                {"traces":[{"traceID":"ab","startTimeUnixNano":"1699999999500000000","durationMs":1000},
                           {"traceID":"cd","startTimeUnixNano":"1699999995000000000","durationMs":1},
                           {"traceID":"ef","startTimeUnixNano":"1700000070000000000","durationMs":1}]}
                """;
        var hits = query(tempo, "search", range).get("items");
        assertEquals(1, hits.size());
        assertEquals("0".repeat(30) + "ab", hits.get(0).get("traceId").asString());
        body = """
                {"data":{"queryBasicTracesByName":{"traces":[
                    {"traceIds":["a"],"segmentId":"s1","endpointNames":["OrderController#pay"],
                     "start":"1699999999500","duration":1000,"isError":false},
                    {"traceIds":["b"],"segmentId":"s2","endpointNames":["GET /orders#private"],
                     "start":"1700000010000","duration":40,"isError":false},
                    {"traceIds":["c"],"segmentId":"s3","endpointNames":["past"],
                     "start":"1699999995000","duration":1,"isError":false}]}}}
                """;
        var segments = query(sky, "search", range).get("items");
        assertEquals(2, segments.size());
        assertEquals("OrderController#pay", segments.get(0).get("endpoint").asString());
        assertEquals("GET /orders", segments.get(1).get("endpoint").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"search", "errors", "slow_queries"})
    void searchCanReachTheThirdCandidateAfterTwoOutsideTheWindow(String op) {
        var args = Map.<String, Object>of("start", 1700000000, "end", 1700000010, "limit", 1);
        candidateStarts = List.of(1700000040000L, 1700000020000L, 1700000010999L);
        for (Connector c : List.of(tempo, sky)) {
            var result = call(c, def(c, url, Map.of(), Map.of()), POLICY, op, args);
            var page = JSON.valueToTree(result.content());
            assertEquals(1, result.rowCount(), c.type());
            assertEquals("2023-11-14T22:13:30.999Z", page.at("/items/0/startTime").asString());
            assertFalse(page.get("truncated").asBoolean(), c.type());
            assertTrue(result.warnings().stream().anyMatch(w -> w.contains("窗口外")));
        }
        assertEquals(2, hits.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"search", "errors", "slow_queries"})
    void filteredFullCandidatePageWarnsEvenWhenNoRowsSurvive(String op) {
        var args = Map.<String, Object>of("start", 1700000000, "end", 1700000010, "limit", 10);
        for (Connector c : List.of(tempo, sky)) {
            var ds = def(c, url, Map.of(), Map.of());
            var policy = policy(1, 2000, 262144, 3);
            candidateStarts = List.of(1700000040000L, 1700000030000L, 1700000020000L, 1700000011000L, 1700000000000L);
            var result = call(c, ds, policy, op, args);
            assertEquals(0, result.rowCount(), c.type());
            assertTrue(JSON.valueToTree(result.content()).get("truncated").asBoolean(), c.type());
            assertTrue(result.warnings().stream().anyMatch(w -> w.contains("可能遗漏窗口内结果")));

            candidateStarts = List.of(1700000020000L, 1700000011000L);
            var empty = call(c, ds, policy, op, args);
            assertEquals(0, empty.rowCount());
            assertFalse(JSON.valueToTree(empty.content()).get("truncated").asBoolean());
            assertFalse(empty.warnings().stream().anyMatch(w -> w.contains("遗漏")));
        }
        assertEquals(4, hits.get());
    }

    @Test
    void reachingTheUpstreamCapIsNeverReportedAsComplete() {
        var args = Map.<String, Object>of("start", 1700000000, "end", 1700000010, "limit", 200);
        candidateStarts = Collections.nCopies(200, 1699999999000L);
        for (Connector c : List.of(tempo, sky)) {
            var result = call(c, def(c, url, Map.of(), Map.of()), POLICY, "search", args);
            assertEquals(200, result.rowCount());
            assertTrue(JSON.valueToTree(result.content()).get("truncated").asBoolean(), c.type());
            assertTrue(result.warnings().stream().anyMatch(w -> w.contains("上游")));
        }
    }

    @Test
    void additionalCandidatesRespectTheUserLimitAndUpstreamOrder() {
        var args = Map.<String, Object>of("start", 1700000000, "end", 1700000010, "limit", 1);
        for (Connector c : List.of(tempo, sky)) {
            var ds = def(c, url, Map.of(), Map.of());
            candidateStarts = List.of(1700000040000L, 1700000030000L, 1700000020000L, 1700000000000L);
            var result = call(c, ds, POLICY, "search", args);
            assertEquals(1, result.rowCount());
            assertTrue(JSON.valueToTree(result.content()).get("truncated").asBoolean());
            assertTrue(result.warnings().stream().anyMatch(w -> w.contains("可能遗漏窗口内结果")));

            candidateStarts = List.of(1700000011000L, 1700000009000L, 1700000001000L);
            var page = query(c, "search", args);
            assertEquals(1, page.get("items").size());
            assertEquals("2023-11-14T22:13:29Z", page.at("/items/0/startTime").asString());
            assertTrue(page.get("truncated").asBoolean());
        }
    }

    @Test
    void onlyReturnedSummariesWarnAboutTheirIdentifiersAndFields() {
        var args = Map.<String, Object>of("start", 1700000000, "end", 1700000010, "limit", 2);
        for (Connector c : List.of(sky, tempo)) {
            var ds = def(c, url, Map.of(), Map.of());
            var first = summary(c == sky, "1", 1700000000000L);
            var outside = summary(c == sky, "2", 1700000030000L);
            var extra = new HashMap<>(summary(c == sky, "3", 1700000005000L));
            if (c == sky) {
                extra.put("traceIds", List.of("", "private"));
                extra.put("segmentId", "");
                extra.put("endpointNames", List.of("/order?private"));
            } else {
                extra.put("rootTraceName", "/order?private");
                extra.put("rootServiceName", "token=private");
            }
            var oneRow = policy(1, 2000, 262144, 3);
            body = JSON.writeValueAsString(searchPage(c == sky, List.of(first, outside)));
            var complete = call(c, ds, oneRow, "search", args);
            assertFalse(JSON.valueToTree(complete.content()).get("truncated").asBoolean());
            int bytes = JSON.writeValueAsBytes(complete.content()).length;
            body = JSON.writeValueAsString(searchPage(c == sky, List.of(first, outside, extra)));
            var both = call(c, ds, POLICY, "search", args);
            assertEquals(2, both.rowCount());
            assertTrue(both.warnings().stream().anyMatch(w -> w.contains("查询参数")));
            assertTrue(both.warnings().stream().anyMatch(w -> w.contains(c == sky ? "traceId" : "脱敏")));
            assertFalse(both.toString().contains("private"));
            for (var limit : List.of(oneRow, policy(2, 2000, bytes, 3))) {
                var limited = call(c, ds, limit, "search", args);
                var content = JSON.valueToTree(limited.content());
                assertEquals(JSON.valueToTree(complete.content()).get("items"), content.get("items"));
                assertTrue(content.get("truncated").asBoolean());
                assertTrue(limited.warnings().stream().anyMatch(w -> w.contains("窗口外")));
                for (String field : List.of("查询参数", "脱敏", "traceId", "segmentId", "入口")) {
                    assertFalse(limited.warnings().toString().contains(field), limited.warnings().toString());
                }
            }
        }
    }

    @Test
    void malformedSummaryFieldsFailUntilTheRowLimitHasBeenReached() {
        var args = Map.<String, Object>of("start", 1700000000, "end", 1700000010, "limit", 2);
        for (Connector c : List.of(sky, tempo)) {
            var ds = def(c, url, Map.of(), Map.of());
            var first = summary(c == sky, "1", 1700000000000L);
            var malformed = new HashMap<>(summary(c == sky, "2", 1700000001000L));
            malformed.put(c == sky ? "traceIds" : "traceID", 42);
            body = JSON.writeValueAsString(searchPage(c == sky, List.of(first)));
            int bytes = JSON.writeValueAsBytes(call(c, ds, POLICY, "search", args).content()).length;
            body = JSON.writeValueAsString(searchPage(c == sky, List.of(first, malformed)));
            assertThrows(IllegalStateException.class, () -> call(c, ds, POLICY, "search", args));
            assertThrows(IllegalStateException.class, () -> call(c, ds, policy(2, 2000, bytes, 3), "search", args));
            var limited = assertDoesNotThrow(() -> call(c, ds, policy(1, 2000, 262144, 3), "search", args));
            assertEquals(1, limited.rowCount());
            assertTrue(JSON.valueToTree(limited.content()).get("truncated").asBoolean());
        }
    }

    @Test
    void tempoStillValidatesOutsideCandidateIdsWhileFillingButOnlyChecksTimeOnceFull() {
        var args = Map.<String, Object>of("start", 1700000000, "end", 1700000010, "limit", 2);
        var ds = def(tempo, url, Map.of(), Map.of());
        body = JSON.writeValueAsString(searchPage(false, List.of(
                summary(false, "1", 1700000000000L), summary(false, "invalid", 1700000030000L))));
        assertThrows(IllegalStateException.class, () -> call(tempo, ds, POLICY, "search", args));
        var limited = call(tempo, ds, policy(1, 2000, 262144, 3), "search", args);
        assertEquals(1, limited.rowCount());
        assertFalse(JSON.valueToTree(limited.content()).get("truncated").asBoolean());
        assertTrue(limited.warnings().stream().anyMatch(w -> w.contains("窗口外")));
    }

    @Test
    void skyWalkingStopsAtTheCandidateCapWhenTheUpstreamIgnoresPaging() {
        body = "{\"data\":{\"queryBasicTracesByName\":{\"traces\":["
                + String.join(",", Collections.nCopies(200, "{\"start\":1700000040000,\"duration\":1}"))
                + """
                ,{"traceIds":["extra"],"segmentId":"s","endpointNames":[],"start":1700000000000,
                  "duration":1,"isError":false}]}}}
                """;
        var page = query(sky, "search", Map.of("start", 1700000000, "end", 1700000010));
        assertTrue(page.get("items").isEmpty());
        assertTrue(page.get("truncated").asBoolean());
    }

    @Test
    void tempoGeneratesOnlyLiteralTraceQlAndReturnsRootMetadata() {
        body = """
                {"traces":[{"traceID":"%s","rootServiceName":"orders","rootTraceName":"GET /order?a=private",
                "startTimeUnixNano":"1700000000123456789","durationMs":1805,"spanSets":[{"debug":"private"}],
                "serviceStats":{"orders":{"spanCount":2,"errorCount":1}}}],"metrics":{}}
                """.formatted(ID);
        var row = query(tempo, "errors", Map.of("service", "order-api", "endpoint", "a\"b\\c&limit=900",
                "start", 1699999990, "end", 1700000010, "limit", 3, "minDurationMs", 7)).get("items").get(0);
        assertEquals("GET", last.getRequestMethod());
        assertEquals("/proxy/api/search", last.getRequestURI().getPath());
        var params = last.getRequestURI().getRawQuery();
        assertFalse(params.contains("&limit=900"));
        String q = URLDecoder.decode(params, StandardCharsets.UTF_8);
        for (String part : List.of("resource.service.name = \"order-api\"", "name = \"a\\\"b\\\\c&limit=900\"",
                "duration >= 7ms", "status = error", "start=1699999990", "end=1700000010", "limit=6")) {
            assertTrue(q.contains(part), q);
        }
        assertEquals("Bearer key", last.getRequestHeaders().getFirst("Authorization"));
        assertEquals("tenant", last.getRequestHeaders().getFirst("X-Scope-OrgID"));
        assertEquals(ID, row.get("traceId").asString());
        assertEquals("GET /order", row.get("endpoint").asString());
        assertEquals("orders", row.get("service").asString());
        assertEquals("2023-11-14T22:13:20.123456789Z", row.get("startTime").asString());
        assertEquals(1805, row.get("durationMs").asInt());
        assertTrue(row.get("isError").asBoolean());
        query(tempo, "slow_queries", Map.of());
        assertTrue(last.getRequestURI().getQuery().contains("1000ms"));
    }

    @Test
    void tempoConvertsProtobufBytesAndNanosecondsAndMarksPartialResults() {
        body = """
                {"trace":{"resourceSpans":[{"resource":{"attributes":[
                {"key":"service.name","value":{"stringValue":"order-api"}},{"key":"token","value":{"stringValue":"private"}}]},
                "scopeSpans":[{"spans":[{"traceId":"HddcikEiRcGaTR6HgNzucg==","spanId":"u7u7u7u7u7s=",
                "parentSpanId":"oJUBW1VMJfQ=","name":"POST /orders","kind":"SPAN_KIND_CLIENT",
                "startTimeUnixNano":"1700000000123456789","endTimeUnixNano":"1700000000125688789",
                "status":{"code":"STATUS_CODE_ERROR","message":"private"},"events":[{"name":"private"}]}]}]}]},
                "status":"PARTIAL","message":"private"}
                """;
        var content = query(tempo, "get", Map.of("traceId", ID.toUpperCase(java.util.Locale.ROOT)));
        assertEquals("/proxy/api/v2/traces/" + ID, last.getRequestURI().getPath());
        var row = content.get("items").get(0);
        assertTrue(content.get("truncated").asBoolean());
        assertEquals("bbbbbbbbbbbbbbbb", row.get("spanId").asString());
        assertEquals("a095015b554c25f4", row.get("parentSpanId").asString());
        assertEquals(SERVICE, row.get("service").asString());
        assertEquals(2.232, row.get("durationMs").asDouble(), 0.000001);
        assertTrue(row.get("isError").asBoolean());
        body = body.replace("HddcikEiRcGaTR6HgNzucg==", "a".repeat(32));
        assertThrows(IllegalStateException.class, () -> query(tempo, "get", Map.of("traceId", ID)));
        body = "{\"trace\":{},\"metrics\":{}}";
        assertTrue(query(tempo, "get", Map.of("traceId", ID)).get("items").isEmpty());
    }

    @Test
    void skyWalkingOnlyUsesVariablesAndOapLocalSeconds() {
        body = """
                {"data":{"queryBasicTracesByName":{"traces":[{"traceIds":["%s"],"segmentId":"seg1",
                "endpointNames":["POST /orders"],"start":"1700000000123","duration":1300,"isError":true}]}}}
                """.formatted(SW_ID);
        var row = query(sky, "errors", Map.of("service", SERVICE, "endpoint", "x\"query { private }",
                "minDurationMs", 300, "start", 1700000000, "end", 1700000085, "limit", 2)).get("items").get(0);
        assertEquals("POST", last.getRequestMethod());
        assertEquals("/proxy/graphql", last.getRequestURI().getPath());
        assertEquals("application/json", last.getRequestHeaders().getFirst("Content-Type"));
        assertEquals("Basic dXNlcjprZXk=", last.getRequestHeaders().getFirst("Authorization"));
        assertNull(last.getRequestHeaders().getFirst("X-Scope-OrgID"));
        var sent = JSON.readTree(request);
        assertFalse(sent.get("query").asString().contains("private"));
        var c = sent.get("variables").get("condition");
        assertEquals("2023-11-15 061320", c.get("queryDuration").get("start").asString());
        assertEquals("2023-11-15 061445", c.get("queryDuration").get("end").asString());
        assertEquals("SECOND", c.get("queryDuration").get("step").asString());
        assertEquals(SERVICE, c.get("service").get("serviceName").asString());
        assertEquals("x\"query { private }", c.get("endpoint").get("endpointName").asString());
        assertEquals(300, c.get("minTraceDuration").asInt());
        assertEquals(5, c.get("paging").get("pageSize").asInt());
        assertEquals("ERROR", c.get("traceState").asString());
        assertEquals(SW_ID, row.get("traceId").asString());
        assertEquals("seg1", row.get("segmentId").asString());
        assertEquals("2023-11-14T22:13:20.123Z", row.get("startTime").asString());
        query(sky, "slow_queries", Map.of());
        c = JSON.readTree(request).get("variables").get("condition");
        assertEquals("BY_DURATION", c.get("queryOrder").asString());
        assertEquals(1000, c.get("minTraceDuration").asInt());
        assertEquals("ALL", c.get("traceState").asString());
    }

    @Test
    void skyWalkingRetainsSegmentLinksButExcludesLogsTagsInstancesAndPeers() {
        body = """
                {"data":{"queryTrace":{"spans":[{"traceId":"%s","segmentId":"child","spanId":0,"parentSpanId":-1,
                "serviceCode":"order-api","endpointName":"token=private","startTime":1700000000012,"endTime":1700000000142,
                "type":"Entry","isError":true,"tags":[{"value":"private"}],"logs":[{"data":"private"}],
                "peer":"private","serviceInstanceName":"private","refs":[{"parentSegmentId":"parent","parentSpanId":2}]}]}}}
                """.formatted(SW_ID);
        var row = query(sky, "get", Map.of("traceId", SW_ID)).get("items").get(0);
        var sent = JSON.readTree(request);
        assertEquals(SW_ID, sent.get("variables").get("traceId").asString());
        assertFalse(sent.get("query").asString().contains(SW_ID));
        assertEquals("******", row.get("endpoint").asString());
        assertEquals("child", row.get("segmentId").asString());
        assertEquals(130, row.get("durationMs").asInt());
        assertEquals("parent", row.get("refs").get(0).get("parentSegmentId").asString());
        assertEquals(2, row.get("refs").get(0).get("parentSpanId").asInt());
        assertTrue(row.get("parentSpanId").isNull());
    }

    @Test
    void serviceDiscoveryAndLimits() {
        body = "{\"tagValues\":[{\"type\":\"string\",\"value\":\"one\"},{\"type\":\"string\",\"value\":\"two\"}]}";
        var content = query(tempo, "list_services", Map.of("limit", 1));
        assertEquals("/proxy/api/v2/search/tag/resource.service.name/values", last.getRequestURI().getPath());
        assertEquals(1, content.get("items").size());
        assertTrue(content.get("truncated").asBoolean());
        body = "{\"data\":{\"getAllServices\":[{\"name\":\"abcdef\"},{\"name\":\"ghij\"}]}}";
        var result = call(sky, def(sky, url, Map.of(), Map.of()), policy(1, 3, 2000, 3), "list_services", Map.of("limit", 100));
        assertEquals(1, result.rowCount());
        assertTrue(JSON.valueToTree(result.content()).get("items").get(0).get("service").asString().startsWith("abc…"));
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("limit")));
        assertThrows(ToolUserException.class, () -> call(sky, def(sky, url, Map.of(), Map.of()),
                policy(10, 200, 10, 3), "list_services", Map.of()));
    }

    @Test
    void errorsAreSanitizedAndRedirectsNeverFollowed() {
        for (String failure : List.of("not JSON private", "{}", "{\"data\":{},\"errors\":[{\"message\":\"private\"}]}",
                "{\"data\":{\"getAllServices\":[]},\"errors\":[{\"message\":\"private\"}]}")) {
            body = failure;
            var e = assertThrows(IllegalStateException.class, () -> query(sky, "list_services", Map.of()));
            assertFalse(e.getMessage().contains("private"));
            assertNull(e.getCause());
        }
        assertThrows(IllegalStateException.class, () -> query(tempo, "search", Map.of()));
        for (int code : new int[] {302, 401, 403, 500}) {
            int before = hits.get();
            status = code;
            var e = assertThrows(IllegalStateException.class, () -> query(tempo, "search", Map.of()));
            assertEquals(before + 1, hits.get());
            assertFalse(e.getMessage().contains("private"));
        }
        status = 200;
        body = "x".repeat(MonitoringHttp.MAX_BODY + 1);
        assertThrows(ToolUserException.class, () -> query(sky, "list_services", Map.of()));
    }
}
