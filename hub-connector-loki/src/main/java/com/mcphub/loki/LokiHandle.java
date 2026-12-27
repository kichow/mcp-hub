package com.mcphub.loki;

import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.SensitiveText;
import com.mcphub.core.ToolResult;
import com.mcphub.core.monitoring.MonitoringHttp;
import com.mcphub.loki.LokiToolProvider.Operation;
import java.time.Instant;
import java.util.Map;

public final class LokiHandle implements ConnectorHandle {
    private final MonitoringHttp http;
    private final GuardPolicy policy;
    private final SensitiveText redactor;

    LokiHandle(MonitoringHttp http, GuardPolicy policy) {
        this.http = http;
        this.policy = policy;
        redactor = new SensitiveText(policy);
    }

    @Override
    public void ping() {
        // 查询端点会检查租户和鉴权。仅检查 /ready 无法发现凭据错误，也不适用于只代理查询的网关。
        call(Operation.LABELS, Map.of("start", "now-5m", "limit", 1));
    }

    ToolResult call(Operation op, Map<String, Object> args) {
        LokiRequest req = LokiRequest.of(op, args, policy, http.maxHours(), Instant.now());
        return new LokiResult(req, policy, redactor).read(http.read(req.path(), null));
    }

    @Override
    public void close() {
        http.close();
    }
}
