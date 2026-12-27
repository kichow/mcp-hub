package com.mcphub.mysql;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import com.mcphub.core.PrecheckMode;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.testcontainers.mysql.MySQLContainer;

/**
 * 集成测试共用的 MySQL 容器和测试数据，同一个 JVM 里只启动一次，由 Testcontainers 在退出时清理。
 */
final class TestMysql {

    static final MySQLContainer CONTAINER = new MySQLContainer("mysql:8.4").withUsername("root");

    // 与平台默认值一致的护栏默认值，带手机号脱敏规则
    static final GuardDefaults DEFAULTS = new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024,
            List.of(new MaskRule(".*(phone|mobile).*", MaskStrategy.PHONE)), 8L * 1024 * 1024, null);

    static {
        CONTAINER.start();
        try (Connection conn = DriverManager.getConnection(CONTAINER.getJdbcUrl(), "root", CONTAINER.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("CREATE DATABASE app");
            st.execute("CREATE DATABASE invest");
            st.execute("CREATE TABLE app.users (id bigint PRIMARY KEY, phone varchar(20), name varchar(50)) "
                    + "COMMENT='用户表'");
            st.execute("INSERT INTO app.users VALUES (1,'13812345678','a'),(2,'13900001111','b'),(3,'13700002222','c')");
            st.execute("CREATE TABLE app.big (id bigint PRIMARY KEY AUTO_INCREMENT, v int) COMMENT='大表'");
            st.execute("SET SESSION cte_max_recursion_depth = 200000");
            st.execute("INSERT INTO app.big (v) WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq "
                    + "WHERE n < 120000) SELECT n FROM seq");
            st.execute("ANALYZE TABLE app.big");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private TestMysql() {
    }

    // 绕过连接器直接用 root 连库，准备测试数据或查看服务端状态
    static Connection root() throws SQLException {
        return DriverManager.getConnection(CONTAINER.getJdbcUrl(), "root", CONTAINER.getPassword());
    }

    // 用 root 执行若干条语句
    static void exec(String... sqls) {
        try (Connection conn = root(); Statement st = conn.createStatement()) {
            for (String sql : sqls) {
                st.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // 用 root 账号构造数据源，root 有写权限，用来验证连接确实是只读的
    static DatasourceDef def(Env env, Map<String, String> extraConfig) {
        Map<String, String> config = new java.util.HashMap<>(Map.of("host", CONTAINER.getHost(), "port",
                String.valueOf(CONTAINER.getMappedPort(3306)), "defaultSchema", "app", "username", "root"));
        config.putAll(extraConfig);
        return new DatasourceDef(1, "it", "it", "mysql", env, null, config, Map.of("password", CONTAINER.getPassword()),
                GuardOverrides.none(), true, false, 1);
    }

    // 不可达的数据源：端口是关闭的
    static DatasourceDef unreachableDef() {
        return new DatasourceDef(2, "down", "down", "mysql", Env.TEST, null,
                Map.of("host", "127.0.0.1", "port", "1", "username", "root"), Map.of("password", "x"),
                GuardOverrides.none(), true, false, 1);
    }

    static GuardPolicy policy(DatasourceDef def, GuardOverrides overrides) {
        return GuardPolicy.resolve(DEFAULTS, overrides, def.env(), "sql");
    }

    static GuardOverrides precheck(PrecheckMode mode) {
        return new GuardOverrides(null, null, null, mode, null, null, null);
    }
}
