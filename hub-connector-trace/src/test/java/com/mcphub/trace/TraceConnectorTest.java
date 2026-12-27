package com.mcphub.trace;

import static com.mcphub.trace.TraceSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.Connector;
import com.mcphub.core.DataPermission;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.HubTool;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolUserException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TraceConnectorTest {
    private final TempoConnector tempo = new TempoConnector();
    private final SkyWalkingConnector sky = new SkyWalkingConnector();

    @Test
    void fixedReadOnlyToolGroupAndGatewayBoundSecrets() {
        assertEquals(List.of("trace_search", "trace_get", "trace_list_services", "trace_slow_queries", "trace_errors"),
                new TraceToolProvider().tools().stream().map(HubTool::name).toList());
        for (var op : new TraceToolProvider().tools()) {
            assertEquals("trace", op.toolGroup());
            assertTrue(op.readOnly());
            assertFalse((boolean) op.inputSchema().get("additionalProperties"));
            var args = Map.<String, Object>of("traceId", "sensitive-id", "service", "private",
                    "endpoint", "private-url", "start", "hidden", "limit", "oops", "query", "private-query");
            for (String val : List.of("sensitive-id", "private", "hidden", "oops")) {
                assertFalse(op.auditText(args).contains(val));
            }
            assertThrows(IllegalStateException.class, () -> op.call(new ToolInvocation(null, null, null, POLICY, args, null)));
        }
        for (var c : List.of(tempo, sky)) {
            assertEquals("trace", c.toolGroup());
            assertFalse(c.supportsWrite());
            assertEquals(Set.of("maxRows", "defaultRows", "timeoutSeconds", "extraMaskRules"), c.guardOverrideKeys());
            for (String part : List.of("https://user@host", "http://host/?x=1", "http://host/a/../b",
                    "https://host:0", "file:///tmp/info", "http://host/%2e/", "http://host/#fragment")) {
                assertThrows(IllegalArgumentException.class, () -> c.validateConfig(Map.of("baseUrl", part)));
            }
            assertThrows(IllegalArgumentException.class, () -> c.validateSecrets(Map.of("username", "basic"), Map.of()));
            assertThrows(IllegalArgumentException.class, () -> c.validateSecrets(Map.of(), Map.of("password", "Bearer key")));
            assertEquals(List.of("maxRangeHours"), c.configFields().stream().filter(FieldSpec::exposed)
                    .map(FieldSpec::key).toList());
        }
        assertEquals("https://gateway/proxy/api", tempo.apiBase("https://gateway/proxy/"));
        assertEquals("https://gateway/api", tempo.apiBase("https://gateway/api/"));
        assertEquals("https://gateway/p/graphql", sky.apiBase("https://gateway/p/graphql/"));
        assertEquals("http://oap:12800/graphql", sky.apiBase("http://oap:12800"));
        assertThrows(IllegalArgumentException.class, () -> sky.validateConfig(Map.of("baseUrl", "http://oap", "timeZone", "Bad/Zone")));
        assertThrows(IllegalArgumentException.class, () -> sky.validateConfig(Map.of("baseUrl", "http://oap", "tenantId", "foo")));
        assertThrows(IllegalArgumentException.class, () -> tempo.validateConfig(Map.of("baseUrl", "http://tempo", "tenantId", "a|b")));
    }

    @Test
    void traceAuditPreservesOnlyTheTypedThresholdAndSafeWindow() {
        var tool = tool("search");
        var args = Map.<String, Object>of("query", "private", "match", List.of("private"), "time", "now",
                "step", "1m", "start", "now-5m", "end", 1700000000.5, "limit", 3, "minDurationMs", 150);
        assertEquals(JSON.valueToTree(Map.of("start", "now-5m", "end", 1700000000.5, "limit", 3, "minDurationMs", 150)),
                JSON.readTree(tool.auditText(args)));
        assertEquals("{}", tool.auditText(Map.of("minDurationMs", "private", "includeMessage", true)));
        var ex = assertThrows(ToolUserException.class, () -> tool.call(
                new ToolInvocation(null, null, null, POLICY, args, DataPermission.grantedOnly())));
        assertTrue(ex.getMessage().contains("链路工具不支持的参数"));
        assertFalse(ex.getMessage().contains("private"));
    }

    @Test
    void rejectInvalidInputsBeforeAnyNetworkIo() {
        for (Connector c : List.of(tempo, sky)) {
            var ds = def(c, "http://127.0.0.1:1", Map.of("maxRangeHours", "1"), Map.of());
            for (String op : List.of("list_services", "search", "slow_queries", "errors")) {
                var e = assertThrows(GuardRejectedException.class,
                        () -> call(c, ds, POLICY, op, Map.of("start", "now-61m")));
                assertEquals("TRACE_TIME_RANGE", e.rule());
                for (var pair : List.of(Map.entry("start", "now"), Map.entry("end", "9999999999"),
                        Map.entry("limit", -1), Map.entry("limit", 1.7), Map.entry("end", "1970-01-01T00:00:01Z"),
                        Map.entry("query", "{}"), Map.entry("path", "other"))) {
                    assertThrows(ToolUserException.class, () -> call(c, ds, POLICY, op, Map.of(pair.getKey(), pair.getValue())));
                }
            }
            for (String id : List.of("../etc", " a/b", "id?x", "test\r\n", "", "a".repeat(257))) {
                assertThrows(ToolUserException.class, () -> call(c, ds, POLICY, "get", Map.of("traceId", id)));
            }
            assertThrows(ToolUserException.class, () -> call(c, ds, POLICY, "get", Map.of()));
            assertThrows(ToolUserException.class, () -> call(c, ds, POLICY, "get", Map.of("traceId", ID, "start", "now")));
            for (Object n : List.of(0, -1, "12ms", 1.1, 2147483648L)) {
                assertThrows(ToolUserException.class, () -> call(c, ds, POLICY, "slow_queries", Map.of("minDurationMs", n)));
            }
            assertThrows(ToolUserException.class, () -> call(c, ds, POLICY, "search", Map.of("service", "api\nfoo")));
            assertThrows(ToolUserException.class, () -> call(c, ds, POLICY, "search", Map.of("endpoint", "POST /order")));
            assertThrows(ToolUserException.class, () -> call(c, ds, POLICY, "search", Map.of("service", "x".repeat(513))));
        }
        for (String id : List.of("0".repeat(32), "not-a-tempo-id", "a".repeat(33))) {
            var ds = def(tempo, "http://127.0.0.1:1", Map.of(), Map.of());
            assertThrows(ToolUserException.class, () -> call(tempo, ds, POLICY, "get", Map.of("traceId", id)));
        }
    }
}
