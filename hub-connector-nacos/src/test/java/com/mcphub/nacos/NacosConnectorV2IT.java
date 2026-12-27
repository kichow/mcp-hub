package com.mcphub.nacos;

import org.junit.jupiter.api.AfterAll;

/**
 * Nacos 2.x 服务端上的集成测试。
 */
class NacosConnectorV2IT extends NacosConnectorITBase {

    @Override
    protected TestNacos.Server server(boolean auth) {
        return TestNacos.v2(auth);
    }

    @AfterAll
    static void releaseContainers() {
        // 开启鉴权的容器与 NacosConnectorContractIT 共用，交给 Testcontainers 回收。
        TestNacos.stop(2, false);
    }
}
