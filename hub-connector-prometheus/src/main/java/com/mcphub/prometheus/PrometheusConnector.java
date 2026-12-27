package com.mcphub.prometheus;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.monitoring.MonitoringConnector;

public final class PrometheusConnector extends MonitoringConnector {
    public PrometheusConnector() {
        super("Prometheus", "", "例如 http://prometheus:9090 或 https://metrics.example.com/proxy，可带 /api/v1 后缀");
    }

    @Override
    public String notice() {
        return "只读查询。授权范围包括该数据源可读的所有指标、告警和采集目标，请按租户或只读网关隔离。"
                + "环境不会自动添加到 PromQL。默认最大起止跨度为 " + DEFAULT_RANGE_HOURS + " 小时，不限制 PromQL 内部回看窗口。";
    }

    @Override
    public PrometheusHandle open(DatasourceDef def, GuardPolicy policy) {
        return new PrometheusHandle(http(def, policy), policy);
    }
}
