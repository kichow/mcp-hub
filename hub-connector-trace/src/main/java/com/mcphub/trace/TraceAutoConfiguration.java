package com.mcphub.trace;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;

@AutoConfiguration
public class TraceAutoConfiguration {
    @Bean
    @Order(100)
    public TempoConnector tempoConnector() {
        return new TempoConnector();
    }

    @Bean
    @Order(110)
    public SkyWalkingConnector skyWalkingConnector() {
        return new SkyWalkingConnector();
    }

    @Bean
    public TraceToolProvider traceToolProvider() {
        return new TraceToolProvider();
    }
}
