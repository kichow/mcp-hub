package com.mcphub.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.alibaba.druid.DbType;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.PrecheckMode;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class JdbcHandlePrivilegeTest {

    private static final GuardPolicy POLICY = new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, 2000,
            256 * 1024, true, List.of());

    private final SqlDialect dialect = mock(SqlDialect.class);
    private final HikariDataSource ds = mock(HikariDataSource.class);
    private final Connection conn = mock(Connection.class);
    private final JdbcHandle handle;

    JdbcHandlePrivilegeTest() throws SQLException {
        when(dialect.dbType()).thenReturn(DbType.mysql);
        when(dialect.nodeVisitor(any())).thenCallRealMethod();
        when(ds.getConnection()).thenReturn(conn);
        handle = new JdbcHandle(ds, dialect, POLICY, new SchemaScope(null, Set.of()));
    }

    @Test
    void dialectWithoutCheckDoesNotTouchThePool() throws SQLException {
        // 方言不做权限检查时不取连接
        when(dialect.supportsPrivilegeCheck()).thenReturn(false);
        assertEquals(List.of(), handle.privilegeWarnings());
        verify(ds, never()).getConnection();
        verify(dialect, never()).privilegeWarnings(any(), anyInt());
    }

    @Test
    void dialectWarningsReturned() throws SQLException {
        when(dialect.supportsPrivilegeCheck()).thenReturn(true);
        when(dialect.privilegeWarnings(any(), anyInt())).thenReturn(List.of("w"));
        assertEquals(List.of("w"), handle.privilegeWarnings());
        verify(conn).close();
    }

    @Test
    void checkFailureYieldsNoWarning() throws SQLException {
        when(dialect.supportsPrivilegeCheck()).thenReturn(true);
        when(dialect.privilegeWarnings(any(), anyInt())).thenThrow(new SQLException("denied"));
        assertEquals(List.of(), handle.privilegeWarnings());
    }
}
