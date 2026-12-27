package com.mcphub.xxljob;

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

public final class XxlJobToolProvider implements ToolProvider {
    enum Operation {
        LIST_EXECUTORS("列出执行器的 groupId、AppName 和登记地址数量。数量不代表在线节点数。"),
        LIST_JOBS("按执行器、任务名称或 Handler 和启停状态查任务，返回 jobId 和调度计划。"),
        GET_JOB("按 jobId 查任务的调度时间、路由、阻塞策略、超时和重试次数。"),
        LIST_LOGS("按触发时间查调度记录，区分调度失败、执行失败和未结束的任务。"),
        GET_LOG("按 logId 查看单次调度和执行结果。按 ID 查询不限时间，执行结果消息默认不返回。"),
        FAILED_JOBS("按触发时间、执行器和任务汇总失败记录，分别统计调度和执行失败次数，重试单独计数。");

        final String description;

        Operation(String description) {
            this.description = description;
        }

        boolean detail() {
            return this == GET_JOB || this == GET_LOG;
        }

        boolean timeRange() {
            return this == LIST_LOGS || this == FAILED_JOBS;
        }
    }

    @Override
    public List<HubTool> tools() {
        return Arrays.stream(Operation.values()).<HubTool>map(op -> new Tool(op, schema(op))).toList();
    }

    private static Map<String, Object> schema(Operation op) {
        var required = new ArrayList<>(List.of("datasource"));
        var fields = new LinkedHashMap<String, Object>();
        fields.put("datasource", Schemas.str("XXL-JOB 数据源编码"));
        if (!op.detail()) {
            fields.put("appName", Schemas.str("精确匹配执行器 AppName，区分大小写"));
            fields.put("groupId", id("执行器 ID"));
            fields.put("limit", Map.of("type", "integer", "minimum", 1, "description", "返回条数，受数据源护栏限制"));
        }
        if (op == Operation.LIST_JOBS) {
            fields.put("keyword", Schemas.str("任务名称或 Handler 包含的文本，不使用通配符"));
            fields.put("enabled", Map.of("type", "boolean", "description", "true 仅查已启用，false 仅查已停用"));
        }
        if (op.timeRange() || op == Operation.GET_JOB) {
            fields.put("jobId", id("任务 ID"));
        }
        if (op == Operation.GET_JOB) {
            required.add("jobId");
        }
        if (op.timeRange()) {
            fields.put("start", time("开始时间，默认结束前 1 小时"));
            fields.put("end", time("结束时间，默认当前时间"));
        }
        if (op == Operation.LIST_LOGS) {
            fields.put("status", Map.of("type", "string", "enum", List.of("SUCCESS", "FAILED", "RUNNING", "PENDING"),
                    "description", "成功、失败、等待执行结果或等待调度结果。不填查全部"));
        }
        if (op == Operation.GET_LOG) {
            required.add("logId");
            fields.put("logId", Map.of("type", List.of("string", "integer"), "description",
                    "日志 ID，建议原样传入 xxljob_list_logs 返回的字符串，避免大整数丢失精度"));
            fields.put("includeMessage", Map.of("type", "boolean", "default", false,
                    "description", "仅数据源允许时可设为 true，附带脱敏后的执行结果消息"));
        }
        var schema = Schemas.object(fields, required.toArray(String[]::new));
        schema.put("additionalProperties", false);
        return schema;
    }

    private static Map<String, Object> id(String label) {
        return Map.of("type", "integer", "minimum", 1, "maximum", Integer.MAX_VALUE, "description", label);
    }

    private static Map<String, Object> time(String text) {
        return Map.of("type", List.of("string", "integer"), "description",
                text + "，支持带时区的 ISO 8601、Unix 时间戳、now 或 now-1h 等相对时间");
    }

    private record Tool(Operation op, Map<String, Object> inputSchema) implements HubTool {
        @Override
        public String name() {
            return "xxljob_" + op.name().toLowerCase(Locale.ROOT);
        }

        @Override
        public String description() {
            return "只读查询 XXL-JOB。" + op.description + "用 list_datasources 查看授权的执行器前缀。";
        }

        @Override
        public String toolGroup() {
            return "xxljob";
        }

        @Override
        public String auditText(Map<String, Object> args) {
            return HubTool.super.auditText(MonitoringParams.auditRange(args, "includeMessage", Boolean.class));
        }

        @Override
        public ToolResult call(ToolInvocation inv) {
            checkDatasourceArguments(inv, "包含当前 XXL-JOB 工具不支持的参数");
            return ((XxlJobHandle) inv.handle()).query(op, inv.args(), inv.permission().readSchemas());
        }
    }
}
