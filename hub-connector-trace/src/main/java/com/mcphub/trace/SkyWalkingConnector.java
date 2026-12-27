package com.mcphub.trace;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.monitoring.MonitoringConnector;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.Map;

public final class SkyWalkingConnector extends MonitoringConnector {
    public SkyWalkingConnector() {
        super("SkyWalking", "", "填写 OAP 查询地址，例如 http://oap:12800，可含网关路径或 /graphql 后缀");
    }

    @Override
    protected String apiSuffix() {
        return "/graphql";
    }

    @Override
    protected FieldSpec scopeField() {
        return new FieldSpec("timeZone", "OAP 时区", FieldType.STRING, false, false, "UTC", null,
                "与 OAP 服务端时区保持一致，例如 UTC 或 Asia/Shanghai", false, false);
    }

    @Override
    public String toolGroup() {
        return "trace";
    }

    @Override
    public String notice() {
        return "只读。授权后可查询该 OAP 可见的全部服务和链路，请使用隔离的只读网关。"
                + "搜索按调用片段返回，同一 Trace ID 可有多条结果。按 ID 查详情不限定时间。";
    }

    @Override
    public void validateConfig(Map<String, String> config) {
        super.validateConfig(config);
        zone(config);
    }

    private static ZoneId zone(Map<String, String> config) {
        if (config.containsKey("tenantId")) {
            throw new IllegalArgumentException("SkyWalking 不支持配置 Tempo 租户");
        }
        try {
            return ZoneId.of(config.getOrDefault("timeZone", "UTC"));
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("OAP 时区无效，请填写 UTC 或 Asia/Shanghai 等有效时区");
        }
    }

    @Override
    public TraceHandle open(DatasourceDef def, GuardPolicy policy) {
        ZoneId zone = zone(def.config());
        return new SkyWalkingHandle(http(def, policy), policy, zone);
    }
}
