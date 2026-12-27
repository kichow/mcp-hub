package com.mcphub.loki;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.monitoring.MonitoringConnector;

public final class LokiConnector extends MonitoringConnector {
    public LokiConnector() {
        super("Loki", "/loki", "例如 http://loki:3100 或 https://logs.example.com/proxy，可带 /loki/api/v1 后缀");
    }

    @Override
    public String notice() {
        return "只读查询。授权范围是该数据源可读的全部日志和指标，请按租户或只读网关隔离。"
                + "环境字段不会自动添加 LogQL 条件。最大查询跨度未配置时为 " + DEFAULT_RANGE_HOURS + " 小时。";
    }

    @Override
    public LokiHandle open(DatasourceDef def, GuardPolicy policy) {
        return new LokiHandle(http(def, policy), policy);
    }
}
