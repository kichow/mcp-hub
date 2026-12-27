package com.mcphub.redis;

import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.annotation.Order;

/**
 * 注册 Redis 连接器和工具组，服务端通过 Bean 发现它们。
 */
@AutoConfiguration
public class RedisAutoConfiguration {

    /**
     * 所有 Redis 句柄共用的线程池等资源，应用停止时关闭。
     *
     * @return 共享的 ClientResources
     */
    @Bean(destroyMethod = "shutdown")
    public ClientResources redisClientResources() {
        return DefaultClientResources.create();
    }

    /**
     * Redis 连接器。
     *
     * @param redisClientResources 共享的 ClientResources
     * @return 连接器实例
     */
    @Bean
    // 连接器的排列顺序：管理后台新增数据源时默认选第一个，list_datasources 的分组说明也按这个顺序（MySQL、Redis、达梦、Nacos）
    @Order(20)
    public RedisConnector redisConnector(ClientResources redisClientResources) {
        return new RedisConnector(redisClientResources);
    }

    /**
     * Redis 工具提供者。
     *
     * @return redis_* 工具的提供者
     */
    @Bean
    public RedisToolProvider redisToolProvider() {
        return new RedisToolProvider();
    }
}
