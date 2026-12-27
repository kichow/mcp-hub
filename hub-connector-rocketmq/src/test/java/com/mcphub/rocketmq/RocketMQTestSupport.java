package com.mcphub.rocketmq;

import com.mcphub.core.Caller;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.HubTool;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolResult;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.json.JsonMapper;

final class RocketMQTestSupport {
    static final GuardPolicy POLICY = new GuardPolicy(50, 100, 8, PrecheckMode.OFF, 1000, 1000, 2000, 256 * 1024,
            true, List.of(new MaskRule("phone", MaskStrategy.PHONE)));
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final DataPermission GRANT = new DataPermission(Set.of(), Set.of("pay_order_"), Set.of(), false);

    static DatasourceDef def(String servers, boolean messages) {
        return def(servers, messages, Map.of());
    }

    static DatasourceDef def(String servers, boolean messages, Map<String, String> extra) {
        var cfg = new HashMap<>(Map.of("namesrvAddr", servers, "allowedTopicPrefixes", "pay_",
                "allowedGroupPrefixes", "worker-", "allowMessageRead", Boolean.toString(messages)));
        cfg.putAll(extra);
        return new DatasourceDef(1, "events", "消息", "rocketmq", Env.TEST, null, cfg, Map.of(), GuardOverrides.none(), true, false, 1);
    }

    static HubTool tool(String name) {
        return new RocketMQToolProvider().tools().stream().filter(t -> t.name().equals("rocketmq_" + name)).findFirst()
                .orElseThrow();
    }

    static ToolResult call(DatasourceDef ds, String name, Map<String, Object> args, DataPermission grant) {
        var params = new HashMap<>(args);
        params.put("datasource", ds.code());
        try (var handle = new RocketMQConnector().open(ds, POLICY)) {
            return tool(name).call(new ToolInvocation(new Caller(1, "tester"), ds, handle, POLICY, params, grant));
        }
    }

    private RocketMQTestSupport() {}
}
