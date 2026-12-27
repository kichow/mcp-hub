package com.mcphub.prometheus;

import com.mcphub.core.Caller;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.HubTool;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolResult;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

final class PrometheusTestSupport {

    static final GuardPolicy POLICY = policy(2000, 256 * 1024, 5);
    static final JsonMapper JSON = JsonMapper.builder().build();

    private PrometheusTestSupport() {
    }

    static GuardPolicy policy(int chars, int bytes, int timeout) {
        return new GuardPolicy(200, 1000, timeout, PrecheckMode.OFF, 100000, 1000, chars, bytes, true, List.of());
    }

    static DatasourceDef def(String url, Map<String, String> settings, Map<String, String> secrets) {
        var config = new HashMap<>(settings);
        config.put("baseUrl", url);
        return new DatasourceDef(1, "metrics", "监控", "prometheus", Env.TEST, null, config, secrets,
                GuardOverrides.none(), true, false, 1);
    }

    static HubTool tool(String name) {
        return new PrometheusToolProvider().tools().stream().filter(t -> t.name().equals("prometheus_" + name)).findFirst()
                .orElseThrow();
    }

    static ToolResult call(DatasourceDef ds, GuardPolicy policy, String name, Map<String, Object> args) {
        var params = new HashMap<>(args);
        params.put("datasource", ds.code());
        try (var handle = new PrometheusConnector().open(ds, policy)) {
            return tool(name).call(new ToolInvocation(new Caller(1, "tester"), ds, handle, policy, params,
                    DataPermission.grantedOnly()));
        }
    }
}
