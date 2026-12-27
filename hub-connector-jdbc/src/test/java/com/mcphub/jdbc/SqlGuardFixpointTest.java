package com.mcphub.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.mcphub.core.DataPermission;
import com.mcphub.core.Env;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

class SqlGuardFixpointTest {

    // 默认护栏：默认 200 行，上限 1000 行
    static final GuardPolicy POLICY = GuardPolicy.resolve(
            new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024, List.of(), 8L * 1024 * 1024, null),
            GuardOverrides.none(), Env.PROD, "sql");

    static final SchemaScope SCOPE = new SchemaScope("app", Set.of("app"));

    // 只读工具、只读权限，与接入按人权限之前的行为一致
    static final SqlAccess READ = new SqlAccess(DataPermission.readOnly(), false);

    private final SqlDialect dialect = dialect();

    private static SqlDialect dialect() {
        SqlDialect d = mock(SqlDialect.class);
        when(d.dbType()).thenReturn(DbType.dm);
        when(d.nodeVisitor(any())).thenCallRealMethod();
        when(d.parseStatements(any())).thenCallRealMethod();
        return d;
    }

    /**
     * 与护栏默认一致的打印：关键字大写、不换行。
     */
    private static String print(SQLStatement stmt) {
        return SQLUtils.toSQLString(stmt, DbType.dm, new SQLUtils.FormatOption(true, false)).trim();
    }

    @Test
    void stableRegenerationPasses() {
        SqlGuard guard = new SqlGuard(dialect, SqlGuardFixpointTest::print);
        assertEquals("SELECT * FROM t LIMIT 200", guard.check("SELECT * FROM t", SCOPE, POLICY, READ).sql());
    }

    @Test
    void a14LimitInSqlOnlyWhenTheSqlCarriesIt() {
        SqlGuard guard = new SqlGuard(dialect, SqlGuardFixpointTest::print);
        // 补上或保留在 SQL 里的 LIMIT 由数据库执行，不必再用 setMaxRows
        assertTrue(guard.check("SELECT * FROM t", SCOPE, POLICY, READ).limitInSql());
        assertTrue(guard.check("SELECT * FROM t LIMIT 5000", SCOPE, POLICY, READ).limitInSql());
        assertTrue(guard.check("SELECT a FROM t UNION SELECT a FROM u", SCOPE, POLICY, READ).limitInSql());
        // 方言要求集合运算不改写 SQL 时，行数只能靠 setMaxRows
        when(dialect.capsSetOperationByMaxRows()).thenReturn(true);
        assertFalse(guard.check("SELECT a FROM t UNION SELECT a FROM u", SCOPE, POLICY, READ).limitInSql());
        assertTrue(guard.check("SELECT a FROM t", SCOPE, POLICY, READ).limitInSql());
    }

    @Test
    void rejectsRegenerationThatNeverStabilizes() {
        // 每次重新生成都与上一次不同（这里在结尾交替加空格），始终到不了不动点，拒绝
        AtomicInteger calls = new AtomicInteger();
        Function<SQLStatement, String> flapping = stmt -> print(stmt) + (calls.incrementAndGet() % 2 == 0 ? " " : "");
        SqlGuard guard = new SqlGuard(dialect, flapping);
        var e = assertThrows(GuardRejectedException.class, () -> guard.check("SELECT * FROM t", SCOPE, POLICY, READ));
        assertEquals("PARSE_ERROR", e.rule(), e.getMessage());
    }

    @Test
    void tokenComparisonSeesNumbersAndPlaceholders() {
        // 数字、占位符的 stringVal 不会更新，比较要按原文：只差一个数字也算不同，只差空白才算相同
        SqlGuard guard = new SqlGuard(dialect);
        assertFalse(guard.sameTokens("SELECT * FROM t LIMIT 200", "SELECT * FROM t LIMIT 100"));
        assertFalse(guard.sameTokens("SELECT * FROM t WHERE a = 1.5", "SELECT * FROM t WHERE a = 2.5"));
        assertFalse(guard.sameTokens("SELECT * FROM t WHERE a = ?", "SELECT * FROM t WHERE a = 1"));
        assertFalse(guard.sameTokens("SELECT 'a b' FROM t", "SELECT 'a  b' FROM t"));
        assertTrue(guard.sameTokens("SELECT a FROM   t LIMIT 200", "SELECT a FROM t LIMIT 200"));
    }

    @Test
    void rejectsRewriteThatOnlyChangesANumber() {
        // 复核时重新生成的结果只改了一个数字（不是行数限制），也必须拒绝
        AtomicInteger calls = new AtomicInteger();
        Function<SQLStatement, String> rewriting = stmt -> {
            String sql = print(stmt);
            return calls.incrementAndGet() == 1 ? sql : sql.replace("a = 1", "a = 2");
        };
        SqlGuard guard = new SqlGuard(dialect, rewriting);
        var e = assertThrows(GuardRejectedException.class,
                () -> guard.check("SELECT * FROM t WHERE a = 1", SCOPE, POLICY, READ));
        assertEquals("PARSE_ERROR", e.rule(), e.getMessage());
    }

    @Test
    void rejectsUnstableRegeneration() {
        // 第二次重新生成的结果与第一次不同：执行的语句不是复核过的形式，拒绝
        AtomicInteger calls = new AtomicInteger();
        Function<SQLStatement, String> unstable = stmt -> {
            String sql = print(stmt);
            return calls.incrementAndGet() == 1 ? sql : sql.replace("LIMIT 200", "LIMIT 100");
        };
        SqlGuard guard = new SqlGuard(dialect, unstable);
        var e = assertThrows(GuardRejectedException.class, () -> guard.check("SELECT * FROM t", SCOPE, POLICY, READ));
        assertEquals("PARSE_ERROR", e.rule(), e.getMessage());
    }
}
