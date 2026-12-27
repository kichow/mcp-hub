package com.mcphub.dm;

import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorContractTest;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import java.util.Map;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

@EnabledIfEnvironmentVariable(named = "HUB_DM_TEST_URL", matches = ".+",
        disabledReason = "未设置 HUB_DM_TEST_URL，没有达梦测试库，跳过达梦集成测试")
class DmConnectorContractIT extends ConnectorContractTest {

    @Override
    protected Connector connector() {
        return new DmConnector();
    }

    @Override
    protected DatasourceDef reachableDef() {
        return TestDm.def(Env.TEST, Map.of());
    }

    @Override
    protected DatasourceDef unreachableDef() {
        return TestDm.unreachableDef();
    }
}
