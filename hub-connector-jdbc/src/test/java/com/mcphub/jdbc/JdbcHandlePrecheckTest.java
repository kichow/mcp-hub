package com.mcphub.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.alibaba.druid.DbType;
import com.mcphub.core.DataPermission;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JdbcHandlePrecheckTest {

    // 只读调用方：只能用读类语句，不限库
    private static final SqlAccess READ = new SqlAccess(DataPermission.readOnly(), false);

    // 不是样例查询（带 WHERE），拒绝模式下会走执行计划预检
    private static final String SQL = "SELECT * FROM t WHERE a = 1";

    private final SqlDialect dialect = mock(SqlDialect.class);
    private final PreparedStatement ps = mock(PreparedStatement.class);
    private HikariDataSource ds;
    private JdbcHandle handle;

    @BeforeEach
    void setUp() throws SQLException {
        when(dialect.dbType()).thenReturn(DbType.mysql);
        // 护栏用方言的访问器完整遍历语法树，模拟对象要走默认实现
        when(dialect.nodeVisitor(any())).thenCallRealMethod();
        when(dialect.parseStatements(any())).thenCallRealMethod();
        // 一旦调用预检就报告超阈值的全表扫描，拒绝模式下会直接拒绝
        when(dialect.fullScans(any(), anyString(), anyList(), anyLong(), anyInt(), anyBoolean()))
                .thenReturn(List.of(new FullScan("t", 1_000_000L)));
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(md);
        when(ps.executeQuery()).thenReturn(rs);
        Connection conn = mock(Connection.class);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        // 方言认定的「语句无法解释」错误码：只授权了视图、看不到底层表
        when(dialect.unexplainableErrorCodes()).thenReturn(Set.of(1345));
        ds = mock(HikariDataSource.class);
        when(ds.getConnection()).thenReturn(conn);
        handle = handle(PrecheckMode.REJECT);
    }

    private JdbcHandle handle(PrecheckMode mode) throws SQLException {
        return new JdbcHandle(ds, dialect,
                new GuardPolicy(200, 1000, 10, mode, 100000L, 1000, 2000, 256 * 1024, true, List.of()),
                new SchemaScope(null, Set.of()));
    }


    @Test
    void a8SampleScanIsPrecheckedTooSoViewsCannotBypass() throws SQLException {
        when(dialect.supportsPrecheck()).thenReturn(true);
        // 样例查询也跑执行计划，由方言按计划确认它确实只读一张基表的开头几行
        GuardRejectedException e = assertThrows(GuardRejectedException.class,
                () -> handle.query("SELECT * FROM v LIMIT 10", List.of(), READ));
        assertEquals("FULL_SCAN", e.rule());
        verify(dialect).fullScans(any(), anyString(), anyList(), anyLong(), anyInt(), eq(true));
    }

    @Test
    void a6PrecheckFailureRejectedWithClearMessage() throws SQLException {
        when(dialect.supportsPrecheck()).thenReturn(true);
        // 只授权了视图、看不到底层表的账号跑 EXPLAIN 会报 1345
        doThrow(new SQLException("EXPLAIN/SHOW can not be issued; lacking privileges for underlying table", "HY000",
                1345)).when(dialect).fullScans(any(), anyString(), anyList(), anyLong(), anyInt(), anyBoolean());
        ToolUserException e = assertThrows(ToolUserException.class, () -> handle.query(SQL, List.of(), READ));
        assertEquals("执行计划预检失败：账号无权查看执行计划或语句无法解释，请联系管理员关闭预检或授予权限", e.getMessage());
        verify(ps, never()).executeQuery();
    }

    @Test
    void a6PrecheckFailureSkippedWithWarningInWarnMode() throws SQLException {
        when(dialect.supportsPrecheck()).thenReturn(true);
        doThrow(new SQLException("EXPLAIN/SHOW can not be issued; lacking privileges for underlying table", "HY000",
                1345)).when(dialect).fullScans(any(), anyString(), anyList(), anyLong(), anyInt(), anyBoolean());
        QueryResult r = handle(PrecheckMode.WARN).query(SQL, List.of(), READ);
        assertEquals(1, r.warnings().size());
        assertTrue(r.warnings().get(0).contains("预检失败"), r.warnings().get(0));
        verify(ps).executeQuery();
    }

    @Test
    void a6OnlyDialectListedCodesCountAsPrecheckFailure() throws SQLException {
        when(dialect.supportsPrecheck()).thenReturn(true);
        // 非法日期字面量（1525）、正则写错（HY000）：都是使用者自己的 SQL 有问题，照常交给 translate，不说成预检失败
        for (SQLException cause : List.of(new SQLException("Incorrect DATE value: '2026-13-45'", "HY000", 1525),
                new SQLException("Mismatched parenthesis in regular expression.", "HY000", 3691),
                new SQLException("You have an error in your SQL syntax", "42000", 1064))) {
            doThrow(cause).when(dialect).fullScans(any(), anyString(), anyList(), anyLong(), anyInt(), anyBoolean());
            RuntimeException e = assertThrows(RuntimeException.class, () -> handle.query(SQL, List.of(), READ));
            assertEquals(handle.translate(cause).getClass(), e.getClass(), cause.getMessage());
            assertEquals(handle.translate(cause).getMessage(), e.getMessage());
        }
    }

    @Test
    void a6ErrorsInTheUsersOwnSqlStillComeBackAsIs() throws SQLException {
        when(dialect.supportsPrecheck()).thenReturn(true);
        // 无此列：真正执行也会同样失败，照常返回原因，不说成预检失败
        doThrow(new SQLException("Unknown column 'x' in 'where clause'", "42S22", 1054)).when(dialect)
                .fullScans(any(), anyString(), anyList(), anyLong(), anyInt(), anyBoolean());
        ToolUserException e = assertThrows(ToolUserException.class, () -> handle.query(SQL, List.of(), READ));
        assertTrue(e.getMessage().contains("Unknown column"), e.getMessage());
    }

    @Test
    void precheckSkippedWhenDialectDoesNotSupportIt() throws SQLException {
        when(dialect.supportsPrecheck()).thenReturn(false);
        QueryResult r = handle.query(SQL, List.of(), READ);
        assertTrue(r.rows().isEmpty());
        verify(dialect, never()).fullScans(any(), anyString(), anyList(), anyLong(), anyInt(), anyBoolean());
        verify(ps).executeQuery();
    }

    @Test
    void precheckRunsWhenDialectSupportsIt() throws SQLException {
        when(dialect.supportsPrecheck()).thenReturn(true);
        GuardRejectedException e = assertThrows(GuardRejectedException.class, () -> handle.query(SQL, List.of(), READ));
        assertEquals("FULL_SCAN", e.rule());
        verify(ps, never()).executeQuery();
    }
}
