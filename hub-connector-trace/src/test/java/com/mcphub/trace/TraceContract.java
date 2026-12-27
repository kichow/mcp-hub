package com.mcphub.trace;

import static com.mcphub.trace.TraceSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.ConnectorContractTest;
import com.mcphub.core.DatasourceDef;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** 同一组只读工具在两种真实后端上都执行。仅隔离容器的测试数据准备阶段使用采集接口。 */
abstract class TraceContract extends ConnectorContractTest {
    abstract String traceId();

    @Override
    protected DatasourceDef unreachableDef() {
        return def(connector(), "http://127.0.0.1:1", Map.of(), Map.of());
    }

    static void seed(String url, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.ofString(body)).build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
        }
    }

    private JsonNode query(String op, Map<String, Object> args) {
        var result = call(connector(), reachableDef(), POLICY, op, args);
        var content = JSON.valueToTree(result.content());
        assertFalse(content.toString().contains("private"), content.toString());
        assertEquals(content.get("items").size(), result.rowCount());
        return content;
    }

    @Test
    void serviceDiscoverySearchErrorLatencyAndTraceRelationships() throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        Map<String, Object> filter = Map.of("service", SERVICE, "endpoint", "POST /orders");
        // 采集端接收成功后，搜索索引和服务目录仍需等后台批次提交。
        while (System.nanoTime() < until) {
            if (query("list_services", Map.of()).get("items").toString().contains(SERVICE)
                    && !query("search", filter).get("items").isEmpty()) {
                break;
            }
            Thread.sleep(750);
        }
        var services = query("list_services", Map.of()).get("items");
        assertTrue(services.valueStream().anyMatch(s -> SERVICE.equals(s.path("service").asString(""))), services.toString());
        for (String name : new String[] {"search", "errors", "slow_queries"}) {
            var content = query(name, filter);
            assertEquals(1, content.get("items").size(), name + " " + content);
            var item = content.get("items").get(0);
            assertEquals(traceId(), item.get("traceId").asString());
            assertEquals(1300, item.get("durationMs").asInt());
            assertTrue(item.get("isError").asBoolean());
        }
        assertTrue(query("search", Map.of("service", "different")).get("items").isEmpty());
        assertTrue(query("slow_queries", Map.of("minDurationMs", 1500)).get("items").isEmpty());
        assertTrue(query("search", Map.of("start", "now-2h", "end", "now-1h")).get("items").isEmpty());
        var spans = query("get", Map.of("traceId", traceId())).get("items");
        assertEquals(2, spans.size());
        var root = spans.valueStream().filter(span -> span.get("parentSpanId").isNull()).findFirst().orElseThrow();
        var child = spans.valueStream().filter(span -> !span.get("parentSpanId").isNull()).findFirst().orElseThrow();
        assertEquals(root.get("spanId"), child.get("parentSpanId"));
        assertEquals(SERVICE, root.get("service").asString());
        assertTrue(root.get("isError").asBoolean());
        assertFalse(child.get("isError").asBoolean());
        assertEquals(300, child.get("durationMs").asInt());
        assertTrue(query("get", Map.of("traceId", traceId(), "limit", 1)).get("truncated").asBoolean());
        assertTrue(query("get", Map.of("traceId", "f".repeat(32))).get("items").isEmpty());
    }
}
