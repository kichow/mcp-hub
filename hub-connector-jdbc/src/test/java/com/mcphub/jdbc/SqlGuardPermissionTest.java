package com.mcphub.jdbc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.ast.statement.SQLShowTablesStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlExplainStatement;
import com.alibaba.druid.sql.dialect.mysql.ast.statement.MySqlSelectQueryBlock;
import com.alibaba.druid.sql.dialect.mysql.visitor.MySqlASTVisitorAdapter;
import com.alibaba.druid.sql.visitor.SQLASTVisitor;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import java.sql.Connection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 护栏按调用方的数据权限判定语句类型、读写库范围和不带 WHERE 的写操作。
 */
class SqlGuardPermissionTest {

    static final GuardPolicy POLICY = SqlGuardFixpointTest.POLICY;

    // 数据源默认库 test，不限库
    static final SchemaScope SCOPE = new SchemaScope("test", Set.of());

    static final Set<String> READS = Set.of("SELECT", "SHOW", "DESCRIBE", "EXPLAIN");

    static final Set<String> ALL = Set.of("SELECT", "SHOW", "DESCRIBE", "EXPLAIN", "INSERT", "UPDATE", "DELETE");

    // 可查 shop、test，可改 test，不允许不带 WHERE
    static final DataPermission WRITER = new DataPermission(ALL, Set.of("shop", "test"), Set.of("test"), false);

    final SqlGuard guard = new SqlGuard(new MySqlLikeDialect());

    private CheckedSql query(String sql, DataPermission permission) {
        return guard.check(sql, SCOPE, POLICY, new SqlAccess(permission, false));
    }

    private CheckedSql execute(String sql, DataPermission permission) {
        return guard.check(sql, SCOPE, POLICY, new SqlAccess(permission, true));
    }

    private static GuardRejectedException rejected(String rule, org.junit.jupiter.api.function.Executable call) {
        var e = assertThrows(GuardRejectedException.class, call);
        assertEquals(rule, e.rule(), e.getMessage());
        return e;
    }

    @Test
    void readToolRejectsWriteStatement() {
        var e = rejected("STATEMENT_TYPE", () -> query("UPDATE t SET a=1 WHERE id=1", WRITER));
        assertTrue(e.getMessage().contains("sql_execute"), e.getMessage());
    }

    @Test
    void writeToolRejectsRead() {
        var e = rejected("STATEMENT_TYPE", () -> execute("SELECT 1", WRITER));
        assertTrue(e.getMessage().contains("请改用 sql_query"), e.getMessage());
    }

    @Test
    void statementNotInPermission() {
        DataPermission selectOnly = new DataPermission(Set.of("SELECT"), Set.of(), Set.of(), false);
        var e = rejected("STATEMENT_TYPE", () -> query("SHOW TABLES", selectOnly));
        assertTrue(e.getMessage().contains("SHOW"), e.getMessage());
        // 写语句同样要在权限里
        DataPermission updateOnly = new DataPermission(Set.of("SELECT", "UPDATE"), Set.of(), Set.of("test"), false);
        e = rejected("STATEMENT_TYPE", () -> execute("DELETE FROM t WHERE id=1", updateOnly));
        assertTrue(e.getMessage().contains("你的权限不允许 DELETE 语句"), e.getMessage());
        assertDoesNotThrow(() -> execute("UPDATE t SET a=1 WHERE id=1", updateOnly));
    }

    @Test
    void readOnlyPermissionKeepsReadsAndRejectsWrites() {
        DataPermission readOnly = DataPermission.readOnly();
        assertEquals(READS, readOnly.statements());
        assertEquals(StatementKind.SELECT, query("SELECT * FROM t", readOnly).kind());
        assertNull(query("SELECT * FROM t", readOnly).writeTargetSchema());
        rejected("STATEMENT_TYPE", () -> execute("UPDATE t SET a=1 WHERE id=1", readOnly));
    }

    @Test
    void selectForUpdateRejectedOnReadTool() {
        rejected("DANGEROUS_SYNTAX", () -> query("SELECT * FROM t WHERE id=1 FOR UPDATE", WRITER));
        rejected("DANGEROUS_SYNTAX", () -> query("SELECT * FROM t INTO OUTFILE '/tmp/x'", WRITER));
        // 写工具也不接受查询
        rejected("STATEMENT_TYPE", () -> execute("SELECT * FROM t WHERE id=1 FOR UPDATE", WRITER));
    }

    @Test
    void writeTargetMustBeInWriteSchemas() {
        rejected("SCHEMA_DENIED", () -> execute("UPDATE shop.t SET a=1 WHERE id=1", WRITER));
        rejected("SCHEMA_DENIED", () -> execute("DELETE FROM shop.t WHERE id=1", WRITER));
        rejected("SCHEMA_DENIED", () -> execute("INSERT INTO shop.t(a) VALUES (1)", WRITER));
        // 子查询里引用的库按读判断，在可查的库里即可
        var c = execute("UPDATE test.t SET a=1 WHERE id IN (SELECT id FROM shop.o)", WRITER);
        assertEquals(StatementKind.UPDATE, c.kind());
        assertEquals("test", c.writeTargetSchema());
        // 未写库名时按默认库 test
        assertEquals("test", execute("UPDATE t SET a=1 WHERE id=1", WRITER).writeTargetSchema());
        // 子查询引用了可查的库之外的库
        rejected("SCHEMA_DENIED", () -> execute("UPDATE test.t SET a=1 WHERE id IN (SELECT id FROM other.o)", WRITER));
        rejected("SCHEMA_DENIED", () -> execute("UPDATE t SET a=(SELECT MAX(x) FROM other.o) WHERE id=1", WRITER));
        // 系统库永远拒绝，即使写在可改的库里
        DataPermission sys = new DataPermission(ALL, Set.of(), Set.of("mysql"), false);
        rejected("SCHEMA_DENIED", () -> execute("UPDATE mysql.user SET a=1 WHERE id=1", sys));
    }

    @Test
    void writeTargetWithoutAnySchemaRejected() {
        SchemaScope noDefault = new SchemaScope(null, Set.of());
        rejected("SCHEMA_DENIED",
                () -> guard.check("UPDATE t SET a=1 WHERE id=1", noDefault, POLICY, new SqlAccess(WRITER, true)));
    }

    @Test
    void writeTargetAlsoBoundByDatasourceScope() {
        // 数据源只允许 shop 时，可改的库写了 test 也不能改 test
        SchemaScope shopOnly = new SchemaScope("test", Set.of("shop"));
        rejected("SCHEMA_DENIED",
                () -> guard.check("UPDATE t SET a=1 WHERE id=1", shopOnly, POLICY, new SqlAccess(WRITER, true)));
    }

    @Test
    void readSchemasRestrictReads() {
        DataPermission testOnly = new DataPermission(READS, Set.of("test"), Set.of(), false);
        rejected("SCHEMA_DENIED", () -> query("SELECT * FROM shop.t", testOnly));
        rejected("SCHEMA_DENIED", () -> query("SELECT * FROM t WHERE id IN (SELECT id FROM shop.o)", testOnly));
        rejected("SCHEMA_DENIED", () -> query("SHOW TABLES FROM shop", testOnly));
        rejected("SCHEMA_DENIED", () -> query("DESCRIBE shop.t", testOnly));
        rejected("SCHEMA_DENIED", () -> query("SELECT shop.f(1) FROM t", testOnly));
        assertDoesNotThrow(() -> query("SELECT * FROM test.t", testOnly));
        assertDoesNotThrow(() -> query("SELECT * FROM t", testOnly));
        // 可查的库与数据源允许的库取交集
        SchemaScope shopOnly = new SchemaScope("shop", Set.of("shop"));
        rejected("SCHEMA_DENIED",
                () -> guard.check("SELECT * FROM test.t", shopOnly, POLICY, new SqlAccess(testOnly, false)));
        rejected("SCHEMA_DENIED",
                () -> guard.check("SELECT * FROM shop.t", shopOnly, POLICY, new SqlAccess(testOnly, false)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE t SET a=1",
            "DELETE FROM t",
            "DELETE FROM t WHERE 1=1",
            "DELETE FROM t WHERE TRUE",
            "DELETE FROM t WHERE 1",
            "UPDATE t SET a=1 WHERE 2>1",
            "DELETE FROM t WHERE NOT FALSE",
            "DELETE FROM t WHERE id=5 OR 1=1",
            "DELETE FROM t WHERE (1=1) AND (2=2)",
            "DELETE FROM t WHERE 'a'",
            "DELETE FROM t WHERE NOW() > '2000-01-01'",
            "DELETE FROM t WHERE UTC_TIMESTAMP",
            "DELETE FROM t WHERE id=1 OR UTC_TIMESTAMP",
            "UPDATE t SET a=1 WHERE UTC_DATE",
            "DELETE FROM t WHERE test.f()",
    })
    void unconditionalWriteRejected(String sql) {
        rejected("UNCONDITIONAL_WRITE", () -> execute(sql, WRITER));
        DataPermission unconditional = new DataPermission(ALL, Set.of("shop", "test"), Set.of("test"), true);
        assertDoesNotThrow(() -> execute(sql, unconditional));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "DELETE FROM t WHERE id=5",
            "DELETE FROM t WHERE 1=1 AND id=5",
            "DELETE FROM t WHERE id=5 OR 1=0",
            "DELETE FROM t WHERE 1=0",
            "UPDATE t SET a=1 WHERE id IN (SELECT id FROM shop.o)",
            "DELETE FROM t WHERE `utc_date` = 1",
    })
    void conditionalWriteAllowed(String sql) {
        assertDoesNotThrow(() -> execute(sql, WRITER));
    }

    @Test
    void limitIsNotWhere() {
        rejected("UNCONDITIONAL_WRITE", () -> execute("DELETE FROM t LIMIT 10", WRITER));
        var c = execute("UPDATE t SET a=1 WHERE b=2 ORDER BY id LIMIT 5", WRITER);
        assertEquals(StatementKind.UPDATE, c.kind());
        assertNull(c.limit());
    }

    @Test
    void insertSelectRejected() {
        rejected("STATEMENT_TYPE", () -> execute("INSERT INTO t(a) SELECT a FROM shop.o", WRITER));
        // 值里带子查询同样是从别处读出再写入
        rejected("STATEMENT_TYPE", () -> execute("INSERT INTO t(a) VALUES ((SELECT a FROM shop.o LIMIT 1))", WRITER));
    }

    @Test
    void onDuplicateRejected() {
        rejected("STATEMENT_TYPE", () -> execute("INSERT INTO t(a) VALUES (1) ON DUPLICATE KEY UPDATE a=2", WRITER));
    }

    @Test
    void multiTableUpdateRejected() {
        rejected("STATEMENT_TYPE", () -> execute("UPDATE t JOIN u ON t.id=u.id SET t.a=1 WHERE u.b=2", WRITER));
        rejected("STATEMENT_TYPE", () -> execute("UPDATE t, u SET t.a=1 WHERE t.id=u.id", WRITER));
    }

    @Test
    void multiTableDeleteRejected() {
        rejected("STATEMENT_TYPE", () -> execute("DELETE t FROM t JOIN u ON t.id=u.id WHERE u.b=1", WRITER));
        rejected("STATEMENT_TYPE", () -> execute("DELETE FROM t USING t JOIN u ON t.id=u.id WHERE u.b=1", WRITER));
        rejected("STATEMENT_TYPE", () -> execute("DELETE t, u FROM t JOIN u ON t.id=u.id WHERE u.b=1", WRITER));
    }

    @Test
    void otherWritesStillRejected() {
        for (String sql : List.of("REPLACE INTO t VALUES (1)", "TRUNCATE TABLE t", "DROP TABLE t",
                "CREATE TABLE x (a INT)", "WITH c AS (SELECT 1) UPDATE t SET a=1 WHERE id IN (SELECT * FROM c)")) {
            rejected("STATEMENT_TYPE", () -> execute(sql, WRITER));
        }
    }

    @Test
    void insertValuesAllowed() {
        var c = execute("INSERT INTO test.t(a,b) VALUES (1,'x')", WRITER);
        assertEquals(StatementKind.INSERT, c.kind());
        assertEquals("test", c.writeTargetSchema());
        assertEquals("INSERT INTO test.t (a, b) VALUES (1, 'x')", c.sql());
        assertNull(c.limit());
        assertEquals(StatementKind.INSERT, execute("INSERT INTO t VALUES (1, 'x'), (2, 'y')", WRITER).kind());
        // 可查 shop、可改 app：目标表后面的列名括号不是带库名的函数调用，不按读检查
        DataPermission appWriter = new DataPermission(ALL, Set.of("shop"), Set.of("app"), false);
        assertEquals("app", execute("INSERT INTO app.t (a) VALUES (1)", appWriter).writeTargetSchema());
        // 带反引号的目标库去掉引号
        assertEquals("app", execute("INSERT INTO `app`.t (a) VALUES (1)", appWriter).writeTargetSchema());
        // 值里真正的带库名函数调用仍按读检查
        rejected("SCHEMA_DENIED", () -> execute("INSERT INTO app.t (a) VALUES (other.f(1))", appWriter));
    }

    @Test
    void writeFunctionSchemaMustBeWritable() {
        // 可查 shop、app，可改 app：写语句里带库名的函数调用，库必须在可改的库里
        DataPermission appWriter = new DataPermission(ALL, Set.of("shop", "app"), Set.of("app"), false);
        var e = rejected("SCHEMA_DENIED", () -> execute("INSERT INTO app.t (a) VALUES (shop.f(1))", appWriter));
        assertTrue(e.getMessage().contains("你的权限不允许修改库 shop 的数据"), e.getMessage());
        rejected("SCHEMA_DENIED", () -> execute("UPDATE app.t SET a=shop.f(1) WHERE id=1", appWriter));
        rejected("SCHEMA_DENIED", () -> execute("DELETE FROM app.t WHERE id=shop.f(1)", appWriter));
        // 库名大小写和引号不影响判断
        rejected("SCHEMA_DENIED", () -> execute("UPDATE app.t SET a=`SHOP`.f(1) WHERE id=1", appWriter));
        assertDoesNotThrow(() -> execute("UPDATE app.t SET a=app.f(1) WHERE id=1", appWriter));
        assertDoesNotThrow(() -> execute("UPDATE app.t SET a=`APP`.f(1) WHERE id=1", appWriter));
        // 读语句不受影响：shop 在可查的库里即可
        assertDoesNotThrow(() -> query("SELECT shop.f(1)", appWriter));
        assertDoesNotThrow(() -> query("SELECT shop.f(1)", DataPermission.readOnly()));
    }

    @Test
    void writeStillRunsDangerousChecks() {
        rejected("DANGEROUS_FUNCTION", () -> execute("UPDATE t SET a=SLEEP(5) WHERE id=1", WRITER));
        rejected("DANGEROUS_FUNCTION", () -> execute("INSERT INTO t(a) VALUES (SLEEP(5))", WRITER));
        rejected("DANGEROUS_SYNTAX", () -> execute("UPDATE /*+ NO_INDEX(t) */ t SET a=1 WHERE id=1", WRITER));
        rejected("MULTI_STATEMENT", () -> execute("UPDATE t SET a=1 WHERE id=1; DELETE FROM t WHERE id=2", WRITER));
        rejected("DANGEROUS_SYNTAX",
                () -> execute("UPDATE t SET a=1 WHERE id IN (SELECT id FROM shop.o FOR UPDATE)", WRITER));
    }

    // 数据源只允许 test 库，开启了允许查询系统库
    static final SchemaScope SYSTEM_SCOPE = new SchemaScope("test", Set.of("test"), true);

    // 可查 test、可改 test，并且可查系统库
    static final DataPermission SYSTEM_WRITER = new DataPermission(ALL, Set.of("test"), Set.of("test"), false, true);

    private CheckedSql systemQuery(String sql, SchemaScope scope, DataPermission permission) {
        return guard.check(sql, scope, POLICY, new SqlAccess(permission, false));
    }

    @Test
    void systemSchemaNeedsBothSwitches() {
        DataPermission reader = new DataPermission(READS, Set.of("test"), Set.of(), false, true);
        DataPermission plain = new DataPermission(READS, Set.of("test"), Set.of(), false);
        String sql = "SELECT * FROM performance_schema.events_statements_summary_by_digest";
        // 数据源没开：可查系统库也不行
        var e = rejected("SCHEMA_DENIED", () -> systemQuery(sql, new SchemaScope("test", Set.of("test")), reader));
        assertEquals("不允许访问系统库 performance_schema", e.getMessage());
        // 数据源开了、这个人没勾：不行
        rejected("SCHEMA_DENIED", () -> systemQuery(sql, SYSTEM_SCOPE, plain));
        // 两个都开：不受数据源允许的库和个人可查的库限制
        assertDoesNotThrow(() -> systemQuery(sql, SYSTEM_SCOPE, reader));
        assertDoesNotThrow(() -> systemQuery("SELECT * FROM `SYS`.x$statement_analysis", SYSTEM_SCOPE, reader));
        assertDoesNotThrow(() -> systemQuery("SELECT sys.format_bytes(1)", SYSTEM_SCOPE, reader));
        assertDoesNotThrow(() -> systemQuery("SHOW TABLES FROM mysql", SYSTEM_SCOPE, reader));
        // 业务库仍按名单
        rejected("SCHEMA_DENIED", () -> systemQuery("SELECT * FROM shop.o", SYSTEM_SCOPE, reader));
        // information_schema 里的会话表仍然拒绝
        rejected("SCHEMA_DENIED", () -> systemQuery("SELECT * FROM information_schema.processlist", SYSTEM_SCOPE,
                reader));
    }

    @Test
    void systemSchemaNeverWritable() {
        DataPermission writesMysql = new DataPermission(ALL, Set.of("test"), Set.of("test", "mysql"), true, true);
        SqlAccess write = new SqlAccess(writesMysql, true);
        var e = rejected("SCHEMA_DENIED",
                () -> guard.check("UPDATE mysql.user SET a=1 WHERE id=1", SYSTEM_SCOPE, POLICY, write));
        assertEquals("不允许访问系统库 mysql", e.getMessage());
        rejected("SCHEMA_DENIED",
                () -> guard.check("INSERT INTO performance_schema.t(a) VALUES (1)", SYSTEM_SCOPE, POLICY, write));
        // 写语句里调用系统库的函数也不行
        var f = rejected("SCHEMA_DENIED", () -> guard.check("UPDATE test.t SET a=sys.format_bytes(1) WHERE id=1",
                SYSTEM_SCOPE, POLICY, new SqlAccess(SYSTEM_WRITER, true)));
        assertEquals("写语句里不能引用系统库 sys，系统库只能用读语句查询", f.getMessage());
        // 写语句里读系统库也不行：会把系统库的内容复制进业务表
        var g = rejected("SCHEMA_DENIED", () -> guard.check(
                "UPDATE test.t SET a=(SELECT authentication_string FROM mysql.user LIMIT 1) WHERE id=1",
                SYSTEM_SCOPE, POLICY, new SqlAccess(SYSTEM_WRITER, true)));
        assertEquals("写语句里不能引用系统库 mysql，系统库只能用读语句查询", g.getMessage());
        rejected("SCHEMA_DENIED", () -> guard.check(
                "DELETE FROM test.t WHERE id IN (SELECT thread_id FROM performance_schema.threads)",
                SYSTEM_SCOPE, POLICY, new SqlAccess(SYSTEM_WRITER, true)));
        rejected("SCHEMA_DENIED", () -> guard.check("INSERT INTO test.t(a) VALUES ((SELECT 1 FROM sys.version))",
                SYSTEM_SCOPE, POLICY, new SqlAccess(SYSTEM_WRITER, true)));
    }

    @Test
    void structureToolsFollowSystemSwitch() {
        DataPermission reader = new DataPermission(READS, Set.of("test"), Set.of(), false, true);
        assertDoesNotThrow(() -> guard.checkReadable("performance_schema", SYSTEM_SCOPE, reader));
        rejected("SCHEMA_DENIED", () -> guard.checkReadable("performance_schema", SYSTEM_SCOPE,
                new DataPermission(READS, Set.of(), Set.of(), false)));
        rejected("SCHEMA_DENIED", () -> guard.checkReadable("sys", new SchemaScope("test", Set.of()), reader));
    }

    @Test
    void scopeParsesSystemSwitch() {
        assertTrue(SchemaScope.fromConfig(java.util.Map.of("allowSystemSchemas", "TRUE")).systemSchemasReadable());
        assertFalse(SchemaScope.fromConfig(java.util.Map.of("allowSystemSchemas", "false")).systemSchemasReadable());
        assertFalse(SchemaScope.fromConfig(java.util.Map.of()).systemSchemasReadable());
    }

    @Test
    void statementKindKeywords() {
        assertTrue(StatementKind.INSERT.write());
        assertTrue(StatementKind.UPDATE.write());
        assertTrue(StatementKind.DELETE.write());
        assertEquals("DESCRIBE", StatementKind.DESCRIBE.keyword());
        assertFalse(StatementKind.SELECT.write());
    }

    @Test
    void permissionAllows() {
        assertTrue(WRITER.allows("UPDATE"));
        assertFalse(DataPermission.readOnly().allows("UPDATE"));
        // 只授权的权限只用于 Redis、Nacos，不放行任何 SQL 语句
        assertFalse(DataPermission.grantedOnly().allows("SELECT"));
    }

    /**
     * 与 MySQL 方言一致的护栏规则：MySQL 语法树、系统库、函数黑名单、SHOW TABLES 和 DESCRIBE。
     */
    static final class MySqlLikeDialect implements SqlDialect {

        @Override
        public DbType dbType() {
            return DbType.mysql;
        }

        @Override
        public Set<String> systemSchemas() {
            return Set.of("mysql", "performance_schema", "sys");
        }

        @Override
        public Set<String> deniedTables() {
            return Set.of("information_schema.processlist");
        }

        @Override
        public Set<String> deniedFunctions() {
            return Set.of("sleep", "benchmark");
        }

        @Override
        public SQLASTVisitor nodeVisitor(Consumer<SQLObject> onEnter) {
            return new MySqlASTVisitorAdapter() {
                @Override
                public void preVisit(SQLObject x) {
                    onEnter.accept(x);
                    if (x instanceof MySqlSelectQueryBlock block && block.getWith() != null) {
                        block.getWith().accept(this);
                    }
                }
            };
        }

        @Override
        public boolean isAllowedShow(SQLStatement stmt) {
            return stmt instanceof SQLShowTablesStatement;
        }

        @Override
        public Optional<String> describedTable(SQLStatement stmt) {
            if (stmt instanceof MySqlExplainStatement s && s.getStatement() == null && s.getTableName() != null) {
                return Optional.of(s.getTableName().toString());
            }
            return Optional.empty();
        }

        @Override
        public Optional<String> showSchema(SQLStatement stmt) {
            return Optional.empty();
        }

        @Override
        public String jdbcUrl(DatasourceDef def, GuardPolicy policy, boolean write) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int fetchSize() {
            return 0;
        }

        @Override
        public String listTablesSql() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String describeColumnsSql() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String describeIndexesSql() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String tableCommentSql() {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<FullScan> fullScans(Connection conn, String sql, List<Object> params, long threshold,
                                        int timeoutSeconds, boolean sampleScan) {
            throw new UnsupportedOperationException();
        }
    }
}
