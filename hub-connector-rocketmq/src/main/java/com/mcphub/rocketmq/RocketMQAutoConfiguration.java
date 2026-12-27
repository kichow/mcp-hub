package com.mcphub.rocketmq;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;

@AutoConfiguration
public class RocketMQAutoConfiguration {

    @Bean
    @Order(90)
    public RocketMQConnector rocketMQConnector() {
        return new RocketMQConnector();
    }

    @Bean
    public RocketMQToolProvider rocketMQToolProvider() {
        return new RocketMQToolProvider();
    }
}
