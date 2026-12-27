package com.mcphub.mysql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import com.mcphub.jdbc.JdbcHandle;
import com.mcphub.jdbc.JdbcHandleProbe;
import com.mcphub.jdbc.SqlAccess;
import com.mcphub.jdbc.SqlGuard;
import com.mcphub.jdbc.WriteResult;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 写操作走可写连接池：事务内提交、超过影响行数上限回滚、超时回滚、写语句同样预检，读请求始终只走只读连接池。
 */
class MySqlWriteIT {

    // 有写权限的数据库账号
    private static final String WRITER = "hub_writer";
    private static final String WRITER_PASSWORD = "writer_pass";

    // 只读调用方
    private static final SqlAccess READ = new SqlAccess(DataPermission.readOnly(), false);

    // 可查全部库、可改 test 和 shop 的调用方
    private static final SqlAccess WRITE = new SqlAccess(new DataPermission(Set.of("SELECT", "INSERT", "UPDATE",
            "DELETE"), Set.of(), Set.of("test", "shop"), false), true);

    private JdbcHandle handle;

    @BeforeAll
    static void createWriterAndSchemas() {
        TestMysql.exec("CREATE DATABASE IF NOT EXISTS test", "CREATE DATABASE IF NOT EXISTS shop",
                "CREATE USER IF NOT EXISTS '" + WRITER + "'@'%' IDENTIFIED BY '" + WRITER_PASSWORD + "'",
                "GRANT SELECT, INSERT, UPDATE, DELETE ON test.* TO '" + WRITER + "'@'%'",
                "GRANT SELECT, INSERT, UPDATE, DELETE ON shop.* TO '" + WRITER + "'@'%'");
    }

    @BeforeEach
    void resetData() {
        // test.t 有 1500 行，a 上没有索引；shop.o 有几行
        TestMysql.exec("DROP TABLE IF EXISTS test.t",
                "CREATE TABLE test.t (id bigint PRIMARY KEY, a int NOT NULL DEFAULT 0)",
                "SET SESSION cte_max_recursion_depth = 2000",
                "INSERT INTO test.t (id) WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM seq "
                        + "WHERE n < 1500) SELECT n FROM seq",
                "ANALYZE TABLE test.t",
                "DROP TABLE IF EXISTS shop.o",
                "CREATE TABLE shop.o (id bigint PRIMARY KEY, status int NOT NULL)",
                "INSERT INTO shop.o VALUES (1, 0), (2, 0), (3, 1)");
    }

    @AfterEach
    void closeHandle() {
        if (handle != null) {
            handle.close();
        }
    }

    // 用写账号打开数据源，默认库为 test
    private JdbcHandle open(GuardOverrides overrides) {
        DatasourceDef base = TestMysql.def(Env.TEST, Map.of());
        Map<String, String> config = new HashMap<>(base.config());
        config.put("defaultSchema", "test");
        config.put("username", WRITER);
        DatasourceDef def = new DatasourceDef(base.id(), base.code(), base.name(), base.type(), base.env(), null,
                config, Map.of("password", WRITER_PASSWORD), overrides, true, false, 1);
        handle = new MySqlConnector().open(def, TestMysql.policy(def, overrides));
        return handle;
    }

    private static GuardOverrides overrides(Integer timeoutSeconds, PrecheckMode precheck, Long threshold,
                                            Integer maxAffectedRows) {
        return new GuardOverrides(null, null, timeoutSeconds, precheck, threshold, null, null, maxAffectedRows);
    }

    // 用 root 查一个数
    private static long count(String sql) throws SQLException {
        try (Connection conn = TestMysql.root(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    // 写账号在服务端还没结束的事务数
    private static long openWriterTransactions() throws SQLException {
        return count("SELECT COUNT(*) FROM information_schema.innodb_trx x JOIN information_schema.processlist p "
                + "ON p.id = x.trx_mysql_thread_id WHERE p.user = '" + WRITER + "'");
    }

    @Test
    void updateCommitsAndReturnsAffectedRows() throws SQLException {
        var h = open(GuardOverrides.none());
        WriteResult r = h.execute("UPDATE test.t SET a = 2 WHERE id <= 10", List.of(), WRITE);
        assertEquals(10L, r.affectedRows());
        assertEquals(List.of(), r.warnings());
        // 另开连接能看到，说明已经提交
        assertEquals(10L, count("SELECT COUNT(*) FROM test.t WHERE a = 2"));
        // 不写库名时按默认库写，带占位符参数
        assertEquals(1L, h.execute("DELETE FROM t WHERE id = ?", List.of(1500), WRITE).affectedRows());
        assertEquals(1L, h.execute("INSERT INTO shop.o (id, status) VALUES (4, 2)", List.of(), WRITE).affectedRows());
        assertEquals(1499L, count("SELECT COUNT(*) FROM test.t"));
        assertEquals(4L, count("SELECT COUNT(*) FROM shop.o"));
        assertEquals(0L, openWriterTransactions());
    }

    @Test
    void exceedingMaxAffectedRowsRollsBack() throws SQLException {
        var h = open(overrides(null, null, null, 100));
        var e = assertThrows(GuardRejectedException.class,
                () -> h.execute("UPDATE test.t SET a = 3 WHERE id <= 500", List.of(), WRITE));
        assertEquals("AFFECTED_ROWS", e.rule());
        assertEquals("匹配 500 行，超过上限 100 行，已回滚", e.getMessage());
        assertEquals(0L, count("SELECT COUNT(*) FROM test.t WHERE a = 3"));
        // 连接归还时没有留下未结束的事务
        assertEquals(0L, openWriterTransactions());
        // 紧接着同一个连接池的正常写操作只提交自己的改动
        assertEquals(5L, h.execute("UPDATE test.t SET a = 4 WHERE id <= 5", List.of(), WRITE).affectedRows());
        assertEquals(5L, count("SELECT COUNT(*) FROM test.t WHERE a = 4"));
        assertEquals(0L, count("SELECT COUNT(*) FROM test.t WHERE a = 3"));
        assertEquals(0L, openWriterTransactions());
    }

    @Test
    void readQueryNeverUsesWritePool() throws SQLException {
        var h = open(GuardOverrides.none());
        assertEquals(1500L, ((Number) h.query("SELECT COUNT(*) FROM t", List.of(), READ).rows().get(0).get(0))
                .longValue());
        // 读请求不会创建可写连接池
        assertNull(JdbcHandleProbe.writePool(h));
        // 带着写权限从读工具发写语句也被拒，数据不变
        var e = assertThrows(GuardRejectedException.class,
                () -> h.query("UPDATE test.t SET a = 7 WHERE id = 1", List.of(), WRITE));
        assertEquals(SqlGuard.STATEMENT_TYPE, e.rule());
        assertNull(JdbcHandleProbe.writePool(h));
        assertEquals(1L, h.execute("UPDATE test.t SET a = 2 WHERE id = 1", List.of(), WRITE).affectedRows());
        HikariDataSource pool = JdbcHandleProbe.writePool(h);
        assertNotNull(pool);
        assertEquals("hub-w-it", pool.getPoolName());
        assertEquals(2, pool.getMaximumPoolSize());
        assertFalse(pool.isReadOnly());
        assertFalse(pool.isAutoCommit());
        // 用过可写连接池之后，读请求拿到的连接仍然是服务端只读的
        assertTrue(JdbcHandleProbe.readPool(h).isReadOnly());
        assertEquals(1L, ((Number) h.query("SELECT @@transaction_read_only", List.of(), READ).rows().get(0).get(0))
                .longValue());
        assertEquals(0L, count("SELECT COUNT(*) FROM test.t WHERE a = 7"));
    }

    @Test
    void writePrecheckRejectsFullScanInReject() throws SQLException {
        var h = open(overrides(null, PrecheckMode.REJECT, 100L, null));
        var e = assertThrows(GuardRejectedException.class,
                () -> h.execute("UPDATE test.t SET a = 1 WHERE a = 0", List.of(), WRITE));
        assertEquals("FULL_SCAN", e.rule());
        assertEquals(0L, count("SELECT COUNT(*) FROM test.t WHERE a = 1"));
        // 按主键改的语句预检通过
        assertEquals(1L, h.execute("UPDATE test.t SET a = 1 WHERE id = 1", List.of(), WRITE).affectedRows());
        assertEquals(0L, openWriterTransactions());
    }

    @Test
    void timeoutRollsBack() throws Exception {
        var h = open(overrides(1, null, null, null));
        try (Connection locker = TestMysql.root(); Statement st = locker.createStatement()) {
            // 另一个事务锁住第 10 行，写语句改完前 9 行后在这里等锁，直到超时被中断
            locker.setAutoCommit(false);
            st.executeQuery("SELECT id FROM test.t WHERE id = 10 FOR UPDATE").close();
            var e = assertThrows(ToolUserException.class,
                    () -> h.execute("UPDATE test.t SET a = 5 WHERE id <= 10", List.of(), WRITE));
            assertEquals("执行超时（超过 1 秒），已中断并回滚", e.getMessage());
            // 写账号的事务已经回滚，没有留着锁
            assertEquals(0L, openWriterTransactions());
            locker.rollback();
        }
        assertEquals(0L, count("SELECT COUNT(*) FROM test.t WHERE a = 5"));
        // 之后的写操作正常
        assertEquals(10L, h.execute("UPDATE test.t SET a = 6 WHERE id <= 10", List.of(), WRITE).affectedRows());
    }
}
