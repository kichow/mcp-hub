package com.mcphub.trace;

import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.SensitiveText;
import com.mcphub.core.ToolResult;
import com.mcphub.core.monitoring.MonitoringHttp;
import com.mcphub.trace.TraceToolProvider.Operation;
import java.time.Instant;
import java.util.Map;

/** 每次调用独立创建结果页。连接句柄只保留线程安全的 HTTP 客户端和不变的查询配置。 */
public abstract class TraceHandle implements ConnectorHandle {
    final MonitoringHttp http;
    private final GuardPolicy policy;
    private final SensitiveText redactor;

    TraceHandle(MonitoringHttp http, GuardPolicy policy) {
        this.http = http;
        this.policy = policy;
        redactor = new SensitiveText(policy);
    }

    @Override
    public final void ping() {
        // 用业务查询接口验证凭据和响应结构，空集群也能通过。
        call(Operation.LIST_SERVICES, Map.of("limit", 1, "start", "now-1m"));
    }

    final ToolResult call(Operation op, Map<String, Object> args) {
        var request = TraceRequest.of(op, args, policy, http.maxHours(), Instant.now());
        var page = new TracePage(request, policy, redactor, searchResultType());
        execute(request, page);
        return page.result.finish();
    }

    abstract String searchResultType();

    abstract void execute(TraceRequest request, TracePage page);

    @Override
    public final void close() {
        http.close();
    }
}
