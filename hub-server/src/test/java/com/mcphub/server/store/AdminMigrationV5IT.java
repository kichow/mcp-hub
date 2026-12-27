package com.mcphub.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.support.MySqlTestBase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

/**
 * V5 迁移：授权表换成按主体分配的权限表，令牌可关联账号，令牌和账号各有权限版本号，审计表加写操作和账号相关的列。
 */
class AdminMigrationV5IT extends MySqlTestBase {

    @Test
    void v5ReplacesGrantTableWithPermissionTable() throws Exception {
        String db = "v5_upgrade_" + UUID.randomUUID().toString().substring(0, 8);
        String url = "jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getMappedPort(3306) + "/" + db
                + "?useSSL=false&allowPublicKeyRetrieval=true";
        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE " + db);
        }
        try {
            // 先迁到 V4，模拟升级前的平台库，写入一个令牌和它的一条授权
            Flyway.configure().dataSource(url, "root", MYSQL.getPassword()).target("4").load().migrate();
            try (Connection c = DriverManager.getConnection(url, "root", MYSQL.getPassword());
                 Statement s = c.createStatement()) {
                s.execute("INSERT INTO hub_token (id, user_name, token_prefix, token_hash) "
                        + "VALUES (1, 'u', 'hub_xxxxxxxx', REPEAT('a', 64))");
                s.execute("INSERT INTO hub_grant (token_id, datasource_id) VALUES (1, 1)");
            }
            Flyway.configure().dataSource(url, "root", MYSQL.getPassword()).load().migrate();
            try (Connection c = DriverManager.getConnection(url, "root", MYSQL.getPassword());
                 Statement s = c.createStatement()) {
                assertEquals(0, count(s, "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = '"
                        + db + "' AND TABLE_NAME = 'hub_grant'"));
                assertTrue(columns(s, db, "hub_permission").containsAll(Set.of("id", "subject_type", "subject_id",
                        "datasource_id", "statements", "read_schemas", "write_schemas", "allow_unconditional",
                        "updated_at")));
                // 乐观锁用主体表上的 permission_version，权限表不带版本列
                assertFalse(columns(s, db, "hub_permission").contains("version"));
                // 唯一键按主体类型、主体 ID、数据源 ID 的顺序
                assertEquals(List.of("subject_type", "subject_id", "datasource_id"),
                        uniqueKeyColumns(s, db, "hub_permission"));
                assertEquals("YES", nullable(s, db, "hub_token", "admin_id"));
                assertEquals(1, count(s, "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = '"
                        + db + "' AND TABLE_NAME = 'hub_token' AND INDEX_NAME = 'idx_admin'"));
                assertTrue(columns(s, db, "hub_token").contains("permission_version"));
                assertFalse(columns(s, db, "hub_token").contains("grant_version"));
                assertTrue(columns(s, db, "hub_admin").contains("permission_version"));
                assertTrue(columns(s, db, "hub_audit_log").containsAll(Set.of("statement_kind", "affected_rows",
                        "admin_id", "admin_name")));
                // 旧令牌保留，成为独立令牌，权限版本号从 1 开始
                try (ResultSet rs = s.executeQuery("SELECT admin_id, permission_version FROM hub_token WHERE id = 1")) {
                    assertTrue(rs.next());
                    assertNull(rs.getObject(1));
                    assertEquals(1, rs.getLong(2));
                }
            }
        } finally {
            try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                 Statement s = c.createStatement()) {
                s.execute("DROP DATABASE " + db);
            }
        }
    }

    private static List<String> columns(Statement s, String db, String table) throws Exception {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = s.executeQuery("SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = '"
                + db + "' AND TABLE_NAME = '" + table + "'")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    private static List<String> uniqueKeyColumns(Statement s, String db, String table) throws Exception {
        List<String> out = new ArrayList<>();
        try (ResultSet rs = s.executeQuery("SELECT COLUMN_NAME FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = '"
                + db + "' AND TABLE_NAME = '" + table + "' AND NON_UNIQUE = 0 AND INDEX_NAME <> 'PRIMARY' "
                + "ORDER BY SEQ_IN_INDEX")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    private static String nullable(Statement s, String db, String table, String column) throws Exception {
        try (ResultSet rs = s.executeQuery("SELECT IS_NULLABLE FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = '"
                + db + "' AND TABLE_NAME = '" + table + "' AND COLUMN_NAME = '" + column + "'")) {
            assertTrue(rs.next(), table + "." + column + " 不存在");
            return rs.getString(1);
        }
    }

    private static int count(Statement s, String sql) throws Exception {
        try (ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
