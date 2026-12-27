package com.mcphub.clickhouse;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;

@AutoConfiguration
public class ClickHouseAutoConfiguration {

    @Bean
    @Order(60)
    public ClickHouseConnector clickHouseConnector() {
        ClickHouseConnector connector = new ClickHouseConnector();
        connector.warmUp();
        return connector;
    }
}
