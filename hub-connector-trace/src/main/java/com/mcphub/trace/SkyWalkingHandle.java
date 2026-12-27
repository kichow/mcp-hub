package com.mcphub.trace;

import static com.mcphub.trace.TracePage.*;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.monitoring.MonitoringHttp;
import com.mcphub.trace.TraceToolProvider.Operation;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** 所有 GraphQL 文本均为常量，用户参数只进入 variables。 */
final class SkyWalkingHandle extends TraceHandle {
    private static final String SERVICES = """
            query Services($duration: Duration!) {
              getAllServices(duration: $duration) { name }
            }
            """;
    private static final String SEARCH = """
            query Search($condition: TraceQueryConditionByName!) {
              queryBasicTracesByName(condition: $condition) {
                traces { traceIds segmentId start duration endpointNames isError }
              }
            }
            """;
    private static final String GET = """
            query TraceDetail($traceId: ID!) {
              queryTrace(traceId: $traceId) {
                spans {
                  traceId segmentId spanId parentSpanId serviceCode endpointName type
                  startTime endTime isError refs { parentSegmentId parentSpanId }
                }
              }
            }
            """;
    private final DateTimeFormatter time;

    SkyWalkingHandle(MonitoringHttp http, GuardPolicy policy, ZoneId zone) {
        super(http, policy);
        time = DateTimeFormatter.ofPattern("uuuu-MM-dd HHmmss", Locale.ROOT).withZone(zone);
    }

    @Override
    String searchResultType() {
        return "segment";
    }

    @Override
    void execute(TraceRequest r, TracePage page) {
        if (r.op() == Operation.GET) {
            var trace = query(GET, Map.of("traceId", r.traceId())).path("queryTrace");
            spans(trace.path("spans"), page);
            return;
        }
        var window = window(r, page);
        if (r.op() == Operation.LIST_SERVICES) {
            var services = query(SERVICES, Map.of("duration", window.duration())).path("getAllServices");
            require(services.isArray());
            for (var item : services) {
                if (!page.addService(item.path("name"))) {
                    break;
                }
            }
            return;
        }
        var condition = new LinkedHashMap<String, Object>();
        condition.put("queryDuration", window.duration());
        condition.put("traceState", r.op() == Operation.ERRORS ? "ERROR" : "ALL");
        condition.put("queryOrder", r.op() == Operation.SLOW_QUERIES ? "BY_DURATION" : "BY_START_TIME");
        // 扩窗时先取一页候选，再按原始时间范围和用户 limit 筛选。
        int pageSize = window.expanded() ? TraceRequest.SEARCH_LIMIT : page.searchSize();
        condition.put("paging", Map.of("pageNum", 1, "pageSize", pageSize));
        if (r.service() != null) {
            condition.put("service", Map.of("serviceName", r.service()));
        }
        if (r.endpoint() != null) {
            condition.put("endpoint", Map.of("serviceName", r.service(), "endpointName", r.endpoint()));
        }
        if (r.minDurationMs() > 0) {
            condition.put("minTraceDuration", r.minDurationMs());
        }
        var traces = query(SEARCH, Map.of("condition", condition)).path("queryBasicTracesByName").path("traces");
        for (var trace : page.candidates(traces, pageSize)) {
            var start = Instant.ofEpochMilli(number(trace.path("start")));
            long durationMs = number(trace.path("duration"));
            if (!page.overlaps(start, durationMs)) {
                continue;
            }
            if (page.result.full()) {
                page.result.truncate();
                break;
            }
            var ids = trace.path("traceIds");
            var endpoints = trace.path("endpointNames");
            require(ids.isArray() && endpoints.isArray());
            for (var id : ids) {
                require(id.isString());
            }
            var row = page.row(ids.isEmpty() ? null : ids.get(0).asString(), r.service(), optional(endpoints.path(0)));
            row.put("segmentId", page.identifier("segmentId", idText(trace.path("segmentId"))));
            row.put("startTime", start.toString());
            row.put("durationMs", durationMs);
            row.put("isError", error(trace));
            if (ids.size() > 1 || endpoints.size() > 1) {
                page.warnRow("片段关联多条链路或入口，摘要仅展示首个 ID 和入口");
            }
            if (!page.add(row)) {
                break;
            }
        }
    }

    private record Window(Map<String, String> duration, boolean expanded) {}

    private Window window(TraceRequest r, TracePage page) {
        Instant start = boundary(r.start(), true);
        Instant end = boundary(r.end(), false);
        boolean expanded = !start.equals(r.start()) || !end.equals(r.end());
        if (expanded) {
            if (Duration.between(start, end).compareTo(Duration.ofHours(http.maxHours())) > 0) {
                throw new GuardRejectedException("TRACE_TIME_RANGE",
                        "OAP 时钟回拨，覆盖重复时段将超过 " + http.maxHours() + " 小时的跨度限制，请避开重复时段或按 ID 查询");
            }
            page.result.warn(r.op() == Operation.LIST_SERVICES
                    ? "OAP 时钟回拨，已扩大到可区分的时间边界，服务目录可能包含原时间窗口外的服务"
                    : "OAP 时钟回拨，已扩大到可区分的时间边界并按原时间窗口筛选片段");
        }
        return new Window(Map.of("start", time.format(start), "end", time.format(end), "step", "SECOND"), expanded);
    }

    // OAP 的本地时间不含偏移量。回拨会使同一时间出现两次，分别向两侧取最近的唯一整秒。
    private Instant boundary(Instant value, boolean start) {
        ZoneId zone = time.getZone();
        var change = zone.getRules().getTransition(LocalDateTime.ofInstant(value, zone));
        if (change == null || !change.isOverlap()) {
            return value;
        }
        return start
                ? change.getDateTimeAfter().minusSeconds(1).toInstant(change.getOffsetBefore())
                : change.getDateTimeBefore().toInstant(change.getOffsetAfter());
    }

    private JsonNode query(String query, Map<String, ?> variables) {
        var response = http.postJson(Map.of("query", query, "variables", variables));
        var errors = response.path("errors");
        if (!errors.isMissingNode() && !(errors.isArray() && errors.isEmpty())) {
            throw new IllegalStateException("SkyWalking GraphQL 查询失败，请检查查询权限、OAP 版本和时间设置");
        }
        var data = response.path("data");
        require(data.isObject());
        return data;
    }

    private static Boolean error(JsonNode node) {
        var error = node.path("isError");
        if (error.isNull()) {
            return null;
        }
        require(error.isBoolean());
        return error.asBoolean();
    }

    // OAP 的标识字段必须是字符串。空白值交给标识清理逻辑，保留同一行的其他字段。
    private static String idText(JsonNode node) {
        require(node.isString());
        return node.asString();
    }

    private static void spans(JsonNode spans, TracePage page) {
        require(spans.isArray());
        for (var span : spans) {
            if (page.result.full()) {
                page.result.truncate();
                return;
            }
            var row = page.row(idText(span.path("traceId")), string(span.path("serviceCode")), optional(span.path("endpointName")));
            row.put("segmentId", page.identifier("segmentId", idText(span.path("segmentId"))));
            row.put("spanId", number(span.path("spanId")));
            JsonNode parent = span.path("parentSpanId");
            row.put("parentSpanId", "-1".equals(parent.asString("")) ? null : number(parent));
            // spanId 只在 segment 内唯一，跨服务、跨线程调用靠 refs 串起来。
            var refs = span.path("refs");
            require(refs.isArray());
            var parents = new ArrayList<Map<String, Object>>();
            for (var ref : refs) {
                var link = new LinkedHashMap<String, Object>();
                link.put("parentSegmentId", page.identifier("parentSegmentId", idText(ref.path("parentSegmentId"))));
                link.put("parentSpanId", number(ref.path("parentSpanId")));
                parents.add(link);
            }
            row.put("refs", parents);
            row.put("kind", page.text("kind", string(span.path("type"))));
            long start = number(span.path("startTime"));
            long end = number(span.path("endTime"));
            require(end >= start);
            row.put("startTime", Instant.ofEpochMilli(start).toString());
            row.put("durationMs", end - start);
            row.put("isError", error(span));
            if (!page.add(row)) {
                return;
            }
        }
    }
}
