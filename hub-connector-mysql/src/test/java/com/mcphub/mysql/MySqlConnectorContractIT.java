package com.mcphub.mysql;

import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorContractTest;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import java.util.Map;

class MySqlConnectorContractIT extends ConnectorContractTest {

    @Override
    protected Connector connector() {
        return new MySqlConnector();
    }

    @Override
    protected DatasourceDef reachableDef() {
        return TestMysql.def(Env.TEST, Map.of());
    }

    @Override
    protected DatasourceDef unreachableDef() {
        return TestMysql.unreachableDef();
    }
}
