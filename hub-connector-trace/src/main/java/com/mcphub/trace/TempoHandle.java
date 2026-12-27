package com.mcphub.trace;

import static com.mcphub.core.monitoring.MonitoringParams.add;
import static com.mcphub.trace.TracePage.*;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.ToolUserException;
import com.mcphub.core.monitoring.MonitoringHttp;
import com.mcphub.trace.TraceToolProvider.Operation;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 面向 Tempo 查询前端。只生成固定的 TraceQL 选择器，不接受用户提供的查询脚本。 */
final class TempoHandle extends TraceHandle {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern HEX = Pattern.compile("[0-9a-fA-F]+");

    TempoHandle(MonitoringHttp http, GuardPolicy policy) {
        super(http, policy);
    }

    @Override
    String searchResultType() {
        return "trace";
    }

    @Override
    void execute(TraceRequest r, TracePage page) {
        if (r.op() == Operation.GET) {
            if (!validId(r.traceId())) {
                throw new ToolUserException("Tempo traceId 必须为非零十六进制值，最多 32 位");
            }
            String id = traceId(r.traceId());
            spans(http.read("v2/traces/" + id, null), id, page);
            return;
        }
        var params = new StringJoiner("&");
        add(params, "start", Long.toString(r.start().getEpochSecond()));
        add(params, "end", Long.toString(r.end().getEpochSecond()));
        if (r.op() == Operation.LIST_SERVICES) {
            add(params, "limit", Integer.toString(page.result.limit() + 1));
            JsonNode root = http.read("v2/search/tag/resource.service.name/values?" + params, null);
            JsonNode values = root.path("tagValues");
            require(values.isArray());
            for (var tag : values) {
                if (!page.addService(tag.path("value"))) {
                    break;
                }
            }
            return;
        }
        add(params, "q", selector(r));
        int pageSize = page.searchSize();
        add(params, "limit", Integer.toString(pageSize));
        var traces = http.read("search?" + params, null).path("traces");
        summaries(page.candidates(traces, pageSize), page, r.op() == Operation.ERRORS);
    }

    private static String selector(TraceRequest r) {
        var conditions = new StringJoiner(" && ", "{ ", " }").setEmptyValue("{}");
        // 先引用字符串字面量，再对整个表达式做 URL 编码。引号和反斜线没有语法含义。
        if (r.service() != null) {
            conditions.add("resource.service.name = " + JSON.writeValueAsString(r.service()));
        }
        if (r.endpoint() != null) {
            conditions.add("name = " + JSON.writeValueAsString(r.endpoint()));
        }
        if (r.op() == Operation.ERRORS) {
            conditions.add("status = error");
        }
        if (r.minDurationMs() > 0) {
            conditions.add("duration >= " + r.minDurationMs() + "ms");
        }
        return conditions.toString();
    }

    private static void summaries(Iterable<JsonNode> traces, TracePage page, boolean errorsOnly) {
        for (var trace : traces) {
            var start = Instant.ofEpochSecond(0, number(trace.path("startTimeUnixNano")));
            long duration = trace.has("durationMs") ? number(trace.get("durationMs")) : 0;
            boolean overlaps = page.overlaps(start, duration);
            // 满页后只需确认是否还有窗口内的链路。未满时仍校验上游标识，包括窗口外的候选。
            if (page.result.full()) {
                if (overlaps) {
                    page.result.truncate();
                    break;
                }
                continue;
            }
            String id = string(trace.path("traceID"));
            require(validId(id));
            if (!overlaps) {
                continue;
            }
            var row = page.row(traceId(id), optional(trace.path("rootServiceName")), optional(trace.path("rootTraceName")));
            row.put("startTime", start.toString());
            row.put("durationMs", duration);
            // 根服务不一定是命中筛选条件的服务。没有统计信息时不要把错误状态推断成正常。
            var stats = trace.path("serviceStats");
            if (errorsOnly || stats.isObject() && !stats.isEmpty()) {
                row.put("isError", errorsOnly || stats.valueStream().anyMatch(s -> s.path("errorCount").asLong(0) > 0));
            }
            if (!page.add(row)) {
                break;
            }
        }
    }

    private static void spans(JsonNode root, String id, TracePage page) {
        JsonNode trace = root.path("trace");
        require(trace.isObject());
        if ("PARTIAL".equals(root.path("status").asString("")) || root.path("status").asInt(0) == 1) {
            page.result.truncate();
            page.result.warn("Tempo 只返回了部分链路，父子关系可能不完整");
        }
        if (trace.isEmpty()) {
            return;
        }
        var resources = trace.path("resourceSpans");
        require(resources.isArray());
        for (var resource : resources) {
            String service = null;
            for (var attr : resource.path("resource").path("attributes")) {
                if ("service.name".equals(attr.path("key").asString(""))) {
                    service = optional(attr.path("value").path("stringValue"));
                    break;
                }
            }
            var scopes = resource.path("scopeSpans");
            require(scopes.isArray());
            for (var scope : scopes) {
                var spans = scope.path("spans");
                require(spans.isArray());
                for (var span : spans) {
                    if (page.result.full()) {
                        page.result.truncate();
                        return;
                    }
                    require(id.equals(hexId(string(span.path("traceId")), 16)));
                    var row = page.row(id, service, optional(span.path("name")));
                    row.put("spanId", hexId(string(span.path("spanId")), 8));
                    String parent = optional(span.path("parentSpanId"));
                    row.put("parentSpanId", parent == null || parent.isEmpty() ? null : hexId(parent, 8));
                    long start = number(span.path("startTimeUnixNano"));
                    long end = number(span.path("endTimeUnixNano"));
                    require(end >= start);
                    row.put("startTime", Instant.ofEpochSecond(0, start).toString());
                    row.put("durationMs", BigDecimal.valueOf(end - start, 6));
                    if (span.path("kind").isString()) {
                        row.put("kind", page.text("kind", span.get("kind").asString()));
                    }
                    var status = span.path("status").path("code");
                    row.put("isError", "STATUS_CODE_ERROR".equals(status.asString("")) || status.asInt(0) == 2);
                    if (!page.add(row)) {
                        return;
                    }
                }
            }
        }
    }

    private static boolean validId(String id) {
        return id.length() <= 32 && HEX.matcher(id).matches() && id.chars().anyMatch(c -> c != '0');
    }

    private static String traceId(String id) {
        // Tempo 搜索结果可能省略前导零，OTLP 详情里的 traceId 固定为 16 字节。
        return "0".repeat(32 - id.length()) + id.toLowerCase(Locale.ROOT);
    }

    private static String hexId(String value, int bytes) {
        if (value.length() == bytes * 2 && HEX.matcher(value).matches()) {
            return value.toLowerCase(Locale.ROOT);
        }
        require(value.length() <= 24);
        try {
            byte[] decoded = Base64.getDecoder().decode(value);
            require(decoded.length == bytes);
            return HexFormat.of().formatHex(decoded);
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
    }
}
