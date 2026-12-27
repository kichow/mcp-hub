package com.mcphub.server.support;

import java.util.TimeZone;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.mysql.MySQLContainer;

/**
 * 集成测试基类：启动 MySQL 8.4 容器，Flyway 自动建表，主密钥用固定测试值；另外注册测试专用的假连接器。
 */
@SpringBootTest(properties = {
        "hub.master-key=" + MySqlTestBase.TEST_MASTER_KEY,
        "spring.ai.mcp.server.enabled=false",
        "spring.main.banner-mode=off"
})
@Import(FakeConnectorConfig.class)
public abstract class MySqlTestBase {

    /** 测试用主密钥（32 字节的 base64）。 */
    public static final String TEST_MASTER_KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";

    // 单例容器：多个测试类共用缓存的 Spring 上下文，容器需在整个 JVM 内保持运行
    @ServiceConnection
    protected static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4");

    static {
        // 与生产一致，JVM 默认时区固定为 UTC
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        MYSQL.start();
    }

    @Autowired
    protected JdbcClient jdbc;
}
