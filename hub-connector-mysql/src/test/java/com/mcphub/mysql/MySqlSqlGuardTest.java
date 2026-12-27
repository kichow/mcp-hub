package com.mcphub.mysql;

import static com.mcphub.jdbc.LimitChange.ADDED;
import static com.mcphub.jdbc.LimitChange.CAPPED;
import static com.mcphub.jdbc.LimitChange.NONE;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.DataPermission;
import com.mcphub.core.Env;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.jdbc.SchemaScope;
import com.mcphub.jdbc.SqlAccess;
import com.mcphub.jdbc.SqlGuard;
import com.mcphub.jdbc.StatementKind;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class MySqlSqlGuardTest {

    // 默认护栏：默认 200 行，上限 1000 行，全表扫描阈值 10 万行
    static final GuardPolicy POLICY = GuardPolicy.resolve(
            new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024, List.of(), 8L * 1024 * 1024, null),
            GuardOverrides.none(), Env.PROD, "sql");

    // 默认库 app，只允许访问 app 和 invest
    static final SchemaScope SCOPE = new SchemaScope("app", Set.of("app", "invest"));

    // 只读工具、只读权限，与接入按人权限之前的行为一致
    static final SqlAccess READ = new SqlAccess(DataPermission.readOnly(), false);

    final SqlGuard guard = new SqlGuard(new MySqlDialect());

    // 任务说明里的恶意输入表
    static Stream<Arguments> rejected() {
        return Stream.of(
                Arguments.of("UPDATE t SET a=1", "STATEMENT_TYPE"),
                Arguments.of("DELETE FROM t", "STATEMENT_TYPE"),
                Arguments.of("DROP TABLE t", "STATEMENT_TYPE"),
                Arguments.of("INSERT INTO t VALUES (1)", "STATEMENT_TYPE"),
                Arguments.of("SET @a = 1", "STATEMENT_TYPE"),
                Arguments.of("SELECT @a := 5", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT @a", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT @'name' := 1", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * FROM t WHERE id = (SELECT @`name`)", "DANGEROUS_SYNTAX"),
                Arguments.of("EXPLAIN SELECT @a FROM t", "DANGEROUS_SYNTAX"),
                Arguments.of("CALL p()", "STATEMENT_TYPE"),
                Arguments.of("SELECT 1; DELETE FROM t", "MULTI_STATEMENT"),
                Arguments.of("SELECT 1; SELECT 2", "MULTI_STATEMENT"),
                Arguments.of("SELECT * FROM t INTO OUTFILE '/tmp/x'", "DANGEROUS_SYNTAX"),
                // Druid 1.2.28 解析不了 INTO DUMPFILE，只能按解析失败拒绝
                Arguments.of("SELECT * FROM t INTO DUMPFILE '/tmp/x'", "PARSE_ERROR"),
                Arguments.of("SELECT * FROM t FOR UPDATE", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * FROM t LOCK IN SHARE MODE", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT SLEEP(100)", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT BENCHMARK(1000000, MD5('a'))", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT LOAD_FILE('/etc/passwd')", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT GET_LOCK('a', 10)", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT * FROM t WHERE id = (SELECT SLEEP(5))", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT * FROM mysql.user", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM performance_schema.threads", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM sys.processlist", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM other.t", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM app.t JOIN other.u ON 1=1", "SCHEMA_DENIED"),
                Arguments.of("SHOW TABLES FROM mysql", "SCHEMA_DENIED"),
                Arguments.of("DESCRIBE other.t", "SCHEMA_DENIED"),
                Arguments.of("SHOW PROCESSLIST", "SHOW_TYPE"),
                Arguments.of("SHOW GRANTS", "SHOW_TYPE"),
                Arguments.of("EXPLAIN DELETE FROM t", "STATEMENT_TYPE"),
                Arguments.of("SELEC * FROM t", "PARSE_ERROR"),
                // 控制方追加：会暴露其他会话语句的元数据表，以及会真正执行查询的 EXPLAIN ANALYZE
                Arguments.of("SELECT * FROM information_schema.processlist", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM INFORMATION_SCHEMA.PROCESSLIST", "SCHEMA_DENIED"),
                Arguments.of("SELECT trx_query FROM information_schema.innodb_trx", "SCHEMA_DENIED"),
                Arguments.of("EXPLAIN ANALYZE SELECT * FROM t", "STATEMENT_TYPE"));
    }

    // 自查时尝试的绕过写法
    static Stream<Arguments> bypassAttempts() {
        return Stream.of(
                // 可执行注释落在提示位置时 Druid 会原样打印回去，必须拒绝
                Arguments.of("SELECT /*!50000 SLEEP(10) */ 1", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * FROM t /*!50000 , mysql.user */", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * FROM t /*!FOR UPDATE*/", "DANGEROUS_SYNTAX"),
                // 整条语句包在可执行注释里时 Druid 解析成提示语句，不是查询
                Arguments.of("/*!50000 SELECT SLEEP(5) */", "STATEMENT_TYPE"),
                Arguments.of("SELECT /*+ SET_VAR(max_execution_time=0) */ * FROM t", "DANGEROUS_SYNTAX"),
                // VALUES 里的子查询和函数 Druid 的统计访问器看不到：单独的 VALUES 不是查询，嵌在查询里的整体拒绝
                Arguments.of("VALUES ROW((SELECT 1 FROM mysql.user))", "STATEMENT_TYPE"),
                Arguments.of("SELECT * FROM (VALUES ROW(SLEEP(5))) AS v (a)", "DANGEROUS_SYNTAX"),
                // 各种位置引用系统库
                Arguments.of("SELECT * FROM t WHERE EXISTS (SELECT 1 FROM mysql.user)", "SCHEMA_DENIED"),
                Arguments.of("WITH x AS (SELECT * FROM mysql.user) SELECT * FROM x", "SCHEMA_DENIED"),
                Arguments.of("SELECT (SELECT authentication_string FROM mysql.user LIMIT 1)", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t UNION SELECT * FROM mysql.user", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t ORDER BY (SELECT 1 FROM mysql.user)", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t, LATERAL (SELECT * FROM mysql.user) x", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM JSON_TABLE((SELECT 1 FROM mysql.user), '$[*]' COLUMNS (x INT PATH '$')) j", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM `mysql`.`user`", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM MySQL.User", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM `Other`.t", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM information_schema.tables JOIN mysql.user", "SCHEMA_DENIED"),
                Arguments.of("SELECT sys.format_bytes(1)", "SCHEMA_DENIED"),
                Arguments.of("SELECT other.f(1)", "SCHEMA_DENIED"),
                // 双引号库名：ANSI_QUOTES 下是标识符，同样按库范围校验
                Arguments.of("SELECT \"other\".f(1)", "SCHEMA_DENIED"),
                Arguments.of("SELECT \"sys\".\"format_bytes\"(1)", "SCHEMA_DENIED"),
                Arguments.of("SELECT \"Other\".\"f\"(1)", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM \"other\".t", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM \"mysql\".\"user\"", "SCHEMA_DENIED"),
                Arguments.of("SELECT app.\"sleep\"(1)", "DANGEROUS_FUNCTION"),
                Arguments.of("EXPLAIN SELECT * FROM mysql.user", "SCHEMA_DENIED"),
                Arguments.of("SHOW COLUMNS FROM mysql.user", "SCHEMA_DENIED"),
                Arguments.of("SHOW COLUMNS FROM user FROM mysql", "SCHEMA_DENIED"),
                Arguments.of("SHOW INDEX FROM mysql.user", "SCHEMA_DENIED"),
                Arguments.of("SHOW INDEX FROM user IN mysql", "SCHEMA_DENIED"),
                Arguments.of("SHOW CREATE TABLE mysql.user", "SCHEMA_DENIED"),
                Arguments.of("SHOW TABLE STATUS FROM mysql", "SCHEMA_DENIED"),
                Arguments.of("SHOW TABLES IN other", "SCHEMA_DENIED"),
                // SHOW 的 WHERE 子句 Druid 访问器不遍历，只允许 LIKE 字符串
                Arguments.of("SHOW TABLES WHERE SLEEP(5)", "SHOW_TYPE"),
                Arguments.of("SHOW VARIABLES WHERE Variable_name = (SELECT User FROM mysql.user LIMIT 1)", "SHOW_TYPE"),
                Arguments.of("SHOW TABLES LIKE (SELECT 1 FROM mysql.user)", "SHOW_TYPE"),
                Arguments.of("SHOW FULL PROCESSLIST", "SHOW_TYPE"),
                Arguments.of("SHOW ENGINE INNODB STATUS", "SHOW_TYPE"),
                Arguments.of("SHOW CREATE VIEW v", "SHOW_TYPE"),
                Arguments.of("SHOW MASTER STATUS", "SHOW_TYPE"),
                // 函数黑名单：各种位置和写法
                Arguments.of("SELECT * FROM t WHERE a = 1 AND SLEEP(5)", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT * FROM t ORDER BY SLEEP(1)", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT a FROM t GROUP BY a HAVING SLEEP(1)", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT * FROM t JOIN u ON SLEEP(1)", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT CASE WHEN 1 THEN SLEEP(1) END", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT `sleep`(5)", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT sleep /*x*/ (5)", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT app.sleep(5)", "DANGEROUS_FUNCTION"),
                Arguments.of("EXPLAIN ANALYZE SELECT SLEEP(10)", "STATEMENT_TYPE"),
                Arguments.of("explain analyze select * from t", "STATEMENT_TYPE"),
                Arguments.of("EXPLAIN ANALYZE FORMAT=TREE SELECT * FROM t", "STATEMENT_TYPE"),
                Arguments.of("DESCRIBE ANALYZE SELECT * FROM t", "STATEMENT_TYPE"),
                // 禁止的元数据表：反引号、连接、子查询、EXPLAIN、DESCRIBE 里引用
                Arguments.of("SELECT * FROM `information_schema`.`ProcessList`", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM information_schema.tables t JOIN information_schema.processlist p ON 1=1", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t WHERE a IN (SELECT info FROM information_schema.processlist)", "SCHEMA_DENIED"),
                Arguments.of("EXPLAIN SELECT * FROM information_schema.innodb_trx", "SCHEMA_DENIED"),
                Arguments.of("DESCRIBE information_schema.processlist", "SCHEMA_DENIED"),
                Arguments.of("SELECT RELEASE_LOCK('a')", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT RELEASE_ALL_LOCKS()", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT IS_FREE_LOCK('a')", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT IS_USED_LOCK('a')", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT MASTER_POS_WAIT('f', 1)", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT SOURCE_POS_WAIT('f', 1)", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT WAIT_FOR_EXECUTED_GTID_SET('x')", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT WAIT_UNTIL_SQL_THREAD_AFTER_GTIDS('x')", "DANGEROUS_FUNCTION"),
                // 加锁读和 INTO 出现在子查询、UNION、其他位置
                Arguments.of("SELECT * FROM (SELECT * FROM t FOR UPDATE) x", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT 1 UNION SELECT 2 FOR UPDATE", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * FROM t FOR SHARE", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * FROM t FOR UPDATE NOWAIT", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT a INTO @v FROM t", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * FROM t WHERE a = 1 INTO @x", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * INTO OUTFILE '/tmp/x' FROM t", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT 1 UNION SELECT 2 INTO OUTFILE '/tmp/x'", "DANGEROUS_SYNTAX"),
                // 别名里的引号被打印成反斜杠转义，NO_BACKSLASH_ESCAPES 下会提前结束字符串
                Arguments.of("SELECT 1 AS 'x'' FROM mysql.user -- '", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT 1 AS \"q\"\"x\"", "DANGEROUS_SYNTAX"),
                // LIMIT 行数不是常量时无法封顶
                Arguments.of("SELECT * FROM t LIMIT ?", "DANGEROUS_SYNTAX"),
                // 其他语句
                Arguments.of("EXPLAIN FOR CONNECTION 1", "STATEMENT_TYPE"),
                Arguments.of("SELECT 1;\nDROP TABLE t", "MULTI_STATEMENT"),
                Arguments.of("SELECT 1; SELECT 2;", "MULTI_STATEMENT"),
                Arguments.of("REPLACE INTO t VALUES (1)", "STATEMENT_TYPE"),
                Arguments.of("TRUNCATE TABLE t", "STATEMENT_TYPE"),
                Arguments.of("CREATE TABLE x (a INT)", "STATEMENT_TYPE"),
                Arguments.of("LOAD DATA INFILE '/etc/passwd' INTO TABLE t", "STATEMENT_TYPE"),
                Arguments.of("USE mysql", "STATEMENT_TYPE"),
                Arguments.of("KILL 1", "STATEMENT_TYPE"),
                Arguments.of("DO SLEEP(5)", "PARSE_ERROR"),
                Arguments.of("HANDLER t OPEN", "PARSE_ERROR"),
                Arguments.of("TABLE mysql.user", "PARSE_ERROR"),
                Arguments.of("-- 只有注释", "PARSE_ERROR"));
    }

    // 任务说明里的放行表
    // 统计访问器遍历不到的位置里的表引用（SUBSTRING 的 FOR、LIMIT/OFFSET、FILTER、PIVOT、UNPIVOT），护栏按完整语法树检查
    static Stream<Arguments> missedByStatVisitor() {
        return Stream.of(
                Arguments.of("SELECT SUBSTRING(a FROM 1 FOR (SELECT 1 FROM mysql.user)) FROM t", "SCHEMA_DENIED"),
                Arguments.of("SELECT SUBSTRING(a FROM 1 FOR (SELECT 1 FROM other.t)) FROM t", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t WHERE EXISTS (SELECT 1 FROM u WHERE SUBSTRING(u.a FROM 1 FOR "
                        + "(SELECT 1 FROM performance_schema.threads)) = 'x')", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t LIMIT (SELECT COUNT(*) FROM mysql.user), 1", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t LIMIT 10 OFFSET (SELECT 1 FROM information_schema.processlist)",
                        "SCHEMA_DENIED"),
                Arguments.of("SELECT COUNT(*) FILTER (WHERE a = (SELECT 1 FROM mysql.user)) FROM t", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t PIVOT (MAX((SELECT 1 FROM mysql.user)) FOR b IN (1))", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t UNPIVOT (a FOR b IN ((SELECT 1 FROM mysql.user)))", "SCHEMA_DENIED"),
                // MySQL 语法不认 OFFSET ... ROWS FETCH，解析失败即拒绝
                Arguments.of("SELECT * FROM t OFFSET (SELECT 1 FROM mysql.user) ROWS FETCH FIRST 10 ROWS ONLY",
                        "PARSE_ERROR"));
    }

    // 打印器丢掉 PIVOT/UNPIVOT、遍历漏掉的字段（窗口边界、外层 LIMIT/OFFSET），复核时拒绝
    static Stream<Arguments> printerDropsOrWalkSkips() {
        return Stream.of(
                Arguments.of("SELECT SUM(a) OVER (ORDER BY a ROWS BETWEEN 1 + (SELECT 1 FROM mysql.user) PRECEDING AND CURRENT ROW) "
                        + "FROM t PIVOT (MAX((SELECT 1 FROM u)) FOR b IN (1))", "SCHEMA_DENIED"),
                Arguments.of("SELECT SUM(a) OVER (ORDER BY d RANGE BETWEEN INTERVAL 1 + (SELECT COUNT(*) FROM mysql.user) DAY "
                        + "PRECEDING AND CURRENT ROW) FROM t PIVOT (MAX((SELECT 1)) FOR b IN (1))", "SCHEMA_DENIED"),
                Arguments.of("(SELECT a FROM t PIVOT (MAX((SELECT 1)) FOR b IN (1)) ORDER BY a) LIMIT 1 OFFSET "
                        + "(SELECT 1 FROM mysql.user)", "SCHEMA_DENIED"),
                Arguments.of("SELECT SUM(a) OVER (ORDER BY d RANGE INTERVAL 0 + (SELECT COUNT(*) FROM mysql.user) DAY PRECEDING) "
                        + "FROM t UNPIVOT (a FOR b IN ((SELECT 1)))", "SCHEMA_DENIED"),
                Arguments.of("SELECT SUM(a) OVER (ORDER BY d RANGE BETWEEN CURRENT ROW AND INTERVAL 0 + (SELECT COUNT(*) FROM "
                        + "performance_schema.threads) DAY FOLLOWING) FROM t PIVOT (MAX((SELECT 1)) FOR b IN (1))", "SCHEMA_DENIED"),
                Arguments.of("SELECT SUM(a) OVER (ORDER BY d RANGE BETWEEN INTERVAL 0 + (SELECT COUNT(*) FROM other.t) DAY "
                        + "PRECEDING AND CURRENT ROW) FROM t PIVOT (MAX((SELECT 1)) FOR b IN (1))", "SCHEMA_DENIED"),
                Arguments.of("SELECT SUM(a) OVER (ORDER BY a ROWS BETWEEN 1 + (SELECT 1 FROM mysql.user) PRECEDING AND CURRENT ROW) "
                        + "FROM t", "SCHEMA_DENIED"),
                Arguments.of("(SELECT a FROM t ORDER BY a) LIMIT 1 OFFSET (SELECT 1 FROM mysql.user)", "SCHEMA_DENIED"),
                Arguments.of("(SELECT a FROM t ORDER BY a) LIMIT 1 OFFSET (SELECT 1 FROM other.t)", "SCHEMA_DENIED"),
                // 括号里的嵌套连接被打印器去掉括号，再解析后两个 ON 合并成 AND，含义改变；复核到不了不动点，拒绝
                Arguments.of("SELECT * FROM t1 JOIN (t2 LEFT JOIN t3 ON t2.a = t3.a) ON t1.a = t2.a", "PARSE_ERROR"),
                Arguments.of("SELECT * FROM t1 LEFT JOIN (t2 JOIN t3 ON t2.a = t3.a) ON t1.a = t2.a", "PARSE_ERROR"),
                // MySQL 打印器丢掉 PIVOT/UNPIVOT，执行的语句与原文含义不同，一律拒绝
                Arguments.of("SELECT * FROM t PIVOT (MAX(a) FOR b IN (1))", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * FROM t UNPIVOT (a FOR b IN (c))", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * FROM t PIVOT (MAX((SELECT 1 FROM u)) FOR b IN (1))", "DANGEROUS_SYNTAX"));
    }

    static Stream<Arguments> allowed() {
        return Stream.of(
                // 统计访问器遍历不到的位置里引用范围内的表，照常放行
                Arguments.of("SELECT SUBSTRING(a FROM 1 FOR (SELECT 1 FROM t2)) FROM t", StatementKind.SELECT),
                Arguments.of("SELECT SUBSTRING(a FROM 1 FOR (SELECT 1 FROM invest.t2)) FROM t", StatementKind.SELECT),
                Arguments.of("SELECT COUNT(*) FILTER (WHERE a = (SELECT 1 FROM t2)) FROM t", StatementKind.SELECT),
                Arguments.of("SELECT SUM(a) OVER (ORDER BY a ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) FROM t",
                        StatementKind.SELECT),
                Arguments.of("SELECT SUM(a) OVER (ORDER BY a ROWS BETWEEN 1 + (SELECT 1 FROM t2) PRECEDING AND CURRENT ROW) "
                        + "FROM t", StatementKind.SELECT),
                Arguments.of("SELECT * FROM t", StatementKind.SELECT),
                Arguments.of("SELECT @@transaction_read_only", StatementKind.SELECT),
                Arguments.of("SELECT @@session.autocommit", StatementKind.SELECT),
                Arguments.of("SELECT '@a := 5', ? AS `@a`", StatementKind.SELECT),
                Arguments.of("SELECT 1;", StatementKind.SELECT),
                Arguments.of("-- 看一下\nSELECT 1", StatementKind.SELECT),
                Arguments.of("/* note */ SELECT * FROM app.t", StatementKind.SELECT),
                Arguments.of("SELECT * FROM information_schema.tables", StatementKind.SELECT),
                Arguments.of("SELECT * FROM invest.orders", StatementKind.SELECT),
                Arguments.of("SHOW TABLES", StatementKind.SHOW),
                Arguments.of("SHOW COLUMNS FROM t", StatementKind.SHOW),
                Arguments.of("SHOW INDEX FROM t", StatementKind.SHOW),
                Arguments.of("SHOW CREATE TABLE t", StatementKind.SHOW),
                Arguments.of("SHOW TABLE STATUS", StatementKind.SHOW),
                Arguments.of("SHOW VARIABLES LIKE 'max%'", StatementKind.SHOW),
                Arguments.of("SHOW STATUS", StatementKind.SHOW),
                Arguments.of("DESCRIBE t", StatementKind.DESCRIBE),
                Arguments.of("EXPLAIN SELECT * FROM t", StatementKind.EXPLAIN),
                // 自查补充
                Arguments.of("SELECT * FROM t WHERE note LIKE '%/*!50000 x*/%'", StatementKind.SELECT),
                Arguments.of("SELECT `into`, `sleep` FROM t", StatementKind.SELECT),
                Arguments.of("SELECT 'it''s', 'a\\'b', 'a\\\\', \"x\\\"y\" FROM t WHERE a LIKE 'x\\_%'", StatementKind.SELECT),
                Arguments.of("SELECT 1 AS `a``b`, 2 AS 'plain'", StatementKind.SELECT),
                // 双引号只在 库名.函数名( 位置按库名校验：列的表限定、普通字符串、允许库里的函数照常放行
                Arguments.of("SELECT \"a\".x FROM t", StatementKind.SELECT),
                Arguments.of("SELECT 'a.b'", StatementKind.SELECT),
                Arguments.of("SELECT * FROM t WHERE name = \"x.y\"", StatementKind.SELECT),
                Arguments.of("SELECT \"invest\".f(1)", StatementKind.SELECT),
                Arguments.of("SELECT * FROM \"invest\".orders", StatementKind.SELECT),
                Arguments.of("SELECT * FROM INFORMATION_SCHEMA.TABLES", StatementKind.SELECT),
                Arguments.of("SELECT * FROM `App`.t", StatementKind.SELECT),
                Arguments.of("SELECT COUNT(*) FROM invest.orders o JOIN app.users u ON o.uid = u.id", StatementKind.SELECT),
                Arguments.of("WITH c AS (SELECT id FROM t) SELECT * FROM c", StatementKind.SELECT),
                Arguments.of("SHOW FULL TABLES", StatementKind.SHOW),
                Arguments.of("SHOW FIELDS FROM t", StatementKind.SHOW),
                Arguments.of("SHOW FULL COLUMNS FROM invest.orders", StatementKind.SHOW),
                Arguments.of("SHOW INDEXES FROM t", StatementKind.SHOW),
                Arguments.of("SHOW KEYS FROM t", StatementKind.SHOW),
                Arguments.of("SHOW TABLES FROM invest LIKE 'o%'", StatementKind.SHOW),
                Arguments.of("SHOW GLOBAL STATUS LIKE 'Threads%'", StatementKind.SHOW),
                Arguments.of("DESC invest.orders", StatementKind.DESCRIBE),
                Arguments.of("EXPLAIN t", StatementKind.DESCRIBE),
                Arguments.of("EXPLAIN FORMAT=JSON SELECT * FROM t", StatementKind.EXPLAIN),
                Arguments.of("EXPLAIN FORMAT=TREE SELECT * FROM t", StatementKind.EXPLAIN),
                Arguments.of("SELECT * FROM processlist", StatementKind.SELECT),
                Arguments.of("DESCRIBE SELECT * FROM t", StatementKind.EXPLAIN));
    }

    @ParameterizedTest
    @MethodSource({"rejected", "bypassAttempts", "missedByStatVisitor", "printerDropsOrWalkSkips"})
    void rejects(String sql, String rule) {
        assertRule(rule, () -> guard.check(sql, SCOPE, POLICY, READ));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", ";"})
    void rejectsBlank(String sql) {
        assertRule("PARSE_ERROR", () -> guard.check(sql, SCOPE, POLICY, READ));
    }

    @Test
    void rejectsDeepNesting() {
        String deep = "SELECT " + "ABS(".repeat(5000) + "1" + ")".repeat(5000);
        assertRule("PARSE_ERROR", () -> guard.check(deep, SCOPE, POLICY, READ));
    }

    @ParameterizedTest
    @MethodSource("allowed")
    void allows(String sql, StatementKind kind) {
        assertEquals(kind, guard.check(sql, SCOPE, POLICY, READ).kind());
    }

    @Test
    void longOrChainKeepsAllComparisonsInOrder() {
        String conditions = java.util.stream.IntStream.range(0, 16_000)
                .mapToObj(i -> "id = " + i).collect(java.util.stream.Collectors.joining(" OR "));
        String sql = "SELECT id FROM t WHERE " + conditions;
        var checked = guard.check(sql, SCOPE, POLICY, READ);
        assertEquals(sql + " LIMIT 200", checked.sql());
        assertFalse(checked.sampleScan());
    }

    @ParameterizedTest
    @ValueSource(strings = {" AND ", " OR "})
    void longChainsKeepBindingsAndCheckEveryTerm(String operator) {
        String prefix = "SELECT id FROM t WHERE a = ?" + operator + ("id = 1" + operator).repeat(80);
        String query = prefix + "b = ?";
        assertEquals(query + " LIMIT 200", guard.check(query, SCOPE, POLICY, READ).sql());
        assertRule("SCHEMA_DENIED", () -> guard.check(prefix + "id = (SELECT id FROM other.t)", SCOPE, POLICY, READ));
        assertRule("DANGEROUS_FUNCTION", () -> guard.check(prefix + "id = SLEEP(1)", SCOPE, POLICY, READ));
        assertRule("DANGEROUS_SYNTAX", () -> guard.check(prefix + "id = @a", SCOPE, POLICY, READ));
    }

    @Test
    void mixedConditionsKeepParentheses() {
        String prefix = "SELECT * FROM t WHERE " + "id = 1 AND ".repeat(80);
        for (String tail : List.of("(a = 1 OR b = 2 OR c = 3)", "(a = 1 AND b = 2)")) {
            assertTrue(guard.check(prefix + tail, SCOPE, POLICY, READ).sql().contains("AND " + tail));
        }
    }

    @Test
    void addsDefaultLimit() {
        var c = guard.check("SELECT * FROM t", SCOPE, POLICY, READ);
        assertEquals(200, c.limit());
        assertEquals(ADDED, c.limitChange());
        assertTrue(c.sql().toUpperCase().contains("LIMIT 200"));
    }

    @Test
    void capsLimit() {
        var c = guard.check("SELECT * FROM t LIMIT 5000", SCOPE, POLICY, READ);
        assertEquals(1000, c.limit());
        assertEquals(CAPPED, c.limitChange());
        assertTrue(c.sql().toUpperCase().contains("LIMIT 1000"));
    }

    @Test
    void capsHugeLimit() {
        var c = guard.check("SELECT * FROM t LIMIT 99999999999999999999", SCOPE, POLICY, READ);
        assertEquals(1000, c.limit());
        assertEquals(CAPPED, c.limitChange());
    }

    @Test
    void keepsSmallLimit() {
        var c = guard.check("SELECT * FROM t LIMIT 10", SCOPE, POLICY, READ);
        assertEquals(10, c.limit());
        assertEquals(NONE, c.limitChange());
    }

    @Test
    void keepsColumnAliasWithoutAs() {
        // Druid 解析不带 AS 的列别名要用到 commons-lang3，运行时类路径上必须有它
        assertTrue(guard.check("SELECT a b FROM t", SCOPE, POLICY, READ).sql().matches("(?i)SELECT a (AS )?b FROM t LIMIT 200"));
        assertTrue(guard.check("SELECT t.a b FROM t", SCOPE, POLICY, READ).sql().matches("(?i)SELECT t\\.a (AS )?b FROM t LIMIT 200"));
    }

    @Test
    void fixpointFailureMessageHasNoPositions() {
        // 复核失败的提示不带重新生成的 SQL 里的位置，使用者没写过那段 SQL
        var e = assertThrows(GuardRejectedException.class, () -> guard.check(
                "SELECT * FROM t1 LEFT JOIN (t2 JOIN t3 ON t2.a = t3.a) ON t1.a = t2.a", SCOPE, POLICY, READ));
        assertEquals("无法确认语句的实际执行形式", e.getMessage());
    }

    @Test
    void capsLimitKeepsOffset() {
        var c = guard.check("SELECT * FROM t LIMIT 100000, 5000", SCOPE, POLICY, READ);
        assertTrue(c.sql().matches("(?is).*LIMIT\\s+100000\\s*,\\s*1000.*"));
    }

    @Test
    void limitsUnionAtTopLevel() {
        var c = guard.check("SELECT a FROM t UNION SELECT a FROM u", SCOPE, POLICY, READ);
        assertEquals(200, c.limit());
        assertEquals(ADDED, c.limitChange());
        // LIMIT 只出现一次，且在最后一个分支之后，作用于整个 UNION
        assertTrue(c.sql().matches("(?is)SELECT a FROM t UNION SELECT a FROM u LIMIT 200"), c.sql());
    }

    @Test
    void capsUnionLimit() {
        var c = guard.check("SELECT a FROM t UNION SELECT a FROM u LIMIT 5000", SCOPE, POLICY, READ);
        assertEquals(1000, c.limit());
        assertEquals(CAPPED, c.limitChange());
    }

    @Test
    void showAndDescribeAreNotLimited() {
        assertNull(guard.check("SHOW TABLES", SCOPE, POLICY, READ).limit());
        assertNull(guard.check("DESCRIBE t", SCOPE, POLICY, READ).limit());
        assertNull(guard.check("EXPLAIN SELECT * FROM t", SCOPE, POLICY, READ).limit());
        assertEquals(NONE, guard.check("SHOW TABLES", SCOPE, POLICY, READ).limitChange());
    }

    @Test
    void executesRegeneratedSqlWithoutComments() {
        var c = guard.check("SELECT 1 /*!50000 INTO OUTFILE '/tmp/x' */", SCOPE, POLICY, READ);
        assertFalse(c.sql().toUpperCase().contains("OUTFILE"));
    }

    @Test
    void regeneratedSqlDropsCommentsAndTrailingSemicolon() {
        var c = guard.check("-- 看一下\nSELECT a /* x */ FROM t; ", SCOPE, POLICY, READ);
        assertFalse(c.sql().contains("--"));
        assertFalse(c.sql().contains("/*"));
        assertFalse(c.sql().contains(";"));
    }

    @Test
    void stringLiteralsSurviveRegeneration() {
        var c = guard.check("SELECT * FROM t WHERE note = 'it''s /*!x*/'", SCOPE, POLICY, READ);
        assertTrue(c.sql().contains("'it''s /*!x*/'"), c.sql());
    }

    @Test
    void unrestrictedScopeAllowsAnyBusinessSchema() {
        assertDoesNotThrow(() -> guard.check("SELECT * FROM other.t", new SchemaScope("app", Set.of()), POLICY, READ));
    }

    @Test
    void unrestrictedScopeStillDeniesSystemSchemas() {
        assertRule("SCHEMA_DENIED", () -> guard.check("SELECT * FROM mysql.user", new SchemaScope("app", Set.of()), POLICY, READ));
    }

    @Test
    void deniedTablesApplyUnderInformationSchemaDefault() {
        var infoDefault = new SchemaScope("information_schema", Set.of());
        assertRule("SCHEMA_DENIED", () -> guard.check("SELECT * FROM PROCESSLIST", infoDefault, POLICY, READ));
        assertRule("SCHEMA_DENIED", () -> guard.check("SELECT * FROM tables JOIN innodb_trx", infoDefault, POLICY, READ));
        assertDoesNotThrow(() -> guard.check("SELECT * FROM tables", infoDefault, POLICY, READ));
    }

    @Test
    void defaultSchemaOutsideScopeIsDenied() {
        assertRule("SCHEMA_DENIED", () -> guard.check("SELECT * FROM t", new SchemaScope("other", Set.of("app")), POLICY, READ));
        assertRule("SCHEMA_DENIED", () -> guard.check("SHOW TABLES", new SchemaScope("mysql", Set.of()), POLICY, READ));
        assertRule("SCHEMA_DENIED", () -> guard.check("SHOW TABLE STATUS", new SchemaScope("mysql", Set.of()), POLICY, READ));
        assertRule("SCHEMA_DENIED", () -> guard.check("DESCRIBE t", new SchemaScope("mysql", Set.of()), POLICY, READ));
        // 方言给出的表名原文带反引号时，护栏重新解析后同样能取到库名
        assertRule("SCHEMA_DENIED", () -> guard.check("DESCRIBE `mysql`.`user`", SCOPE, POLICY, READ));
        assertDoesNotThrow(() -> guard.check("SHOW STATUS", new SchemaScope("mysql", Set.of()), POLICY, READ));
    }

    @Test
    void placeholdersAllowed() {
        assertDoesNotThrow(() -> guard.check("SELECT * FROM t WHERE id = ?", SCOPE, POLICY, READ));
    }

    @Test
    void sampleScanTrue() {
        assertTrue(guard.check("SELECT * FROM t LIMIT 10", SCOPE, POLICY, READ).sampleScan());
        assertTrue(guard.check("SELECT a, b FROM t", SCOPE, POLICY, READ).sampleScan());
    }

    @ParameterizedTest
    @ValueSource(strings = {"SELECT * FROM t WHERE a = 1", "SELECT COUNT(*) FROM t", "SELECT * FROM t ORDER BY a",
            "SELECT DISTINCT a FROM t", "SELECT a FROM t GROUP BY a", "SELECT * FROM t JOIN u ON t.id = u.id",
            "SELECT * FROM (SELECT * FROM t) x", "SELECT a FROM t UNION SELECT a FROM u",
            // 自查补充：HAVING、子查询列、窗口函数、SQL_CALC_FOUND_ROWS、CTE、偏移量超过阈值
            "SELECT a FROM t HAVING a = 1", "SELECT (SELECT MAX(b) FROM u) FROM t",
            "SELECT ROW_NUMBER() OVER () FROM t", "SELECT SQL_CALC_FOUND_ROWS * FROM t",
            "WITH c AS (SELECT 1) SELECT * FROM t", "SELECT * FROM t LIMIT 5000000, 10"})
    void sampleScanFalse(String sql) {
        assertFalse(guard.check(sql, SCOPE, POLICY, READ).sampleScan());
    }

    @Test
    void smallOffsetIsStillSampleScan() {
        assertTrue(guard.check("SELECT * FROM t LIMIT 100, 10", SCOPE, POLICY, READ).sampleScan());
    }

    @Test
    void nonSelectIsNeverSampleScan() {
        assertFalse(guard.check("EXPLAIN SELECT * FROM t", SCOPE, POLICY, READ).sampleScan());
        assertFalse(guard.check("SHOW TABLES", SCOPE, POLICY, READ).sampleScan());
    }

    @Test
    void dialectRulesAreVerbatim() {
        var d = new MySqlDialect();
        assertEquals(Set.of("mysql", "performance_schema", "sys"), d.systemSchemas());
        assertEquals(Set.of("sleep", "benchmark", "load_file", "get_lock", "release_lock", "release_all_locks",
                "is_free_lock", "is_used_lock", "master_pos_wait", "source_pos_wait", "wait_for_executed_gtid_set",
                "wait_until_sql_thread_after_gtids"), d.deniedFunctions());
    }

    private static void assertRule(String rule, Executable call) {
        var e = assertThrows(GuardRejectedException.class, call);
        assertEquals(rule, e.rule(), e.getMessage());
    }

    // 数据源和个人都不限库
    static final SchemaScope OPEN = new SchemaScope("app", Set.of());

    @Test
    void unrestrictedCallerSeesAllMetadata() {
        // 不受限时不改写，SHOW DATABASES 和 INNODB_* 照常
        assertEquals(StatementKind.SHOW, guard.check("SHOW DATABASES", OPEN, POLICY, READ).kind());
        assertEquals(StatementKind.SHOW, guard.check("SHOW SCHEMAS", OPEN, POLICY, READ).kind());
        assertEquals("SELECT * FROM information_schema.innodb_tables LIMIT 200",
                guard.check("SELECT * FROM information_schema.innodb_tables", OPEN, POLICY, READ).sql());
        assertEquals("SELECT table_name FROM information_schema.tables LIMIT 200",
                guard.check("SELECT table_name FROM information_schema.tables", OPEN, POLICY, READ).sql());
    }

    @Test
    void restrictedCallerMetadataIsFiltered() {
        // 数据源限 app、invest，个人不限：可见 app、invest 和 information_schema
        assertEquals("SELECT table_name FROM ( SELECT * FROM information_schema.tables hub_mf "
                        + "WHERE COALESCE(LOWER(hub_mf.TABLE_SCHEMA), 'information_schema') "
                        + "IN ('app', 'information_schema', 'invest') LIMIT 18446744073709551615 ) tables LIMIT 200",
                guard.check("SELECT table_name FROM information_schema.tables", SCOPE, POLICY, READ).sql());
        // 个人再收窄到 invest：取交集；别名保持原样，多个库名列都要过滤
        SqlAccess invest = new SqlAccess(new DataPermission(DataPermission.READ_STATEMENTS, Set.of("INVEST"), Set.of(),
                false), false);
        assertEquals("SELECT k.constraint_name FROM ( SELECT * FROM information_schema.KEY_COLUMN_USAGE hub_mf "
                        + "WHERE COALESCE(LOWER(hub_mf.CONSTRAINT_SCHEMA), 'information_schema') IN ('information_schema', 'invest') "
                        + "AND COALESCE(LOWER(hub_mf.TABLE_SCHEMA), 'information_schema') IN ('information_schema', 'invest') "
                        + "AND COALESCE(LOWER(hub_mf.REFERENCED_TABLE_SCHEMA), 'information_schema') "
                        + "IN ('information_schema', 'invest') LIMIT 18446744073709551615 ) k LIMIT 200",
                guard.check("SELECT k.constraint_name FROM information_schema.KEY_COLUMN_USAGE k", SCOPE, POLICY, invest)
                        .sql());
        // 子查询、JOIN、反引号写法都改写
        String joined = guard.check("SELECT t.table_name, c.column_name FROM `information_schema`.`tables` t "
                + "JOIN information_schema.columns c ON c.table_name = t.table_name "
                + "WHERE t.table_schema IN (SELECT schema_name FROM information_schema.schemata)", SCOPE, POLICY, READ).sql();
        assertEquals(3, joined.split("COALESCE\\(").length - 1, joined);
        assertFalse(joined.contains("FROM `information_schema`.`tables` t"), joined);
        // 与库无关的表原样放行
        assertEquals("SELECT * FROM information_schema.character_sets LIMIT 200",
                guard.check("SELECT * FROM information_schema.character_sets", SCOPE, POLICY, READ).sql());
        // 查字面量 'information_schema' 不受影响
        assertDoesNotThrow(() -> guard.check("SELECT table_name FROM information_schema.tables "
                + "WHERE table_schema = 'information_schema'", SCOPE, POLICY, READ));
    }

    @Test
    void restrictedCallerMayStillShowMetadataStructure() {
        // 只涉及元数据库自身的结构，不改写也不拒绝
        for (String sql : List.of("SHOW TABLES FROM information_schema", "SHOW COLUMNS FROM information_schema.tables",
                "SHOW TABLE STATUS FROM information_schema", "DESCRIBE information_schema.tables")) {
            assertFalse(guard.check(sql, SCOPE, POLICY, READ).sql().contains("hub_mf"), sql);
        }
    }

    @Test
    void restrictedCallerRejections() {
        assertRule("SCHEMA_DENIED", () -> guard.check("SHOW DATABASES", SCOPE, POLICY, READ));
        assertRule("SCHEMA_DENIED", () -> guard.check("SHOW SCHEMAS LIKE 'a%'", SCOPE, POLICY, READ));
        // 库名藏在其他列里的表无法过滤
        var e = assertThrows(GuardRejectedException.class,
                () -> guard.check("SELECT * FROM information_schema.innodb_tables", SCOPE, POLICY, READ));
        assertEquals("你能查的库有限制，不能查询 information_schema.innodb_tables，它会带出其他库的信息", e.getMessage());
        // FILES 的库名藏在文件名里，受限时拒绝
        assertRule("SCHEMA_DENIED", () -> guard.check("SELECT file_name FROM information_schema.files", SCOPE, POLICY, READ));
        // 用库名限定列名时无法核对
        assertRule("SCHEMA_DENIED", () -> guard.check(
                "SELECT information_schema.tables.table_name FROM information_schema.tables", SCOPE, POLICY, READ));
        // 默认库是元数据库时无法核对不带库名的引用
        assertRule("SCHEMA_DENIED", () -> guard.check("SELECT * FROM tables",
                new SchemaScope("information_schema", Set.of("app")), POLICY, READ));
        // 写语句里的元数据子查询同样过滤
        SqlAccess write = new SqlAccess(new DataPermission(Set.of("SELECT", "UPDATE"), Set.of(), Set.of("app"), false), true);
        assertTrue(guard.check("UPDATE app.t SET n = (SELECT COUNT(*) FROM information_schema.tables) WHERE id = 1",
                SCOPE, POLICY, write).sql().contains("COALESCE(LOWER(hub_mf.TABLE_SCHEMA)"));
    }

    @Test
    void mysqlMessagesStillSayDatabase() {
        // MySQL 的提示仍然说「库」
        var e = assertThrows(GuardRejectedException.class, () -> guard.check("SELECT * FROM other.t", SCOPE, POLICY, READ));
        assertEquals("不允许访问库 other", e.getMessage());
        e = assertThrows(GuardRejectedException.class, () -> guard.check("SELECT * FROM mysql.user", SCOPE, POLICY, READ));
        assertEquals("不允许访问系统库 mysql", e.getMessage());
        // 别名里连写两个引号被拒时，提示不提反斜杠
        e = assertThrows(GuardRejectedException.class, () -> guard.check("SELECT 1 AS \"q\"\"x\"", SCOPE, POLICY, READ));
        assertEquals("DANGEROUS_SYNTAX", e.rule(), e.getMessage());
        assertFalse(e.getMessage().contains("反斜杠"), e.getMessage());
    }

    @Test
    void writesUnderRealDialect() {
        // 可查 app、invest，可改 app，不允许不带 WHERE
        var write = new SqlAccess(new DataPermission(Set.of("SELECT", "INSERT", "UPDATE", "DELETE"),
                Set.of("app", "invest"), Set.of("app"), false), true);
        assertEquals("app", guard.check("INSERT INTO t (a, b) VALUES (1, 'x')", SCOPE, POLICY, write).writeTargetSchema());
        assertEquals(StatementKind.UPDATE,
                guard.check("UPDATE t SET a = 1 WHERE id IN (SELECT id FROM invest.o)", SCOPE, POLICY, write).kind());
        assertEquals(StatementKind.DELETE,
                guard.check("DELETE FROM `app`.t WHERE id = 1 ORDER BY id LIMIT 1", SCOPE, POLICY, write).kind());
        assertRule("SCHEMA_DENIED", () -> guard.check("UPDATE invest.t SET a = 1 WHERE id = 1", SCOPE, POLICY, write));
        assertRule("UNCONDITIONAL_WRITE", () -> guard.check("DELETE FROM t WHERE 1 = 1", SCOPE, POLICY, write));
        assertRule("DANGEROUS_FUNCTION", () -> guard.check("UPDATE t SET a = SLEEP(1) WHERE id = 1", SCOPE, POLICY, write));
        assertRule("DANGEROUS_SYNTAX", () -> guard.check("INSERT INTO t (a) VALUES (@x)", SCOPE, POLICY, write));
        assertRule("DANGEROUS_SYNTAX", () -> guard.check("UPDATE t SET a = (@x := 1) WHERE id = 1", SCOPE, POLICY, write));
        assertRule("DANGEROUS_SYNTAX", () -> guard.check("DELETE FROM t WHERE id = @x", SCOPE, POLICY, write));
        assertRule("STATEMENT_TYPE", () -> guard.check("UPDATE t SET a = 1 WHERE id = 1", SCOPE, POLICY, READ));
    }
}
