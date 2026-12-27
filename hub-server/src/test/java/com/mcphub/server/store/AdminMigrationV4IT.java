package com.mcphub.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.support.MySqlTestBase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/**
 * V4 迁移：旧管理员升级为 ADMIN，enabled 折算成状态，飞书字段和唯一键就位。
 */
class AdminMigrationV4IT extends MySqlTestBase {

    @Test
    void v4MigratesV3AdminsKeepingState() throws Exception {
        String db = "v4_upgrade_" + UUID.randomUUID().toString().substring(0, 8);
        String url = "jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getMappedPort(3306) + "/" + db
                + "?useSSL=false&allowPublicKeyRetrieval=true";
        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE " + db);
        }
        try {
            // 先迁到 V3，模拟升级前的平台库，写入一个启用和一个停用的管理员
            Flyway.configure().dataSource(url, "root", MYSQL.getPassword()).target("3").load().migrate();
            try (Connection c = DriverManager.getConnection(url, "root", MYSQL.getPassword());
                 Statement s = c.createStatement()) {
                s.execute("INSERT INTO hub_admin (username, password_hash, enabled) VALUES ('on', 'h1', 1)");
                s.execute("INSERT INTO hub_admin (username, password_hash, enabled) VALUES ('off', 'h2', 0)");
            }
            Flyway.configure().dataSource(url, "root", MYSQL.getPassword()).load().migrate();
            try (Connection c = DriverManager.getConnection(url, "root", MYSQL.getPassword());
                 Statement s = c.createStatement()) {
                assertRow(s, "on", "ADMIN", "ACTIVE");
                assertRow(s, "off", "ADMIN", "DISABLED");
                assertEquals(0, count(s, "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = '"
                        + db + "' AND TABLE_NAME = 'hub_admin' AND COLUMN_NAME = 'enabled'"));
                try (ResultSet rs = s.executeQuery("SELECT IS_NULLABLE FROM information_schema.COLUMNS "
                        + "WHERE TABLE_SCHEMA = '" + db + "' AND TABLE_NAME = 'hub_admin' "
                        + "AND COLUMN_NAME = 'password_hash'")) {
                    assertTrue(rs.next());
                    assertEquals("YES", rs.getString(1));
                }
                try (ResultSet rs = s.executeQuery("SELECT NON_UNIQUE FROM information_schema.STATISTICS "
                        + "WHERE TABLE_SCHEMA = '" + db + "' AND TABLE_NAME = 'hub_admin' "
                        + "AND INDEX_NAME = 'uk_feishu_union_id'")) {
                    assertTrue(rs.next());
                    assertEquals(0, rs.getInt(1));
                    assertFalse(rs.next());
                }
            }
        } finally {
            try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                 Statement s = c.createStatement()) {
                s.execute("DROP DATABASE " + db);
            }
        }
    }

    private static void assertRow(Statement s, String username, String role, String status) throws Exception {
        try (ResultSet rs = s.executeQuery("SELECT role, status FROM hub_admin WHERE username = '" + username + "'")) {
            assertTrue(rs.next());
            assertEquals(role, rs.getString(1));
            assertEquals(status, rs.getString(2));
        }
    }

    private static int count(Statement s, String sql) throws Exception {
        try (ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
