package com.mcphub.redis;

import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorContractTest;
import com.mcphub.core.DatasourceDef;

class RedisConnectorContractIT extends ConnectorContractTest {

    @Override
    protected Connector connector() {
        return new RedisConnector();
    }

    @Override
    protected DatasourceDef reachableDef() {
        return TestRedis.def();
    }

    @Override
    protected DatasourceDef unreachableDef() {
        return TestRedis.unreachableDef();
    }
}
