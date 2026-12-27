package com.mcphub.nacos;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;

/**
 * 注册 Nacos 连接器和工具组，服务端通过 Bean 发现它们。
 */
@AutoConfiguration
public class NacosAutoConfiguration {

    /**
     * Nacos 连接器。
     *
     * @return 连接器实例
     */
    @Bean
    // 连接器的排列顺序：管理后台新增数据源时默认选第一个，list_datasources 的分组说明也按这个顺序（MySQL、Redis、达梦、Nacos）
    @Order(40)
    public NacosConnector nacosConnector() {
        return new NacosConnector();
    }

    /**
     * Nacos 工具提供者。
     *
     * @return nacos_* 工具的提供者
     */
    @Bean
    public NacosToolProvider nacosToolProvider() {
        return new NacosToolProvider();
    }
}
