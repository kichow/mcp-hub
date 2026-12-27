package com.mcphub.nacos;

import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorContractTest;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import java.util.Map;

class NacosConnectorContractIT extends ConnectorContractTest {

    @Override
    protected Connector connector() {
        return new NacosConnector();
    }

    @Override
    protected DatasourceDef reachableDef() {
        return TestNacos.v2(true).def(Map.of());
    }

    @Override
    protected DatasourceDef unreachableDef() {
        // 端口是关闭的
        return new DatasourceDef(2, "down", "down", "nacos", Env.TEST, null,
                Map.of("serverAddr", "127.0.0.1:1", "username", "u"), Map.of("password", "x"),
                GuardOverrides.none(), true, false, 1);
    }
}
