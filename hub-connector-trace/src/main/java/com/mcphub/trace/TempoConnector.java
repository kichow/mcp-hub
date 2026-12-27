package com.mcphub.trace;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.monitoring.MonitoringConnector;

public final class TempoConnector extends MonitoringConnector {
    public TempoConnector() {
        super("Tempo", "", "填写 Tempo 查询前端地址，例如 http://tempo:3200，可含网关路径或 /api 后缀。不要填 OTLP 采集端口");
    }

    @Override
    protected String apiSuffix() {
        return "/api";
    }

    @Override
    public String toolGroup() {
        return "trace";
    }

    @Override
    public String notice() {
        return "只读。授权后可查询该数据源可见的全部服务和链路，请按租户或网关隔离。"
                + "环境和服务筛选不用于权限隔离。按 Trace ID 查详情不限定时间。";
    }

    @Override
    public TraceHandle open(DatasourceDef def, GuardPolicy policy) {
        return new TempoHandle(http(def, policy), policy);
    }
}
