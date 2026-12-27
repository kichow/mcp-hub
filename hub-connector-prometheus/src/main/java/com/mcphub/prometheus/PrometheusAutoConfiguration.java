package com.mcphub.prometheus;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;

@AutoConfiguration
public class PrometheusAutoConfiguration {

    @Bean
    @Order(80)
    public PrometheusConnector prometheusConnector() {
        return new PrometheusConnector();
    }

    @Bean
    public PrometheusToolProvider prometheusToolProvider() {
        return new PrometheusToolProvider();
    }
}
