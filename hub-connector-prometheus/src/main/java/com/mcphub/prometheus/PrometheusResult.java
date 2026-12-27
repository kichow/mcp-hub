package com.mcphub.prometheus;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.QueryTime;
import com.mcphub.core.ResultPage;
import com.mcphub.core.SensitiveText;
import com.mcphub.core.ToolResult;
import com.mcphub.core.monitoring.MonitoringValues;
import com.mcphub.prometheus.PrometheusToolProvider.Operation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/** 限制可返回的字段。指标以样本为一行，数值保持字符串格式以保留 NaN、Inf 和原始精度。 */
final class PrometheusResult {
    private final PrometheusRequest request;
    private final GuardPolicy policy;
    private final SensitiveText redactor;
    private ResultPage page;
    private MonitoringValues fields;

    PrometheusResult(PrometheusRequest request, GuardPolicy policy, SensitiveText redactor) {
        this.request = request;
        this.policy = policy;
        this.redactor = redactor;
    }

    ToolResult read(JsonNode root) {
        require(root != null && "success".equals(root.path("status").asString("")));
        JsonNode data = root.path("data");
        var header = new LinkedHashMap<String, Object>();
        String type = data.path("resultType").asString("");
        if (request.op() == Operation.QUERY || request.op() == Operation.QUERY_RANGE) {
            header.put("resultType", type);
        }
        if (request.step() != null) {
            header.put("step", request.step());
        }
        page = new ResultPage(policy, request.requested(), header);
        fields = new MonitoringValues(page, policy.maxValueChars(), redactor);
        if (!root.path("warnings").isEmpty() || !root.path("infos").isEmpty()) {
            // 上游消息可能包含完整表达式、指标标签或服务地址。
            page.warn("Prometheus 返回了提示，结果可能不完整，请检查查询条件和范围");
        }
        switch (request.op()) {
            case QUERY, QUERY_RANGE -> samples(type, data.path("result"));
            case LABELS, LABEL_VALUES, SERIES -> {
                require(data.isArray());
                for (var value : data) {
                    if (!page.add(request.op() == Operation.SERIES ? fields.labels(value) : fields.text(request.label(), value))) {
                        break;
                    }
                }
            }
            case TARGETS -> status(data.path("activeTargets"), false);
            case ALERTS -> status(data.path("alerts"), true);
        }
        return page.finish();
    }

    private void samples(String type, JsonNode result) {
        require(result.isArray());
        if ("scalar".equals(type) || "string".equals(type)) {
            sample(Map.of(), result, false);
            return;
        }
        require("vector".equals(type) || "matrix".equals(type));
        if (request.op() == Operation.QUERY_RANGE && request.upstreamLimit() <= page.limit()
                && result.size() >= request.upstreamLimit()) {
            page.warn("已达到本次请求的序列上限，可能还有其他序列，请增大 step 或缩短时间范围");
        }
        for (var series : result) {
            var labels = fields.labels(series.path("metric"));
            if ("vector".equals(type)) {
                boolean histogram = series.has("histogram");
                require(histogram != series.has("value"));
                if (!sample(labels, series.path(histogram ? "histogram" : "value"), histogram)) {
                    return;
                }
            } else {
                // 同一条序列可能同时含浮点样本和原生直方图。两组时间戳各自有序，按时间归并。
                var values = series.path("values");
                var histograms = series.path("histograms");
                require((values.isArray() || histograms.isArray()) && (values.isMissingNode() || values.isArray())
                        && (histograms.isMissingNode() || histograms.isArray()));
                int i = 0;
                int j = 0;
                while (i < values.size() || j < histograms.size()) {
                    boolean useHistogram = i >= values.size() || j < histograms.size()
                            && timestamp(histograms.get(j)).isBefore(timestamp(values.get(i)));
                    if (!sample(labels, useHistogram ? histograms.get(j++) : values.get(i++), useHistogram)) {
                        return;
                    }
                }
            }
        }
    }

    private boolean sample(Map<String, String> labels, JsonNode pair, boolean histogram) {
        var row = new LinkedHashMap<String, Object>();
        row.put("timestamp", timestamp(pair).toString());
        row.put("labels", labels);
        if (histogram) {
            row.put("histogram", histogram(pair.get(1)));
        } else {
            row.put("value", fields.text(null, pair.get(1)));
        }
        return page.add(row);
    }

    private static Instant timestamp(JsonNode pair) {
        require(pair.isArray() && pair.size() == 2 && pair.get(0).isNumber());
        try {
            return QueryTime.epochSeconds(pair.get(0).decimalValue());
        } catch (ArithmeticException e) {
            throw new IllegalStateException("Prometheus 样本时间格式错误");
        }
    }

    private Map<String, Object> histogram(JsonNode value) {
        var histogram = new LinkedHashMap<String, Object>();
        histogram.put("count", fields.text(null, value.path("count")));
        histogram.put("sum", fields.text(null, value.path("sum")));
        if (value.has("buckets")) {
            require(value.get("buckets").isArray());
            var buckets = new ArrayList<List<?>>();
            for (var bucket : value.get("buckets")) {
                require(bucket.isArray() && bucket.size() == 4 && bucket.get(0).isIntegralNumber());
                buckets.add(List.of(bucket.get(0).asInt(), fields.text(null, bucket.get(1)), fields.text(null, bucket.get(2)),
                        fields.text(null, bucket.get(3))));
            }
            histogram.put("buckets", buckets);
        }
        return histogram;
    }

    private void status(JsonNode values, boolean alerts) {
        require(values.isArray());
        String key = alerts ? "state" : "health";
        for (var v : values) {
            var state = v.path(key);
            require(state.isString());
            if (request.filter() != null && !request.filter().equals(state.asString())) {
                continue;
            }
            var row = new LinkedHashMap<String, Object>();
            row.put(key, fields.text(key, state));
            row.put("labels", fields.labels(v.path("labels")));
            for (String field : alerts ? List.of("activeAt", "value") : List.of("lastScrape")) {
                if (v.hasNonNull(field)) {
                    row.put(field, fields.text(field, v.get(field)));
                }
            }
            if (!alerts) {
                row.put("hasError", !v.path("lastError").asString("").isBlank());
                if (v.path("lastScrapeDuration").isNumber()) {
                    row.put("lastScrapeDuration", v.get("lastScrapeDuration").asDouble());
                }
            }
            if (!page.add(row)) {
                break;
            }
        }
    }

    private static void require(boolean ok) {
        if (!ok) {
            throw new IllegalStateException("Prometheus 响应格式异常，请检查网关和版本");
        }
    }
}
