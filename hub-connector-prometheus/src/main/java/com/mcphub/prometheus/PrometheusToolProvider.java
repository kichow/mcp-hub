package com.mcphub.prometheus;

import com.mcphub.core.HubTool;
import com.mcphub.core.Schemas;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolProvider;
import com.mcphub.core.ToolResult;
import com.mcphub.core.monitoring.MonitoringParams;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class PrometheusToolProvider implements ToolProvider {
    enum Operation {
        QUERY("用 PromQL 即时查询指标，例如 sum(up) 或 rate(http_requests_total[5m])。"),
        QUERY_RANGE("用 PromQL 查询一段时间的趋势，默认最近 15 分钟，自动选择步长。返回单个样本点，limit 按所有序列合计。"),
        LABELS("列出标签名，可用 match 限定指标。"),
        LABEL_VALUES("列出给定标签的值，可用 match 限定指标。"),
        SERIES("按一个或多个选择器查询时间序列的标签组合。"),
        ALERTS("查询当前活跃的告警，仅返回状态、标签、触发时间和数值。"),
        TARGETS("查询当前采集目标的健康状态、标签和最近抓取情况，不返回抓取地址或原始错误。");

        private final String description;

        Operation(String description) {
            this.description = description;
        }

        String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private static final String TIME = "，支持带时区的 ISO 8601、Unix 时间戳、now 或 now-15m";
    static final List<String> HEALTH = List.of("up", "down", "unknown");
    static final List<String> STATE = List.of("firing", "pending");

    @Override
    public List<HubTool> tools() {
        return Arrays.stream(Operation.values()).<HubTool>map(op -> new Tool(op, schema(op))).toList();
    }

    private static Map<String, Object> schema(Operation op) {
        Map<String, Object> props = new LinkedHashMap<>();
        var required = new ArrayList<>(List.of("datasource"));
        props.put("datasource", Schemas.str("Prometheus 数据源编码"));
        switch (op) {
            case QUERY, QUERY_RANGE -> {
                props.put("query", Schemas.str("PromQL 表达式"));
                required.add("query");
                if (op == Operation.QUERY) {
                    props.put("time", time("计算时刻，默认当前时间"));
                } else {
                    props.put("step", Map.of("type", List.of("number", "string"), "description", "步长，如 15s、5m 或正数秒，最小 1ms"));
                }
            }
            case SERIES, LABELS, LABEL_VALUES -> {
                if (op == Operation.LABEL_VALUES) {
                    props.put("name", Schemas.str("标签名，例如 job 或 __name__"));
                    required.add("name");
                }
                props.put("match", Map.of("type", "array", "minItems", 1, "maxItems", MonitoringParams.MAX_MATCH,
                        "items", Schemas.str("指标名或序列选择器，例如 up{job=\"api\"}")));
                if (op == Operation.SERIES) {
                    required.add("match");
                }
            }
            case ALERTS -> props.put("state", Map.of("type", "string", "enum", STATE, "description", "按告警状态过滤"));
            case TARGETS -> props.put("health", Map.of("type", "string", "enum", HEALTH, "description", "按采集健康状态过滤"));
        }
        if (op != Operation.QUERY && op != Operation.ALERTS && op != Operation.TARGETS) {
            props.put("start", time("开始时间（含），默认结束前 15 分钟"));
            props.put("end", time("结束时间（含），默认当前时间"));
        }
        props.put("limit", Map.of("type", "integer", "minimum", 1, "description", "返回条目或样本点上限，受数据源护栏限制"));
        var schema = Schemas.object(props, required.toArray(String[]::new));
        schema.put("additionalProperties", false);
        return schema;
    }

    private static Map<String, Object> time(String desc) {
        return Map.of("type", List.of("string", "number"), "description", desc + TIME);
    }

    private record Tool(Operation op, Map<String, Object> inputSchema) implements HubTool {
        @Override
        public String name() {
            return "prometheus_" + op.key();
        }

        @Override
        public String description() {
            return op.description + "只读。用 list_datasources 获取 prometheus 数据源编码，环境条件需显式指定。";
        }

        @Override
        public String toolGroup() {
            return "prometheus";
        }

        @Override
        public String auditText(Map<String, Object> args) {
            return HubTool.super.auditText(MonitoringParams.audit(args));
        }

        @Override
        public ToolResult call(ToolInvocation inv) {
            checkDatasourceArguments(inv, "包含当前 Prometheus 工具不支持的参数，请按工具说明填写");
            return ((PrometheusHandle) inv.handle()).call(op, inv.args());
        }
    }
}
