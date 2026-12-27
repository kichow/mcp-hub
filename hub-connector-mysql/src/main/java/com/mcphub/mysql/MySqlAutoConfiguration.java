package com.mcphub.mysql;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;

/**
 * 注册 MySQL 连接器，服务端通过 Bean 发现它。
 */
@AutoConfiguration
public class MySqlAutoConfiguration {

    /**
     * MySQL 连接器。
     *
     * @return 连接器实例
     */
    @Bean
    // 连接器的排列顺序：管理后台新增数据源时默认选第一个，list_datasources 的分组说明也按这个顺序（MySQL、Redis、达梦、Nacos）
    @Order(10)
    public MySqlConnector mySqlConnector() {
        MySqlConnector connector = new MySqlConnector();
        // 启动时预热护栏，首次调用不再承担解析器的类加载耗时
        connector.warmUp();
        return connector;
    }
}
