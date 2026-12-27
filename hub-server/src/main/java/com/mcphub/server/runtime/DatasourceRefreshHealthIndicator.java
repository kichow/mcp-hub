package com.mcphub.server.runtime;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * 数据源快照的刷新状态：最近一次刷新失败（或从未成功）时为 DOWN。
 * 加入就绪探针（readiness），不加入存活探针，平台库短暂不可用时实例退出负载均衡但不被重启。
 */
@Component("datasourceRefresh")
public class DatasourceRefreshHealthIndicator implements HealthIndicator {

    private final DatasourceRuntime runtime;

    public DatasourceRefreshHealthIndicator(DatasourceRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public Health health() {
        DatasourceRuntime.RefreshStatus s = runtime.refreshStatus();
        Health.Builder b = s.ok() ? Health.up() : Health.down();
        // 明细只在开启 show-details 时输出；默认配置下健康检查只返回状态
        if (s.lastSuccess() != null) {
            b.withDetail("lastSuccess", s.lastSuccess().toString());
        }
        if (s.error() != null) {
            b.withDetail("error", s.error());
        }
        return b.build();
    }
}
