package com.mcphub.nacos;

import org.junit.jupiter.api.AfterAll;

/**
 * Nacos 3.x 服务端上的集成测试。
 */
class NacosConnectorV3IT extends NacosConnectorITBase {

    @Override
    protected TestNacos.Server server(boolean auth) {
        return TestNacos.v3(auth);
    }

    @AfterAll
    static void releaseContainers() {
        TestNacos.stop(3, false);
        TestNacos.stop(3, true);
    }
}
