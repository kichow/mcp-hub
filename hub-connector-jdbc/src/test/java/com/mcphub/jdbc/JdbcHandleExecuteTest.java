package com.mcphub.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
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
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTimeoutException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class JdbcHandleExecuteTest {

    // 只读调用方：只能查，不能改任何库
    private static final SqlAccess READ = new SqlAccess(DataPermission.readOnly(), false);

    // 可写调用方：可以查和改默认库 app
    private static final SqlAccess WRITE = new SqlAccess(new DataPermission(Set.of("SELECT", "INSERT", "UPDATE",
            "DELETE"), Set.of(), Set.of("app"), false), true);

    private static final String UPDATE = "UPDATE t SET a = 1 WHERE id = 1";

    private final SqlDialect dialect = mock(SqlDialect.class);
    private final HikariDataSource readPool = mock(HikariDataSource.class);
    private final HikariDataSource writePool = mock(HikariDataSource.class);
    private final Connection writeConn = mock(Connection.class);
    private final PreparedStatement ps = mock(PreparedStatement.class);
    // 可写连接池的创建次数
    private final AtomicInteger created = new AtomicInteger();
    private final Supplier<HikariDataSource> factory = () -> {
        created.incrementAndGet();
        return writePool;
    };

    @BeforeEach
    void setUp() throws SQLException {
        when(dialect.dbType()).thenReturn(DbType.mysql);
        // 护栏用方言的访问器完整遍历语法树，模拟对象要走默认实现
        when(dialect.nodeVisitor(any())).thenCallRealMethod();
        when(dialect.parseStatements(any())).thenCallRealMethod();
        when(dialect.supportsWrite()).thenReturn(true);
        when(dialect.supportsPrecheck()).thenReturn(true);
        when(writePool.getConnection()).thenReturn(writeConn);
        when(writeConn.prepareStatement(anyString())).thenReturn(ps);
    }

    private JdbcHandle handle(PrecheckMode precheck, int maxAffectedRows) {
        GuardPolicy policy = new GuardPolicy(200, 1000, 10, precheck, 100000L, 1000, 2000, 256 * 1024, true,
                List.of(), GuardPolicy.DEFAULT_REDIS_MAX_READ_BYTES, maxAffectedRows);
        return new JdbcHandle(readPool, factory, dialect, policy, new SchemaScope("app", Set.of()));
    }

    @Test
    void everyWriteDiagnosticUsesTheWritePoolName() throws SQLException {
        when(readPool.getPoolName()).thenReturn("hub-logs");
        when(writePool.getPoolName()).thenReturn("hub-w-logs");
        String marker = JdbcLogCapture.MARKER;
        when(dialect.unexplainableErrorCodes()).thenReturn(Set.of(1143));
        when(dialect.fullScans(any(), anyString(), anyList(), anyLong(), anyInt(), anyBoolean()))
                .thenThrow(new SQLException(marker, "42000", 1143));
        when(ps.executeLargeUpdate()).thenThrow(new SQLException(marker, "42000", 1142));
        doThrow(new SQLException(marker)).when(writeConn).rollback();
        doThrow(new SQLException(marker)).when(writeConn).close();
        var h = handle(PrecheckMode.WARN, 1000);
        try (var logs = new JdbcLogCapture()) {
            // 首次写入触发预检、回滚、权限和关闭连接的诊断。第二次在借连接时就失败。
            assertThrows(ToolUserException.class, () -> h.execute(UPDATE, List.of(), WRITE));
            when(writePool.getConnection()).thenThrow(new SQLException(marker, "42000", 1044));
            assertThrows(ToolUserException.class, () -> h.execute(UPDATE, List.of(), WRITE));
            logs.assertSqlErrors(5, "hub-w-logs");
        }
    }

    @Test
    void commitsWithinLimitAndReturnsAffectedRows() throws SQLException {
        when(ps.executeLargeUpdate()).thenReturn(5L);
        WriteResult r = handle(PrecheckMode.OFF, 1000).execute(UPDATE, List.of(), WRITE);
        assertEquals(5L, r.affectedRows());
        assertEquals(List.of(), r.warnings());
        // 带超时执行，然后提交，最后归还连接
        verify(ps).setQueryTimeout(10);
        InOrder order = inOrder(ps, writeConn);
        order.verify(ps).executeLargeUpdate();
        order.verify(writeConn).commit();
        order.verify(writeConn).close();
        verify(writeConn, never()).rollback();
    }

    @Test
    void exceedingMaxAffectedRowsRollsBack() throws SQLException {
        when(ps.executeLargeUpdate()).thenReturn(101L);
        var e = assertThrows(GuardRejectedException.class,
                () -> handle(PrecheckMode.OFF, 100).execute(UPDATE, List.of(), WRITE));
        assertEquals("AFFECTED_ROWS", e.rule());
        assertEquals("匹配 101 行，超过上限 100 行，已回滚", e.getMessage());
        InOrder order = inOrder(writeConn);
        order.verify(writeConn).rollback();
        order.verify(writeConn).close();
        verify(writeConn, never()).commit();
    }

    @Test
    void sqlErrorRollsBackThenTranslates() throws SQLException {
        when(ps.executeLargeUpdate()).thenThrow(new SQLSyntaxErrorException("Unknown column 'b'", "42S22", 1054));
        var e = assertThrows(ToolUserException.class,
                () -> handle(PrecheckMode.OFF, 1000).execute(UPDATE, List.of(), WRITE));
        assertTrue(e.getMessage().contains("Unknown column"), e.getMessage());
        verify(writeConn).rollback();
        verify(writeConn, never()).commit();
        verify(writeConn).close();
        // 普通 SQL 错误不驱逐连接
        verify(writePool, never()).evictConnection(any());
    }

    @Test
    void timeoutRollsBackAndEvictsConnection() throws SQLException {
        when(ps.executeLargeUpdate()).thenThrow(new SQLTimeoutException("Statement cancelled due to timeout"));
        var e = assertThrows(ToolUserException.class,
                () -> handle(PrecheckMode.OFF, 1000).execute(UPDATE, List.of(), WRITE));
        assertEquals("执行超时（超过 10 秒），已中断并回滚", e.getMessage());
        verify(writeConn).rollback();
        verify(writePool).evictConnection(writeConn);
        verify(writeConn).close();
    }

    @Test
    void commitFailureRollsBack() throws SQLException {
        when(ps.executeLargeUpdate()).thenReturn(1L);
        org.mockito.Mockito.doThrow(new SQLException("commit failed", "HY000", 1180)).when(writeConn).commit();
        assertThrows(RuntimeException.class, () -> handle(PrecheckMode.OFF, 1000).execute(UPDATE, List.of(), WRITE));
        verify(writeConn).rollback();
        verify(writeConn).close();
    }

    @Test
    void rollbackFailureEvictsConnection() throws SQLException {
        when(ps.executeLargeUpdate()).thenReturn(101L);
        org.mockito.Mockito.doThrow(new SQLException("rollback failed")).when(writeConn).rollback();
        // 回滚失败不掩盖原来的拒绝原因，连接不再复用
        var e = assertThrows(GuardRejectedException.class,
                () -> handle(PrecheckMode.OFF, 100).execute(UPDATE, List.of(), WRITE));
        assertEquals("AFFECTED_ROWS", e.rule());
        verify(writePool).evictConnection(writeConn);
        verify(writeConn).close();
    }

    @Test
    void updateIsPrecheckedAndRejectedBeforeExecuting() throws SQLException {
        when(dialect.fullScans(any(), anyString(), anyList(), anyLong(), anyInt(), anyBoolean()))
                .thenReturn(List.of(new FullScan("t", 1_000_000L)));
        var e = assertThrows(GuardRejectedException.class,
                () -> handle(PrecheckMode.REJECT, 1000).execute("UPDATE t SET a = 1 WHERE a = 0", List.of(), WRITE));
        assertEquals("FULL_SCAN", e.rule());
        verify(ps, never()).executeLargeUpdate();
        verify(writeConn, never()).commit();
        verify(writeConn).close();
    }

    @Test
    void deleteWarnsInWarnMode() throws SQLException {
        when(dialect.fullScans(any(), anyString(), anyList(), anyLong(), anyInt(), anyBoolean()))
                .thenReturn(List.of(new FullScan("t", 1_000_000L)));
        when(ps.executeLargeUpdate()).thenReturn(2L);
        WriteResult r = handle(PrecheckMode.WARN, 1000).execute("DELETE FROM t WHERE a = 0", List.of(), WRITE);
        assertEquals(2L, r.affectedRows());
        assertEquals(1, r.warnings().size());
        assertTrue(r.warnings().get(0).contains("全表扫描"), r.warnings().toString());
    }

    @Test
    void insertIsNotPrechecked() throws SQLException {
        when(ps.executeLargeUpdate()).thenReturn(1L);
        handle(PrecheckMode.REJECT, 1000).execute("INSERT INTO t (id, a) VALUES (1, 2)", List.of(), WRITE);
        verify(dialect, never()).fullScans(any(), anyString(), anyList(), anyLong(), anyInt(), anyBoolean());
    }

    @Test
    void unsupportedDialectRejectsBeforeGuardAndPool() {
        when(dialect.supportsWrite()).thenReturn(false);
        JdbcHandle h = handle(PrecheckMode.OFF, 1000);
        // 读语句发到写工具时，护栏本会按语句类型拒绝；不支持写的数据源先给出统一的提示
        for (String sql : List.of(UPDATE, "SELECT 1")) {
            var e = assertThrows(ToolUserException.class, () -> h.execute(sql, List.of(), WRITE));
            assertEquals("该数据源不支持写操作", e.getMessage());
        }
        assertEquals(0, created.get());
    }

    @Test
    void guardRejectsReadStatementBeforeTakingConnection() {
        var e = assertThrows(GuardRejectedException.class,
                () -> handle(PrecheckMode.OFF, 1000).execute("SELECT 1", List.of(), WRITE));
        assertEquals(SqlGuard.STATEMENT_TYPE, e.rule());
        assertEquals(0, created.get());
    }

    @Test
    void executeAlwaysChecksAsWriteTool() throws SQLException {
        when(ps.executeLargeUpdate()).thenReturn(1L);
        // 调用方传来的访问方式没标写工具，execute 仍按写工具检查
        var asRead = new SqlAccess(WRITE.permission(), false);
        assertEquals(1L, handle(PrecheckMode.OFF, 1000).execute(UPDATE, List.of(), asRead).affectedRows());
    }

    @Test
    void queryNeverTouchesWritePoolEvenWithWriteAccess() {
        JdbcHandle h = handle(PrecheckMode.OFF, 1000);
        // 读请求即使带着写工具的访问方式，也按只读工具检查，写语句被拒
        var e = assertThrows(GuardRejectedException.class, () -> h.query(UPDATE, List.of(), WRITE));
        assertEquals(SqlGuard.STATEMENT_TYPE, e.rule());
        e = assertThrows(GuardRejectedException.class, () -> h.query(UPDATE, List.of(), READ));
        assertEquals(SqlGuard.STATEMENT_TYPE, e.rule());
        assertEquals(0, created.get());
    }

    @Test
    void writePoolIsCreatedOnceAndClosedWithHandle() throws SQLException {
        when(ps.executeLargeUpdate()).thenReturn(1L);
        JdbcHandle h = handle(PrecheckMode.OFF, 1000);
        h.execute(UPDATE, List.of(), WRITE);
        h.execute(UPDATE, List.of(), WRITE);
        assertEquals(1, created.get());
        h.close();
        verify(readPool).close();
        verify(writePool).close();
    }

    @Test
    void cancellationDuringShutdownDoesNotInterruptEitherPool() throws SQLException {
        when(ps.executeLargeUpdate()).thenReturn(1L);
        JdbcHandle h = handle(PrecheckMode.OFF, 1000);
        h.execute(UPDATE, List.of(), WRITE);
        Thread caller = Thread.currentThread();
        doAnswer(invocation -> {
            caller.interrupt();
            assertFalse(Thread.currentThread().isInterrupted(), "关闭读池时收到调用方的中断");
            return null;
        }).when(readPool).close();
        doAnswer(invocation -> {
            assertFalse(Thread.currentThread().isInterrupted(), "关闭写池时继承了调用方的中断");
            return null;
        }).when(writePool).close();
        try {
            h.close();
            assertTrue(caller.isInterrupted());
        } finally {
            Thread.interrupted();
        }
        verify(readPool).close();
        verify(writePool).close();
    }

    @Test
    void shutdownKeepsTheOriginalFailureAndClosesTheOtherPool() throws SQLException {
        when(ps.executeLargeUpdate()).thenReturn(1L);
        JdbcHandle h = handle(PrecheckMode.OFF, 1000);
        h.execute(UPDATE, List.of(), WRITE);
        var failure = new IllegalStateException("read pool");
        doThrow(failure).when(readPool).close();
        assertSame(failure, assertThrows(IllegalStateException.class, h::close));
        verify(writePool).close();
    }

    @Test
    void closeWithoutWritePoolOnlyClosesReadPool() {
        JdbcHandle h = handle(PrecheckMode.OFF, 1000);
        h.close();
        verify(readPool).close();
        assertEquals(0, created.get());
        // 关闭之后不再创建可写连接池
        assertThrows(RuntimeException.class, () -> h.execute(UPDATE, List.of(), WRITE));
        assertEquals(0, created.get());
        verify(writePool, times(0)).close();
    }
}
