package com.mcphub.loki;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.QueryTime;
import com.mcphub.core.ResultPage;
import com.mcphub.core.SensitiveText;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import com.mcphub.core.ValueShaper;
import com.mcphub.core.monitoring.MonitoringValues;
import com.mcphub.loki.LokiToolProvider.Operation;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 每次请求独立整理结果，按实际日志条数或指标样本数计算行数和字节上限。 */
final class LokiResult {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final LokiRequest request;
    private final GuardPolicy policy;
    private final SensitiveText redactor;
    private ResultPage page;
    private MonitoringValues fields;

    LokiResult(LokiRequest request, GuardPolicy policy, SensitiveText redactor) {
        this.request = request;
        this.policy = policy;
        this.redactor = redactor;
    }

    ToolResult read(JsonNode root) {
        require(root != null && root.isObject());
        if (request.operation() == Operation.INDEX_STATS) {
            return stats(root);
        }
        require("success".equals(root.path("status").asString("")));
        JsonNode data = root.path("data");
        boolean samples = request.operation() == Operation.QUERY || request.operation() == Operation.QUERY_RANGE;
        page = new ResultPage(policy, request.limit(),
                samples ? Map.of("resultType", data.path("resultType").asString("")) : Map.of());
        fields = new MonitoringValues(page, policy.maxValueChars(), redactor);
        if (request.clamped()) {
            page.warn("limit 已按数据源上限调整为 " + request.limit());
        }
        if (samples) {
            samples(data);
        } else if (data.isArray()) {
            for (JsonNode value : data) {
                if (!page.add(request.operation() == Operation.SERIES ? fields.labels(value) : fields.text(request.label(), value))) {
                    break;
                }
            }
        } else {
            // Loki 的标签接口在无匹配项时可能只发 {"status":"success"}，其余接口仍校验响应形状。
            require((request.operation() == Operation.LABELS || request.operation() == Operation.LABEL_VALUES)
                    && (data.isMissingNode() || data.isNull()));
        }
        return page.finish();
    }

    // index/stats 返回独立的统计对象，没有 status/data 包装，不透传其他字段。
    private ToolResult stats(JsonNode root) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (String key : List.of("streams", "chunks", "entries", "bytes")) {
            JsonNode number = root.path(key);
            require(number.isIntegralNumber() && number.bigIntegerValue().signum() >= 0);
            result.put(key, ValueShaper.shape(number.bigIntegerValue(), policy.maxValueChars()));
        }
        if (JSON.writeValueAsBytes(result).length > policy.maxResultBytes()) {
            throw noRoom();
        }
        return new ToolResult(result, 1, List.of());
    }

    private record Sample(Instant time, Map<String, String> labels, JsonNode pair) {
    }

    private void samples(JsonNode data) {
        String type = data.path("resultType").asString("");
        boolean logs = type.equals("streams");
        require(logs || type.equals("matrix") || type.equals("vector"));
        JsonNode groups = data.path("result");
        require(groups.isArray());
        // Loki 按流分组，同一流内有序，不同流的时间可能交错。合并后再做全局排序、截断。
        List<Sample> points = new ArrayList<>();
        for (JsonNode group : groups) {
            Map<String, String> labels = fields.labels(group.path(logs ? "stream" : "metric"));
            if (type.equals("vector")) {
                points.add(sample(group.path("value"), labels, false));
            } else {
                JsonNode values = group.path("values");
                require(values.isArray());
                for (JsonNode pair : values) {
                    points.add(sample(pair, labels, logs));
                }
            }
        }
        Comparator<Sample> order = Comparator.comparing(Sample::time);
        points.sort(logs && request.backward() ? order.reversed() : order);
        for (Sample point : points) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("time", point.time().toString());
            item.put("labels", point.labels());
            JsonNode pair = point.pair();
            if (logs) {
                item.put("timestampNs", pair.get(0).asString());
                item.put("line", fields.text(null, pair.get(1)));
                if (pair.size() == 3) {
                    item.put("metadata", fields.labels(pair.get(2)));
                }
            } else {
                item.put("value", fields.text(null, pair.get(1)));
            }
            if (!page.add(item)) {
                break;
            }
        }
        if (logs && points.size() == request.limit()) {
            page.warn("已达到本次日志查询的 limit，时间范围内可能还有其他日志");
        }
    }

    private static Sample sample(JsonNode pair, Map<String, String> labels, boolean logs) {
        require(pair.isArray() && (pair.size() == 2 || logs && pair.size() == 3) && pair.get(1).isString());
        JsonNode ts = pair.get(0);
        try {
            if (logs) {
                require(ts.isString() && ts.asString().length() <= 19);
                return new Sample(Instant.ofEpochSecond(0, Long.parseLong(ts.asString())), labels, pair);
            }
            require(ts.isNumber());
            // 指标时间戳以秒为单位，值保持 Loki 的字符串形式（含 NaN、+Inf）。
            return new Sample(QueryTime.epochSeconds(ts.decimalValue()), labels, pair);
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalStateException("Loki 样本时间格式错误");
        }
    }

    private static ToolUserException noRoom() {
        return new ToolUserException("单条 Loki 结果超过返回字节上限，请缩短日志内容或减少标签");
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalStateException("Loki 返回的数据格式异常，请检查查询网关和服务版本");
        }
    }
}
