package com.mcphub.prometheus;

import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.SensitiveText;
import com.mcphub.core.ToolResult;
import com.mcphub.core.monitoring.MonitoringHttp;
import com.mcphub.prometheus.PrometheusToolProvider.Operation;
import java.time.Instant;
import java.util.Map;

public final class PrometheusHandle implements ConnectorHandle {
    private final MonitoringHttp http;
    private final GuardPolicy policy;
    private final SensitiveText redactor;

    PrometheusHandle(MonitoringHttp http, GuardPolicy policy) {
        this.http = http;
        this.policy = policy;
        redactor = new SensitiveText(policy);
    }

    @Override
    public void ping() {
        // 只探测查询 API，无需授权管理端点或依赖现存指标。
        call(Operation.QUERY, Map.of("query", "vector(1)", "limit", 1));
    }

    ToolResult call(Operation op, Map<String, Object> args) {
        var req = PrometheusRequest.of(op, args, policy, http.maxHours(), Instant.now());
        return new PrometheusResult(req, policy, redactor).read(http.read(req.path(), req.form()));
    }

    @Override
    public void close() {
        http.close();
    }
}
