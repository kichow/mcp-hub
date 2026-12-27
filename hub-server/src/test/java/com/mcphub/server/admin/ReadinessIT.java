package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.http.HttpMethod;

/**
 * C2、C13：就绪探针包含数据源快照的刷新状态，启动后已同步刷新过一次，所以直接是 UP；仍不返回组件明细。
 */
class ReadinessIT extends AdminApiTestBase {

    @Autowired
    HealthEndpointGroups groups;

    @Test
    void c2ReadinessGroupIncludesDatasourceRefresh() {
        assertTrue(groups.get("readiness").isMember("datasourceRefresh"));
        // 存活探针不看平台库，库短暂不可用时不重启实例
        assertFalse(groups.get("liveness").isMember("datasourceRefresh"));
    }

    @Test
    void c13ReadinessUpAfterStartup() {
        Resp r = raw(HttpMethod.GET, "/actuator/health/readiness", null, null);
        assertEquals(200, r.status(), r.body());
        assertEquals("UP", json(r).get("status").asString());
        assertFalse(r.body().contains("datasourceRefresh"), r.body());
        assertEquals(200, raw(HttpMethod.GET, "/actuator/health/liveness", null, null).status());
    }
}
