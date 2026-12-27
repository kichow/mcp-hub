package com.mcphub.dm;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 达梦集成测试共用的连接信息和测试数据。仅用于可销毁的独立测试实例。只在提供了环境变量
 * HUB_DM_TEST_URL（如 jdbc:dm://host:5236）、HUB_DM_TEST_USER、HUB_DM_TEST_PASSWORD 时使用；
 * 测试会删除并重建 HUB_IT 和 HUB_IT_SECRET，账号需要管理测试模式、表和物化视图的权限。
 */
final class TestDm {

    // 引用这个类的测试类都按它启用
    static final String URL_ENV = "HUB_DM_TEST_URL";

    static final String SCHEMA = "HUB_IT";

    static final String URL = System.getenv(URL_ENV);
    static final String USER = System.getenv("HUB_DM_TEST_USER");
    static final String PASSWORD = System.getenv("HUB_DM_TEST_PASSWORD");

    // 与平台默认值一致的护栏默认值，带手机号脱敏规则
    static final GuardDefaults DEFAULTS = new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024,
            List.of(new MaskRule(".*(phone|mobile).*", MaskStrategy.PHONE)), 8L * 1024 * 1024, null);

    // 从连接地址里拆出的主机和端口，数据源配置按字段填写
    private static final String HOST;
    private static final String PORT;

    static {
        Matcher address = Pattern.compile("jdbc:dm://([^:/?]+)(?::(\\d+))?.*").matcher(URL);
        if (!address.matches()) {
            throw new IllegalStateException(URL_ENV + " 应形如 jdbc:dm://host:5236");
        }
        HOST = address.group(1);
        PORT = address.group(2) == null ? "5236" : address.group(2);
        try (Connection conn = DriverManager.getConnection(URL, USER, PASSWORD); Statement st = conn.createStatement()) {
            dropSchema(st);
            st.execute("CREATE SCHEMA " + SCHEMA);
            st.execute("CREATE TABLE HUB_IT.USERS (ID BIGINT PRIMARY KEY, NAME VARCHAR(50), PHONE VARCHAR(20))");
            st.execute("COMMENT ON TABLE HUB_IT.USERS IS '用户表'");
            st.execute("INSERT INTO HUB_IT.USERS VALUES (1, 'a', '13812345678')");
            st.execute("INSERT INTO HUB_IT.USERS VALUES (2, 'b', '13900001111')");
            st.execute("INSERT INTO HUB_IT.USERS VALUES (3, 'c', '13700002222')");
            st.execute("CREATE TABLE HUB_IT.UNICODE_TEXT (ID INT PRIMARY KEY, BODY CLOB)");
            st.execute("CREATE TABLE HUB_IT.BIG (ID BIGINT PRIMARY KEY, V INT)");
            st.execute("INSERT INTO HUB_IT.BIG SELECT LEVEL, LEVEL FROM DUAL CONNECT BY LEVEL <= 100000");
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection conn = DriverManager.getConnection(URL, USER, PASSWORD);
                 Statement st = conn.createStatement()) {
                dropSchema(st);
            } catch (SQLException ignored) {
                // 退出时清理失败不影响测试结果，下次运行开头会再删一次
            }
        }));
    }

    private TestDm() {
    }

    // 删除上次可能残留的测试模式，不存在时忽略
    private static void dropSchema(Statement st) {
        try {
            st.execute("DROP SCHEMA " + SCHEMA + " CASCADE");
        } catch (SQLException ignored) {
            // 模式不存在
        }
    }

    // 用测试账号构造数据源；测试账号能写，用来验证会话确实只读
    static DatasourceDef def(Env env, Map<String, String> extraConfig) {
        Map<String, String> config = new HashMap<>(Map.of("host", HOST, "port", PORT, "defaultSchema",
                SCHEMA, "username", USER));
        config.putAll(extraConfig);
        return new DatasourceDef(1, "it", "it", "dm", env, null, config, Map.of("password", PASSWORD),
                GuardOverrides.none(), true, false, 1);
    }

    // 不可达的数据源：端口是关闭的
    static DatasourceDef unreachableDef() {
        return new DatasourceDef(2, "down", "down", "dm", Env.TEST, null,
                Map.of("host", "127.0.0.1", "port", "1", "defaultSchema", SCHEMA, "username", "u"),
                Map.of("password", "x"), GuardOverrides.none(), true, false, 1);
    }

    static GuardPolicy policy(DatasourceDef def, GuardOverrides overrides) {
        return GuardPolicy.resolve(DEFAULTS, overrides, def.env(), "sql");
    }
}
