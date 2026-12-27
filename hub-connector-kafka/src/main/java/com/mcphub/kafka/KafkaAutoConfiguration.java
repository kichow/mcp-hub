package com.mcphub.kafka;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;

@AutoConfiguration
public class KafkaAutoConfiguration {

    @Bean
    @Order(70)
    public KafkaConnector kafkaConnector() {
        return new KafkaConnector();
    }

    @Bean
    public KafkaToolProvider kafkaToolProvider() {
        return new KafkaToolProvider();
    }
}
