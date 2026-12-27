package com.mcphub.trace;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.ResultPage;
import com.mcphub.core.SensitiveText;
import com.mcphub.core.ValueShaper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/** 只输出连接器挑选的摘要字段。外部时间和标识解析失败时不将原始响应传入异常。 */
final class TracePage {
    private static final Pattern UNSIGNED_INTEGER = Pattern.compile("[0-9]{1,19}");
    final ResultPage result;
    private final TraceRequest request;
    private final SensitiveText redactor;
    private final int maxChars;
    private final Set<String> rowWarnings = new LinkedHashSet<>();

    TracePage(TraceRequest request, GuardPolicy policy, SensitiveText redactor, String searchResultType) {
        this.request = request;
        this.redactor = redactor;
        maxChars = policy.maxValueChars();
        String type = switch (request.op()) {
            case GET -> "span";
            case LIST_SERVICES -> "service";
            default -> searchResultType;
        };
        int limit = request.op().search() ? Math.min(request.requested(), TraceRequest.SEARCH_LIMIT) : request.requested();
        result = new ResultPage(policy, limit, Map.of("resultType", type));
        if (request.requested() > limit) {
            result.warn("链路搜索的 limit 已按查询接口上限调整为 " + limit);
        }
    }

    // 除了判断是否截断的一条，再预留两条窗口外候选。一次请求内完成筛选，共用超时和响应大小限制。
    int searchSize() {
        return Math.min(result.limit() + 3, TraceRequest.SEARCH_LIMIT);
    }

    Iterable<JsonNode> candidates(JsonNode traces, int requested) {
        require(traces.isArray());
        // 上游返回满页时，额外候选也可能全部落在窗口外，不能仅凭筛选后的行数断定已查全。
        if (traces.size() >= requested) {
            result.truncate();
            result.warn("上游搜索候选已满，可能遗漏窗口内结果，请缩小时间范围或指定服务");
        }
        return traces.size() > TraceRequest.SEARCH_LIMIT
                ? traces.valueStream().limit(TraceRequest.SEARCH_LIMIT).toList() : traces;
    }

    // 上游可能按整块存储或近期缓存检索。保留跨过窗口边界的链路，跳过与窗口完全无交集的摘要。
    boolean overlaps(Instant start, long durationMs) {
        if (start.getEpochSecond() > request.end().getEpochSecond()
                || start.plusMillis(durationMs).getEpochSecond() < request.start().getEpochSecond()) {
            result.warn("已跳过上游返回的时间窗口外的摘要");
            return false;
        }
        return true;
    }

    boolean addService(JsonNode service) {
        require(service.isString() && !service.asString().isBlank());
        return add(Map.of("service", text("service", service.asString())));
    }

    // 只有整行通过字节上限检查后，才报告这一行的缺失标识、脱敏或字段省略。
    void warnRow(String message) {
        rowWarnings.add(message);
    }

    boolean add(Map<String, ?> row) {
        boolean added = result.add(row);
        if (added) {
            rowWarnings.forEach(result::warn);
        }
        rowWarnings.clear();
        return added;
    }

    Map<String, Object> row(String traceId, String service, String endpoint) {
        var row = new LinkedHashMap<String, Object>();
        row.put("traceId", identifier("traceId", traceId));
        if (service != null) {
            row.put("service", text("service", service));
        }
        if (endpoint != null) {
            row.put("endpoint", text("endpoint", endpoint));
        }
        return row;
    }

    // 标识用于回查和连接片段，只能完整返回或省略。整行仍由 ResultPage 限制字节数。
    String identifier(String key, String raw) {
        if (raw == null || !TraceRequest.validId(raw)) {
            warnRow(key + " 格式异常，已省略该标识，无法用于回查或关联");
            return null;
        }
        if (!raw.equals(redactor.clean(key, raw))
                || ("parentSegmentId".equals(key) && redactor.hideContainer("segmentId"))) {
            warnRow(key + " 已脱敏，无法用于回查或关联");
            return null;
        }
        return raw;
    }

    String text(String key, String raw) {
        String value = redactor.clean(key, raw);
        if (!value.equals(raw)) {
            warnRow("链路中的敏感文本已脱敏");
        }
        if ("endpoint".equals(key)) {
            // HTTP 路径可能附带完整查询参数，不能只靠敏感键名匹配。
            int end = value.indexOf('?');
            int fragment = value.indexOf('#');
            // Java 方法常以 Controller#method 命名，只有路径中的 # 才按 URL 片段处理。
            if (fragment >= 0 && value.lastIndexOf('/', fragment) >= 0 && (end < 0 || fragment < end)) {
                end = fragment;
            }
            if (end >= 0) {
                warnRow("已省略接口名中的查询参数或片段");
                value = value.substring(0, end);
            }
        }
        if (ValueShaper.exceeds(value, maxChars)) {
            result.truncate();
        }
        return ValueShaper.truncate(value, maxChars);
    }

    static String string(JsonNode node) {
        require(node.isString() && !node.asString().isBlank());
        return node.asString();
    }

    static String optional(JsonNode node) {
        if (node.isNull() || node.isMissingNode()) {
            return null;
        }
        require(node.isString());
        return node.asString();
    }

    static long number(JsonNode node) {
        require(node.isString() || node.isIntegralNumber());
        String text = node.asString();
        require(UNSIGNED_INTEGER.matcher(text).matches());
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw invalid();
        }
    }

    static void require(boolean valid) {
        if (!valid) {
            throw invalid();
        }
    }

    static IllegalStateException invalid() {
        return new IllegalStateException("链路查询返回格式异常，请检查上游版本和网关地址");
    }
}
