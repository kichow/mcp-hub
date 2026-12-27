package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.lettuce.core.resource.ClientResources;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

/**
 * B12：所有 Redis 句柄共用一套 ClientResources，应用停止时由自动配置关闭。
 */
class RedisAutoConfigurationTest {

    @Test
    void b12SharedResourcesClosedWithTheContext() {
        ClientResources resources;
        try (var ctx = new AnnotationConfigApplicationContext(RedisAutoConfiguration.class)) {
            resources = ctx.getBean(ClientResources.class);
            assertSame(resources, ctx.getBean(RedisConnector.class).resources());
            assertFalse(resources.eventExecutorGroup().isShuttingDown());
        }
        assertTrue(resources.eventExecutorGroup().isShuttingDown());
    }
}
