package com.mcphub.trace;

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

/** 两个后端共用一组只读工具。调用方只能传结构化过滤条件。 */
public final class TraceToolProvider implements ToolProvider {
    enum Operation {
        SEARCH("按时间、服务和接口搜索调用链，返回摘要和 traceId。"),
        GET("按 traceId 查看各调用的服务、接口、父子关系、耗时和错误状态。limit 按 span 计，按 ID 查不限制时间。"),
        LIST_SERVICES("列出可供 service 筛选的服务名。目录可能包含时间窗口内没有调用的服务。"),
        SLOW_QUERIES("查找耗时至少 minDurationMs 的慢调用，默认 1000 毫秒。"),
        ERRORS("查找包含错误调用的链路或出错的调用片段。");

        final String description;

        Operation(String description) {
            this.description = description;
        }

        boolean search() {
            return this != GET && this != LIST_SERVICES;
        }
    }

    @Override
    public List<HubTool> tools() {
        return Arrays.stream(Operation.values()).<HubTool>map(op -> new Tool(op, schema(op))).toList();
    }

    private static Map<String, Object> schema(Operation op) {
        var required = new ArrayList<>(List.of("datasource"));
        var fields = new LinkedHashMap<String, Object>();
        fields.put("datasource", Schemas.str("Tempo 或 SkyWalking 数据源编码"));
        if (op == Operation.GET) {
            fields.put("traceId", Schemas.str("从搜索结果或日志获得的 Trace ID，请保留原文"));
            required.add("traceId");
        } else {
            fields.put("start", time("开始时间，默认结束前 15 分钟，按秒早于 end，不能在未来"));
            fields.put("end", time("结束时间，默认当前时间"));
        }
        if (op.search()) {
            fields.put("service", Schemas.str("精确匹配服务名，建议先用 trace_list_services 查询"));
            fields.put("endpoint", Schemas.str("精确匹配接口名或 span 名，须同时提供 service"));
            fields.put("minDurationMs", Map.of("type", "integer", "minimum", 1, "maximum", Integer.MAX_VALUE,
                    "description", "最小耗时（毫秒）" + (op == Operation.SLOW_QUERIES ? "，默认 1000" : "")));
        }
        fields.put("limit", Map.of("type", "integer", "minimum", 1, "description",
                "最大条数，受数据源护栏限制" + (op.search() ? "，搜索最多 " + TraceRequest.SEARCH_LIMIT + " 条" : "")));
        var schema = Schemas.object(fields, required.toArray(String[]::new));
        schema.put("additionalProperties", false);
        return schema;
    }

    private static Map<String, Object> time(String text) {
        return Map.of("type", List.of("string", "number"), "description",
                text + "，支持带时区的 ISO 8601、Unix 时间戳（含小数秒）、now 或 now-15m，查询时向下取整到秒");
    }

    private record Tool(Operation op, Map<String, Object> inputSchema) implements HubTool {
        @Override
        public String name() {
            return "trace_" + op.name().toLowerCase(Locale.ROOT);
        }

        @Override
        public String description() {
            return op.description + "只读。用 list_datasources 获取 trace 分组的数据源编码。"
                    + (op.search() ? "Tempo 返回整条链路摘要，SkyWalking 返回调用片段。用 trace_get 查看详情。" : "");
        }

        @Override
        public String toolGroup() {
            return "trace";
        }

        @Override
        public String auditText(Map<String, Object> args) {
            // 不记录 Trace ID、服务名、接口名或用户传入的原始表达式。
            return HubTool.super.auditText(MonitoringParams.auditRange(args, "minDurationMs", Number.class));
        }

        @Override
        public ToolResult call(ToolInvocation inv) {
            checkDatasourceArguments(inv, "包含当前链路工具不支持的参数，请按工具说明填写");
            return ((TraceHandle) inv.handle()).call(op, inv.args());
        }
    }
}
