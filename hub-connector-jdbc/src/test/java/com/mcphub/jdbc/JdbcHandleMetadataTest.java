package com.mcphub.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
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
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class JdbcHandleMetadataTest {

    private static final String HINT = "达梦里不加引号的名字是大写";
    // 可查的库不限
    private static final DataPermission ANY = new DataPermission(Set.of("SELECT"), Set.of(), Set.of(), false);

    private final SqlDialect dialect = mock(SqlDialect.class);
    private final PreparedStatement ps = mock(PreparedStatement.class);
    private final HikariDataSource dataSource = mock(HikariDataSource.class);
    private final JdbcHandle handle;

    JdbcHandleMetadataTest() throws SQLException {
        when(dialect.dbType()).thenReturn(DbType.dm);
        when(dialect.schemaNoun()).thenReturn("模式");
        when(dialect.columnRead(anyInt(), any())).thenReturn(ColumnRead.OBJECT);
        when(dialect.normalizeValue(any())).thenCallRealMethod();
        when(dialect.normalizeValue(any(), anyInt())).thenCallRealMethod();
        when(dialect.listTablesSql()).thenReturn("LIST");
        when(dialect.tableCommentSql()).thenReturn("COMMENT");
        when(dialect.describeColumnsSql()).thenReturn("COLUMNS");
        when(dialect.describeIndexesSql()).thenReturn("INDEXES");
        // 模拟达梦：不加引号的名字折成大写，空结果时给出提示
        when(dialect.metadataName(anyString())).thenAnswer(inv -> ((String) inv.getArgument(0)).trim()
                .toUpperCase(Locale.ROOT));
        when(dialect.emptyMetadataHint()).thenReturn(HINT);
        ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(mock(ResultSetMetaData.class));
        when(ps.executeQuery()).thenReturn(rs);
        Connection conn = mock(Connection.class);
        when(conn.prepareStatement(anyString())).thenReturn(ps);
        when(dataSource.getConnection()).thenReturn(conn);
        handle = limited(256 * 1024);
    }

    private JdbcHandle limited(int bytes) {
        return new JdbcHandle(dataSource, dialect, new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000,
                2000, bytes, true, List.of()), new SchemaScope("HUB_IT", Set.of()));
    }

    private ResultSet rows(String... values) throws SQLException {
        var md = mock(ResultSetMetaData.class);
        when(md.getColumnCount()).thenReturn(1);
        when(md.getColumnLabel(1)).thenReturn("v");
        when(md.getColumnTypeName(1)).thenReturn("VARCHAR");
        var rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(md);
        var cursor = new AtomicInteger(-1);
        when(rs.next()).thenAnswer(inv -> cursor.incrementAndGet() < values.length);
        when(rs.getObject(1)).thenAnswer(inv -> values[cursor.get()]);
        return rs;
    }

    @Test
    void emptyTableHintCountsTowardsTheFinalResultLimit() {
        var expected = new QueryResult(List.of(), List.of(), false, null, List.of(HINT));
        int bytes = new JsonMapper().writeValueAsBytes(expected).length;
        assertEquals(expected, limited(bytes).listTables(null, null, ANY));
        var e = assertThrows(ToolUserException.class, () -> limited(bytes - 1).listTables(null, null, ANY));
        assertTrue(e.getMessage().contains("字节上限"));
    }

    @Test
    void tableDescriptionBudgetsEscapedCommentAndBothResultSetsTogether() throws SQLException {
        String comment = "中😀\n\"".repeat(10);
        var fields = List.of(new Column("v", "VARCHAR"));
        var columns = new QueryResult(fields, List.of(List.of("col")), false, null, List.of());
        var indexes = new QueryResult(fields, List.of(), false, null, List.of());
        var expected = new TableDescription("HUB_IT", "USERS", comment, columns, indexes);
        int bytes = new JsonMapper().writeValueAsBytes(expected).length;
        var first = rows(comment);
        ResultSet[] rest = {rows("col"), rows(), rows(comment), rows("col"), rows()};
        when(ps.executeQuery()).thenReturn(first, rest);
        assertEquals(expected, limited(bytes).describe("users", ANY));
        var e = assertThrows(ToolUserException.class, () -> limited(bytes - 1).describe("users", ANY));
        assertTrue(e.getMessage().contains("字节上限"));
    }

    @Test
    void tableDescriptionKeepsFallbackWarningWhenTruncatingIndexes() throws SQLException {
        var failure = new SQLException("index detail unavailable");
        String warning = "只有基础索引信息\n\"".repeat(3);
        when(dialect.indexFallback(failure)).thenReturn(Optional.of(new SqlDialect.IndexFallback("BASIC", warning)));
        String comment = "注释".repeat(40);
        String firstIndex = "i".repeat(100);
        var comments = rows(comment);
        var cols = rows("c".repeat(180));
        var idx = rows(firstIndex, "j".repeat(200));
        when(ps.executeQuery()).thenReturn(comments, cols).thenThrow(failure).thenReturn(idx);
        var description = limited(1024).describe("users", ANY);
        assertEquals(comment, description.comment());
        assertFalse(description.columns().truncated());
        assertEquals(List.of(List.of(firstIndex)), description.indexes().rows());
        assertTrue(description.indexes().truncated());
        assertEquals(List.of(warning), description.indexes().warnings());
        assertTrue(new JsonMapper().writeValueAsBytes(description).length <= 1024);
    }

    @Test
    void schemaCandidatesMatchAsciiCaseWithoutFoldingOtherCharacters() throws SQLException {
        var ds = mock(HikariDataSource.class);
        var conn = mock(Connection.class);
        var st = mock(Statement.class);
        var rs = mock(ResultSet.class);
        when(dialect.listSchemasSql()).thenReturn("SCHEMAS");
        when(ds.getConnection()).thenReturn(conn);
        when(conn.createStatement()).thenReturn(st);
        when(st.executeQuery("SCHEMAS")).thenReturn(rs);
        when(rs.next()).thenReturn(true, true, false);
        when(rs.getString(1)).thenReturn("KPI", "KPI");
        var policy = new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, 2000, 256 * 1024, true, List.of());
        var scoped = new JdbcHandle(ds, dialect, policy, new SchemaScope("kpi", Set.of("kpi")));
        assertEquals(List.of("KPI"), scoped.schemas());
    }

    @Test
    void a13NamesFoldedByTheDialectAndEmptyResultHinted() throws SQLException {
        QueryResult r = handle.listTables("hub_it", "us%", ANY);
        verify(ps).setObject(1, "HUB_IT");
        verify(ps).setObject(2, "US%");
        assertEquals(List.of(HINT), r.warnings());
    }

    @Test
    void a13DefaultSchemaFromConfigIsNotFolded() throws SQLException {
        handle.listTables(null, null, ANY);
        verify(ps).setObject(1, "HUB_IT");
        verify(ps).setObject(2, "%");
    }

    @Test
    void a13MissingTableMentionsTheHint() throws SQLException {
        ToolUserException e = assertThrows(ToolUserException.class, () -> handle.describe("hub_it.users", ANY));
        assertTrue(e.getMessage().contains("HUB_IT.USERS") && e.getMessage().contains(HINT), e.getMessage());
        verify(ps).setObject(2, "USERS");
    }

    @Test
    void metadataLimitedByReadSchemasNotStatements() throws SQLException {
        // 没有任何语句权限、只能查 HUB_IT：看结构的工具不看语句，只按可查的库限制
        DataPermission onlyHubIt = new DataPermission(Set.of(), Set.of("HUB_IT"), Set.of(), false);
        handle.listTables(null, null, onlyHubIt);
        verify(ps).setObject(1, "HUB_IT");
        GuardRejectedException list = assertThrows(GuardRejectedException.class,
                () -> handle.listTables("other", null, onlyHubIt));
        assertEquals(SqlGuard.SCHEMA_DENIED, list.rule());
        GuardRejectedException describe = assertThrows(GuardRejectedException.class,
                () -> handle.describe("other.users", onlyHubIt));
        assertEquals(SqlGuard.SCHEMA_DENIED, describe.rule());
    }
}
