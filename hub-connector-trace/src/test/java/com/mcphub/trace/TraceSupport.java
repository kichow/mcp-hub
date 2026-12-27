package com.mcphub.trace;

import com.mcphub.core.Caller;
import com.mcphub.core.Connector;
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

final class TraceSupport {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final GuardPolicy POLICY = policy(1000, 2000, 262144, 8);
    static final String ID = "1dd75c8a412245c19a4d1e8780dcee72";
    static final String SW_ID = "1a2b3c4d.15.16412300000000012";
    static final String SERVICE = "order-api";

    private TraceSupport() {}

    static GuardPolicy policy(int rows, int chars, int bytes, int timeout) {
        return new GuardPolicy(Math.min(200, rows), rows, timeout, PrecheckMode.OFF, 100000, 1000, chars, bytes,
                true, List.of());
    }

    static DatasourceDef def(Connector connector, String base, Map<String, String> settings, Map<String, String> secrets) {
        var config = new HashMap<>(settings);
        config.put("baseUrl", base);
        return new DatasourceDef(1, "apm-test", "链路", connector.type(), Env.TEST, null, config, secrets,
                GuardOverrides.none(), true, false, 1);
    }

    static HubTool tool(String key) {
        return new TraceToolProvider().tools().stream().filter(t -> t.name().equals("trace_" + key)).findFirst().orElseThrow();
    }

    static ToolResult call(Connector connector, DatasourceDef def, GuardPolicy policy, String key, Map<String, Object> args) {
        var params = new HashMap<>(args);
        params.put("datasource", def.code());
        try (var handle = connector.open(def, policy)) {
            return tool(key).call(new ToolInvocation(new Caller(1, "fixture"), def, handle, policy, params,
                    DataPermission.grantedOnly()));
        }
    }
}
