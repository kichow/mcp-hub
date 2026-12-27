package com.mcphub.loki;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;

@AutoConfiguration
public class LokiAutoConfiguration {

    @Bean
    @Order(50)
    public LokiConnector lokiConnector() {
        return new LokiConnector();
    }

    @Bean
    public LokiToolProvider lokiToolProvider() {
        return new LokiToolProvider();
    }
}
