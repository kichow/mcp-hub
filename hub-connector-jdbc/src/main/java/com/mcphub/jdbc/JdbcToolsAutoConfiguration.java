package com.mcphub.jdbc;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * 注册关系库工具组，服务端无需知道具体的连接器。
 */
@AutoConfiguration
public class JdbcToolsAutoConfiguration {

    /**
     * 关系库工具提供者。
     *
     * @return sql_* 工具的提供者
     */
    @Bean
    public SqlToolProvider sqlToolProvider() {
        return new SqlToolProvider();
    }
}
