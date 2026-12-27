package com.mcphub.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.alibaba.druid.DbType;
import com.mcphub.core.DataPermission;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

class JdbcHandleRunTest {

    // 只读调用方：只能用读类语句，不限库
    private static final SqlAccess READ = new SqlAccess(DataPermission.readOnly(), false);

    private static final GuardPolicy POLICY = new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, 2000,
            256 * 1024, true, List.of());

    private final SqlDialect dialect = mock(SqlDialect.class);
    private final HikariDataSource ds = mock(HikariDataSource.class);
    private final PreparedStatement ps = mock(PreparedStatement.class);
    private final Connection conn = mock(Connection.class);
    private final JdbcHandle handle = new JdbcHandle(ds, dialect, POLICY, new SchemaScope(null, Set.of()));

    JdbcHandleRunTest() throws SQLException {
        when(dialect.dbType()).thenReturn(DbType.mysql);
        when(dialect.nodeVisitor(any())).thenCallRealMethod();
        when(dialect.parseStatements(any())).thenCallRealMethod();
        when(dialect.normalizeValue(any())).thenCallRealMethod();
        when(dialect.normalizeValue(any(), anyInt())).thenCallRealMethod();
        when(dialect.columnRead(anyInt(), any())).thenReturn(ColumnRead.OBJECT);
        when(conn.prepareStatement(any())).thenReturn(ps);
        when(ds.getConnection()).thenReturn(conn);
    }

    // 单列结果集，每行一个 1 KB 的字符串
    private static ResultSet rows(int count) throws SQLException {
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(md.getColumnCount()).thenReturn(1);
        when(md.getColumnLabel(1)).thenReturn("v");
        when(md.getColumnName(1)).thenReturn("v");
        when(md.getColumnType(1)).thenReturn(Types.VARCHAR);
        ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(md);
        AtomicInteger cursor = new AtomicInteger();
        when(rs.next()).thenAnswer(inv -> cursor.incrementAndGet() <= count);
        when(rs.getObject(1)).thenReturn("x".repeat(1024));
        return rs;
    }

    @Test
    void statementUsesDialectFetchSize() throws SQLException {
        when(dialect.fetchSize()).thenReturn(Integer.MIN_VALUE);
        ResultSet empty = rows(0);
        when(ps.executeQuery()).thenReturn(empty);
        QueryResult r = handle.run(conn, new CheckedSql("SELECT 1 LIMIT 10", StatementKind.SELECT, 10,
                LimitChange.NONE, false, true), List.of(), new ArrayList<>());
        assertTrue(r.rows().isEmpty());
        // fetchSize 取自方言，MySQL 据此逐行读取，而不是执行时把整个结果集读进内存
        verify(ps).setFetchSize(Integer.MIN_VALUE);
        verify(ps).setQueryTimeout(10);
    }

    @Test
    void a14NoSetMaxRowsWhenTheSqlCarriesTheLimit() throws SQLException {
        ResultSet empty = rows(0);
        when(ps.executeQuery()).thenReturn(empty);
        handle.run(conn, new CheckedSql("SELECT 1 LIMIT 10", StatementKind.SELECT, 10, LimitChange.NONE, false, true),
                List.of(), new ArrayList<>());
        // SQL 里已有 LIMIT：MySQL 驱动不必在执行前后发 SET SQL_SELECT_LIMIT
        verify(ps, never()).setMaxRows(anyInt());
    }

    @Test
    void a14StatementsWithoutLimitStillCappedByMaxRows() throws SQLException {
        ResultSet empty = rows(0);
        when(ps.executeQuery()).thenReturn(empty);
        handle.run(conn, new CheckedSql("SHOW TABLES", StatementKind.SHOW, null, LimitChange.NONE, false, false),
                List.of(), new ArrayList<>());
        verify(ps).setMaxRows(1000);
    }

    @Test
    void setOperationLimitedOnlyByMaxRows() throws SQLException {
        ResultSet empty = rows(0);
        when(ps.executeQuery()).thenReturn(empty);
        String sql = "SELECT a FROM t MINUS SELECT a FROM u";
        handle.run(conn, new CheckedSql(sql, StatementKind.SELECT, 200, LimitChange.ADDED, false, false), List.of(),
                new ArrayList<>());
        verify(ps).setMaxRows(200);
    }

    @Test
    void limitZeroStillCappedByMaxRows() throws SQLException {
        ResultSet empty = rows(0);
        when(ps.executeQuery()).thenReturn(empty);
        String sql = "(SELECT a FROM t UNION SELECT a FROM u) LIMIT 0";
        handle.run(conn, new CheckedSql(sql, StatementKind.SELECT, 0, LimitChange.NONE, false, false), List.of(),
                new ArrayList<>());
        // setMaxRows(0) 表示不限行数，LIMIT 0 时按行数上限兜底；SQL 里的 LIMIT 0 照常保留
        verify(ps).setMaxRows(1000);
    }

    @Test
    void a15ExecuteErrorKeepsTheConnection() throws SQLException {
        when(ps.executeQuery()).thenThrow(new SQLSyntaxErrorException("Unknown column 'x'", "42S22", 1054));
        assertThrows(SQLException.class, () -> handle.run(conn, select(), List.of(), new ArrayList<>()));
        // 语法错、无此列这类错误在执行阶段就返回，连接上没有残留，照常放回连接池
        verify(ds, never()).evictConnection(any());
    }

    @Test
    void a15TimeoutEvictsTheConnection() throws SQLException {
        when(ps.executeQuery()).thenThrow(new SQLTimeoutException("timeout"));
        assertThrows(SQLException.class, () -> handle.run(conn, select(), List.of(), new ArrayList<>()));
        verify(ds).evictConnection(conn);
        // 服务端按执行时间上限中断同样算超时
        Connection other = mock(Connection.class);
        PreparedStatement otherPs = mock(PreparedStatement.class);
        when(other.prepareStatement(any())).thenReturn(otherPs);
        when(otherPs.executeQuery()).thenThrow(new SQLException("max_execution_time", "HY000", 3024));
        assertThrows(SQLException.class, () -> handle.run(other, select(), List.of(), new ArrayList<>()));
        verify(ds).evictConnection(other);
    }

    @Test
    void a15ReadErrorEvictsTheConnection() throws SQLException {
        ResultSet rs = rows(5);
        when(rs.next()).thenThrow(new SQLException("Communications link failure", "08S01", 0));
        when(ps.executeQuery()).thenReturn(rs);
        assertThrows(SQLException.class, () -> handle.run(conn, select(), List.of(), new ArrayList<>()));
        verify(ds).evictConnection(conn);
    }

    @Test
    void a7EarlyStopAbortsInsteadOfDraining() throws SQLException {
        when(dialect.drainsUnreadRowsOnClose()).thenReturn(true);
        ResultSet rs = rows(1000);
        when(ps.executeQuery()).thenReturn(rs);
        QueryResult r = handle.run(conn, select(), List.of(), new ArrayList<>());
        assertTrue(r.truncated());
        // 先标记驱逐再中止连接，不调用会读完剩余行的 close
        InOrder order = inOrder(ds, conn);
        order.verify(ds).evictConnection(conn);
        order.verify(conn).abort(any(Executor.class));
        verify(rs, never()).close();
    }

    private ResultSet rejectFirstRow(boolean closeFails) throws SQLException {
        var policy = new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, 2000, 2048, true, List.of());
        var limited = new JdbcHandle(ds, dialect, policy, new SchemaScope(null, Set.of()));
        ResultSet rs = rows(1000);
        when(rs.getObject(1)).thenReturn("\n".repeat(2000));
        if (closeFails) {
            doThrow(new SQLException("close failed")).when(rs).close();
        }
        when(ps.executeQuery()).thenReturn(rs);
        ToolUserException e = assertThrows(ToolUserException.class,
                () -> limited.run(conn, select(), List.of(), List.of()));
        assertTrue(e.getMessage().contains("字节上限"));
        return rs;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void firstRowExceedingJsonBudgetKeepsANonDrainingConnectionUnlessCloseFails(boolean closeFails) throws SQLException {
        ResultSet rs = rejectFirstRow(closeFails);
        verify(rs).close();
        verify(conn, never()).abort(any());
        verify(ds, closeFails ? times(1) : never()).evictConnection(conn);
    }

    @Test
    void firstRowExceedingJsonBudgetAbortsBeforeStatementClose() throws SQLException {
        when(dialect.drainsUnreadRowsOnClose()).thenReturn(true);
        ResultSet rs = rejectFirstRow(false);
        InOrder order = inOrder(ds, conn, ps);
        order.verify(ds).evictConnection(conn);
        order.verify(conn).abort(any(Executor.class));
        order.verify(ps).close();
        verify(rs, never()).close();
    }

    @Test
    void driverMessagesAreNotLoggedDuringCleanupOrPermissionChecks() throws SQLException {
        String marker = JdbcLogCapture.MARKER;
        try (var logs = new JdbcLogCapture()) {
            when(ds.getPoolName()).thenReturn("hub-logs");
            when(dialect.supportsPrivilegeCheck()).thenReturn(true);
            when(ds.getConnection()).thenThrow(new SQLException(marker));
            assertTrue(handle.privilegeWarnings().isEmpty());
            handle.translate(new SQLException(marker, "42000", 1142));

            ResultSet clean = rows(1);
            doThrow(new SQLException(marker)).when(clean).close();
            when(ps.executeQuery()).thenReturn(clean);
            assertEquals(1, handle.run(conn, select(), List.of(), List.of()).rows().size());

            when(dialect.drainsUnreadRowsOnClose()).thenReturn(true);
            doThrow(new SQLException(marker)).when(conn).abort(any(Executor.class));
            doThrow(new SQLException(marker)).when(ps).close();
            ResultSet large = rows(1000);
            when(ps.executeQuery()).thenReturn(large);
            assertTrue(handle.run(conn, select(), List.of(), List.of()).truncated());
            logs.assertSqlErrors(5, "hub-logs");
        }
    }

    @Test
    void a7EarlyStopClosesNormallyWhenTheDriverDoesNotDrain() throws SQLException {
        ResultSet rs = rows(1000);
        when(ps.executeQuery()).thenReturn(rs);
        assertTrue(handle.run(conn, select(), List.of(), new ArrayList<>()).truncated());
        verify(rs).close();
        verify(conn, never()).abort(any());
        verify(ds, never()).evictConnection(any());
    }

    @Test
    void a7ReadToTheEndClosesNormally() throws SQLException {
        when(dialect.drainsUnreadRowsOnClose()).thenReturn(true);
        ResultSet rs = rows(3);
        when(ps.executeQuery()).thenReturn(rs);
        assertEquals(3, handle.run(conn, select(), List.of(), new ArrayList<>()).rows().size());
        verify(rs).close();
        verify(conn, never()).abort(any());
    }

    @Test
    void a12ParamsMustBeScalars() throws SQLException {
        ResultSet empty = rows(0);
        when(ps.executeQuery()).thenReturn(empty);
        String sql = "SELECT a FROM t WHERE b = ?";
        for (Object bad : List.of(Map.of("k", 1), List.of(1, 2))) {
            var e = assertThrows(ToolUserException.class, () -> handle.query(sql, List.of(bad), READ));
            assertTrue(e.getMessage().contains("第 1 个"), e.getMessage());
        }
        List<Object> ok = new ArrayList<>();
        ok.add(null);
        ok.add("s");
        ok.add(1);
        ok.add(2.5);
        ok.add(true);
        handle.query("SELECT a FROM t WHERE b = ? AND c = ? AND d = ? AND e = ? AND f = ?", ok, READ);
        verify(ps).setObject(5, true);
    }

    @Test
    void pingUsesDialectSql() throws SQLException {
        when(dialect.pingSql()).thenReturn("SELECT 1 FROM DUAL");
        Statement st = mock(Statement.class);
        when(conn.createStatement()).thenReturn(st);
        handle.ping();
        // 探测语句取自方言，达梦用 FROM DUAL 的写法
        verify(st).execute("SELECT 1 FROM DUAL");
    }

    private static CheckedSql select() {
        return new CheckedSql("SELECT v FROM t LIMIT 1000", StatementKind.SELECT, 1000, LimitChange.NONE, false, true);
    }
}
