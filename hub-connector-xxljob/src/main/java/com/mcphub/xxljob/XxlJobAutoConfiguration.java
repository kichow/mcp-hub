package com.mcphub.xxljob;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;

@AutoConfiguration
public class XxlJobAutoConfiguration {
    @Bean
    @Order(120)
    public XxlJobConnector xxlJobConnector() {
        return new XxlJobConnector();
    }

    @Bean
    public XxlJobToolProvider xxlJobToolProvider() {
        return new XxlJobToolProvider();
    }
}
