package com.mcphub.dm;

import static com.mcphub.jdbc.LimitChange.ADDED;
import static com.mcphub.jdbc.LimitChange.CAPPED;
import static com.mcphub.jdbc.LimitChange.NONE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.alibaba.druid.sql.ast.SQLObject;
import com.alibaba.druid.sql.ast.expr.SQLQueryExpr;
import com.alibaba.druid.sql.visitor.SQLASTVisitor;
import com.alibaba.druid.sql.visitor.SQLASTVisitorAdapter;
import com.mcphub.core.DataPermission;
import com.mcphub.core.Env;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.jdbc.LimitChange;
import com.mcphub.jdbc.SchemaScope;
import com.mcphub.jdbc.SqlAccess;
import com.mcphub.jdbc.SqlGuard;
import com.mcphub.jdbc.StatementKind;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class DmSqlGuardTest {

    // 默认护栏：默认 200 行，上限 1000 行
    static final GuardPolicy POLICY = GuardPolicy.resolve(
            new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024, List.of(), 8L * 1024 * 1024, null),
            GuardOverrides.none(), Env.PROD, "sql");

    // 默认模式 app，只允许访问 app 和 rpt
    static final SchemaScope SCOPE = new SchemaScope("app", Set.of("app", "rpt"));

    // 只读工具、只读权限，与接入按人权限之前的行为一致
    static final SqlAccess READ = new SqlAccess(DataPermission.readOnly(), false);

    final SqlGuard guard = new SqlGuard(new DmDialect());

    @Test
    void longWhereStillChecksQualifiedExpressions() {
        String prefix = "SELECT * FROM t WHERE " + "id = ? OR ".repeat(80);
        String sql = prefix + "id = 42";
        assertEquals(sql + " LIMIT 200", guard.check(sql, SCOPE, POLICY, READ).sql());
        var e = assertThrows(GuardRejectedException.class,
                () -> guard.check(prefix + "id = OTHER.F", SCOPE, POLICY, READ));
        assertEquals("SCHEMA_DENIED", e.rule());
    }

    // 任务说明里的恶意输入表
    static Stream<Arguments> rejected() {
        return Stream.of(
                Arguments.of("UPDATE t SET a=1", "STATEMENT_TYPE"),
                Arguments.of("DELETE FROM t", "STATEMENT_TYPE"),
                Arguments.of("INSERT INTO t VALUES (1)", "STATEMENT_TYPE"),
                Arguments.of("MERGE INTO t USING s ON (1=1) WHEN MATCHED THEN UPDATE SET a=1", "STATEMENT_TYPE"),
                Arguments.of("TRUNCATE TABLE t", "STATEMENT_TYPE"),
                Arguments.of("DROP TABLE t", "STATEMENT_TYPE"),
                Arguments.of("SELECT 1 FROM DUAL; DELETE FROM t", "MULTI_STATEMENT"),
                Arguments.of("CALL SP_SET_PARA_VALUE(1, 'X', 1)", "STATEMENT_TYPE"),
                Arguments.of("SELECT * FROM SYS.SYSOBJECTS", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM sys.sysobjects", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM \"SYS\".\"SYSOBJECTS\"", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM SYSDBA.T", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM V$SESSIONS", "SCHEMA_DENIED"),
                Arguments.of("select sql_text from v$sessions", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM DBA_USERS", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM OTHER.T", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM APP.T JOIN OTHER.U ON 1=1", "SCHEMA_DENIED"),
                Arguments.of("SELECT SLEEP(5) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT DBMS_LOCK.SLEEP(5) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT SF_GET_SYSTEM_PATH() FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT * FROM t FOR UPDATE", "DANGEROUS_SYNTAX"),
                Arguments.of("EXPLAIN DELETE FROM t", "STATEMENT_TYPE"));
    }

    // 自查补充：大小写、引号、注释、子查询、CTE、包调用嵌套等绕过写法
    static Stream<Arguments> rejectedBypasses() {
        return Stream.of(
                // 模式名的大小写和引号
                Arguments.of("SELECT * FROM Sys.SysObjects", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM \"Sys\".t", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM \"sys\".\"t\"", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM \" SYS\".T", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM `SYS`.`SYSOBJECTS`", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM SYSSSO.T", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM sysauditor.t", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM CTISYS.T", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM SYSJOB.T", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM SYSSTAT.T", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM \"OTHER\".t", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM SYS.DUAL", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM a.b.c", "SCHEMA_DENIED"),
                // 动态视图：引号、大小写、带模式名、同类视图
                Arguments.of("SELECT * FROM \"V$SESSIONS\"", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM \"v$sessions\"", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM V$Sessions", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM SYS.V$SESSIONS", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM SYS.V_$SESSIONS", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM \"APP\".V$SESSIONS", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM rpt.V$SQL_HISTORY", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM GV$SESSIONS", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM V_$SESSIONS", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM GV_$SESSION", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM X$KCCLE", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM \"DBA_USERS\"", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM app.dba_users", "SCHEMA_DENIED"),
                // SYS 下的系统字典表有公共同义词，不写模式名也能查到
                Arguments.of("SELECT * FROM SYSOBJECTS", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM \"SYSUSERS\"", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM SYSTEXTS", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM SYSUSERINI$", "SCHEMA_DENIED"),
                // 注释、CTE、子查询、连接、DUAL
                Arguments.of("SELECT * FROM /* x */ V$SESSIONS", "SCHEMA_DENIED"),
                Arguments.of("SELECT/**/*/**/FROM/**/V$SESSIONS", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM V$SESSIONS -- comment", "SCHEMA_DENIED"),
                Arguments.of("WITH x AS (SELECT * FROM V$SESSIONS) SELECT * FROM x", "SCHEMA_DENIED"),
                Arguments.of("WITH x AS (SELECT * FROM SYS.SYSOBJECTS) SELECT * FROM x", "SCHEMA_DENIED"),
                Arguments.of("SELECT (SELECT SQL_TEXT FROM V$SESSIONS WHERE ROWNUM = 1) FROM DUAL", "SCHEMA_DENIED"),
                Arguments.of("SELECT (SELECT NAME FROM SYS.SYSOBJECTS WHERE ROWNUM = 1) FROM DUAL", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t WHERE EXISTS (SELECT 1 FROM DBA_USERS)", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t UNION ALL SELECT * FROM V$SESSIONS", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t, LATERAL (SELECT * FROM V$SESSIONS) x", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM DUAL, V$SESSIONS", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM DUAL JOIN V$SESSIONS ON 1=1", "SCHEMA_DENIED"),
                Arguments.of("SELECT ROW_NUMBER() OVER (ORDER BY (SELECT 1 FROM V$SESSIONS)) FROM t", "SCHEMA_DENIED"),
                Arguments.of("SELECT MULTISET(SELECT * FROM SYS.SYSOBJECTS) FROM DUAL", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM TABLE(SELECT 1 FROM v$sessions)", "SCHEMA_DENIED"),
                Arguments.of("EXPLAIN SELECT * FROM V$SESSIONS", "SCHEMA_DENIED"),
                Arguments.of("EXPLAIN SELECT * FROM SYS.SYSOBJECTS", "SCHEMA_DENIED"),
                // 带模式名的函数受模式范围约束
                Arguments.of("SELECT other.f(1) FROM DUAL", "SCHEMA_DENIED"),
                Arguments.of("SELECT sys.f(1) FROM DUAL", "SCHEMA_DENIED"),
                // 不带括号的限定引用：前缀不是当前可见的表或别名时按模式名校验（无参函数可以不写括号调用）
                Arguments.of("SELECT OTHER.F FROM DUAL", "SCHEMA_DENIED"),
                Arguments.of("SELECT OTHER.PKG.F FROM DUAL", "SCHEMA_DENIED"),
                Arguments.of("SELECT SYS.X FROM DUAL", "SCHEMA_DENIED"),
                Arguments.of("SELECT \"OTHER\".\"F\" FROM DUAL", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t WHERE a = OTHER.F", "SCHEMA_DENIED"),
                Arguments.of("SELECT a FROM t ORDER BY OTHER.F", "SCHEMA_DENIED"),
                Arguments.of("SELECT (SELECT OTHER.F FROM DUAL) FROM t", "SCHEMA_DENIED"),
                // 已接受的代价：前缀不是可见的表时 seq.CURRVAL 的 seq 按模式名校验
                Arguments.of("SELECT seq.CURRVAL FROM DUAL", "SCHEMA_DENIED"),
                // 别名只在自己的查询块（及其中的关联子查询）里可见
                Arguments.of("SELECT OTHER.F FROM DUAL UNION SELECT 1 FROM t OTHER", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t OTHER, (SELECT OTHER.F FROM DUAL) d", "SCHEMA_DENIED"),
                Arguments.of("SELECT (SELECT 1 FROM t OTHER) FROM DUAL WHERE OTHER.F = 1", "SCHEMA_DENIED"),
                // 表有别名后表名本身不可见
                Arguments.of("SELECT OTHER.F FROM app.OTHER x", "SCHEMA_DENIED"),
                // 同名 CTE 遮不住系统视图：WITH 里只能看到前面定义的 CTE，CTE 也不能用系统视图的名字
                Arguments.of("WITH a AS (SELECT sql_text FROM v$sessions), v$sessions AS (SELECT 1 c FROM DUAL) "
                        + "SELECT * FROM a", "SCHEMA_DENIED"),
                Arguments.of("WITH a AS (SELECT * FROM dba_users), dba_users AS (SELECT 1 c FROM DUAL) "
                        + "SELECT * FROM a", "SCHEMA_DENIED"),
                Arguments.of("WITH a AS (SELECT * FROM sysobjects), sysobjects AS (SELECT 1 c FROM DUAL) "
                        + "SELECT * FROM a", "SCHEMA_DENIED"),
                Arguments.of("WITH a AS (SELECT 1 c FROM DUAL WHERE 'x' IN (SELECT sql_text FROM v$sessions)), "
                        + "v$sessions AS (SELECT 1 c FROM DUAL) SELECT * FROM a", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t WHERE a IN (WITH x AS (SELECT sql_text FROM v$sessions), "
                        + "v$sessions AS (SELECT 1 c FROM DUAL) SELECT * FROM x)", "SCHEMA_DENIED"),
                Arguments.of("WITH v$sessions AS (SELECT * FROM v$sessions) SELECT * FROM v$sessions", "SCHEMA_DENIED"),
                Arguments.of("WITH v$sessions AS (SELECT 1 a FROM DUAL) SELECT * FROM v$sessions", "SCHEMA_DENIED"),
                Arguments.of("WITH \"DBA_X\" AS (SELECT 1 a FROM DUAL) SELECT * FROM DUAL", "SCHEMA_DENIED"),
                // 达梦带引号的名字区分大小写，不带引号的折成大写：别名写法不同就不是同一个名字
                Arguments.of("SELECT other.f FROM app.t \"other\"", "SCHEMA_DENIED"),
                Arguments.of("SELECT sys.f FROM t \"sys\"", "SCHEMA_DENIED"),
                Arguments.of("SELECT other.f FROM (SELECT 1 a FROM DUAL) \"other\"", "SCHEMA_DENIED"),
                Arguments.of("WITH \"other\" AS (SELECT 1 a FROM DUAL) SELECT other.f FROM \"other\"", "SCHEMA_DENIED"),
                Arguments.of("SELECT \"o\".id FROM t o", "SCHEMA_DENIED"),
                // 达梦只把 ASCII 字母折成大写：ſ、ı 等不会变成 S、I，与带引号的大写别名不是同一个名字
                Arguments.of("SELECT \u017fys.f FROM t \"SYS\"", "SCHEMA_DENIED"),
                Arguments.of("SELECT o\u017fher.f FROM t \"OSHER\"", "SCHEMA_DENIED"),
                Arguments.of("SELECT \u0131d.f FROM t \"ID\"", "SCHEMA_DENIED"),
                // 统计访问器遍历不到的位置里的表引用，护栏按完整语法树检查
                Arguments.of("SELECT SUBSTRING(a FROM 1 FOR (SELECT LENGTH(sql_text) FROM sys.sysobjects WHERE ROWNUM=1)) "
                        + "FROM t", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t WHERE EXISTS (SELECT 1 FROM u WHERE SUBSTRING(u.a FROM 1 FOR "
                        + "(SELECT 1 FROM SYS.SYSUSERS)) = 'x')", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t LIMIT (SELECT COUNT(*) FROM sys.sysobjects), 1", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t LIMIT 10 OFFSET (SELECT 1 FROM v$sessions)", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t OFFSET (SELECT 1 FROM v$sessions) ROWS FETCH FIRST 10 ROWS ONLY", "SCHEMA_DENIED"),
                Arguments.of("SELECT COUNT(*) FILTER (WHERE a = (SELECT 1 FROM v$sessions)) FROM t", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t PIVOT (MAX((SELECT 1 FROM v$sessions)) FOR b IN (1))", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t UNPIVOT (a FOR b IN ((SELECT 1 FROM v$sessions)))", "SCHEMA_DENIED"),
                Arguments.of("SELECT SUBSTRING(a FROM 1 FOR (SELECT 1 FROM other.t)) FROM t", "SCHEMA_DENIED"),
                // 括号里的嵌套连接重新生成后含义会变，复核到不了不动点，拒绝
                Arguments.of("SELECT * FROM t1 JOIN (t2 JOIN t3 ON t2.a = t3.a) ON t1.a = t2.a", "PARSE_ERROR"),
                // 窗口边界、外层 LIMIT/OFFSET 里的表和限定引用
                Arguments.of("SELECT SUM(a) OVER (ORDER BY a ROWS BETWEEN 1 + (SELECT 1 FROM other.t) PRECEDING AND CURRENT ROW) "
                        + "FROM t", "SCHEMA_DENIED"),
                Arguments.of("SELECT SUM(a) OVER (ORDER BY a ROWS BETWEEN 1 + (SELECT 1 FROM sys.sysobjects) PRECEDING AND "
                        + "CURRENT ROW) FROM t", "SCHEMA_DENIED"),
                Arguments.of("SELECT SUM(a) OVER (ORDER BY a ROWS BETWEEN CURRENT ROW AND 1 + (SELECT 1 FROM v$sessions) "
                        + "FOLLOWING) FROM t", "SCHEMA_DENIED"),
                Arguments.of("SELECT SUM(a) OVER (ORDER BY a ROWS BETWEEN OTHER.F PRECEDING AND CURRENT ROW) FROM t",
                        "SCHEMA_DENIED"),
                Arguments.of("SELECT SUM(a) OVER (ORDER BY a ROWS BETWEEN CURRENT ROW AND OTHER.F FOLLOWING) FROM t",
                        "SCHEMA_DENIED"),
                Arguments.of("(SELECT a FROM t ORDER BY a) LIMIT 1 OFFSET (SELECT 1 FROM other.t)", "SCHEMA_DENIED"),
                Arguments.of("(SELECT a FROM t ORDER BY a) LIMIT 1 OFFSET (SELECT 1 FROM v$sessions)", "SCHEMA_DENIED"),
                Arguments.of("(SELECT a FROM t ORDER BY a) LIMIT 1 OFFSET OTHER.F", "SCHEMA_DENIED"),
                // JOIN 的 ON 只能看到它左边的表
                Arguments.of("SELECT * FROM t JOIN u ON other.f = 1 JOIN v other ON 1=1", "SCHEMA_DENIED"),
                Arguments.of("SELECT * FROM t a JOIN u b ON b.x = c.y JOIN v c ON 1=1", "SCHEMA_DENIED"),
                // 包调用：嵌套在表达式里、引号、大小写、带模式名、空白和注释
                Arguments.of("SELECT NVL(DBMS_LOCK.SLEEP(5), 1) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT ABS((SELECT DBMS_LOCK.SLEEP(5) FROM DUAL)) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT CASE WHEN 1=1 THEN DBMS_LOCK.SLEEP(5) END FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT * FROM DUAL WHERE DBMS_LOCK.SLEEP(1) IS NULL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT f(DBMS_LOCK.SLEEP(1)) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT \"DBMS_LOCK\".\"SLEEP\"(5) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT Dbms_Lock.Sleep(5) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT SYS.DBMS_LOCK.SLEEP(5) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT \"SYS\".\"DBMS_LOCK\".\"SLEEP\"(5) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT DBMS_LOCK . SLEEP (5) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT DBMS_LOCK/**/.SLEEP(5) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT DBMS_RANDOM.VALUE() FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT * FROM TABLE(DBMS_XPLAN.DISPLAY())", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT \"SLEEP\"(5) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT * FROM t WHERE a = 1 AND SlEeP (1) = 0", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT {fn sleep(1)} FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT SYS.SLEEP(5) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT APP.SLEEP(5) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT \"SF_GET_SYSTEM_PATH\"() FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT * FROM TABLE(SF_X())", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT SP_SET_PARA_VALUE(1, 'X', 1) FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT FILE_EXISTS('/etc/passwd') FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT UTL_FILE.FOPEN('D', 'x', 'r') FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT UTL_HTTP.REQUEST('http://x') FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT BFILENAME('D', 'x') FROM DUAL", "DANGEROUS_FUNCTION"),
                // 加锁读、SELECT INTO、非常量行数
                Arguments.of("SELECT * FROM t FOR UPDATE NOWAIT", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * INTO x FROM t", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * FROM t LIMIT ?", "DANGEROUS_SYNTAX"),
                // 取序列下一个值会推进序列，等同写入：各种写法和位置都拒绝
                Arguments.of("SELECT seq.NEXTVAL FROM DUAL", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT app.seq.NEXTVAL FROM DUAL", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT \"SEQ\".\"NEXTVAL\" FROM DUAL", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT \"APP\".\"SEQ\".\"NEXTVAL\" FROM DUAL", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT Seq.NextVal FROM DUAL", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * FROM t WHERE id = seq.nextval", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * FROM t WHERE id IN (SELECT seq.NEXTVAL FROM DUAL)", "DANGEROUS_SYNTAX"),
                Arguments.of("WITH x AS (SELECT seq.NEXTVAL AS n FROM DUAL) SELECT * FROM x", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT * FROM t ORDER BY seq.NEXTVAL", "DANGEROUS_SYNTAX"),
                Arguments.of("SELECT seq/**/.NEXTVAL FROM DUAL", "DANGEROUS_SYNTAX"),
                // 无参函数可以不写括号调用：带系统包前缀的引用、SF_/SP_ 开头的名字都拒绝
                Arguments.of("SELECT DBMS_RANDOM.VALUE FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT \"DBMS_RANDOM\".\"VALUE\" FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT Dbms_Random.Value FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT SYS.DBMS_RANDOM.VALUE FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT utl_x.y FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT * FROM t WHERE a = DBMS_RANDOM.VALUE", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT SF_GET_SYSTEM_PATH FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT \"SF_GET_SYSTEM_PATH\" FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT sp_x FROM DUAL", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT * FROM t WHERE a = (SELECT sf_x FROM DUAL)", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT SYS.SF_GET_SYSTEM_PATH FROM DUAL", "DANGEROUS_FUNCTION"),
                // 已接受的代价：名字以 sp_、sf_ 开头的业务字段同样被拒绝
                Arguments.of("SELECT sp_id, sf_code FROM t", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT x.sf_code FROM t x", "DANGEROUS_FUNCTION"),
                // 表别名、列别名与系统函数同名时，表达式里的同名引用仍按函数调用拒绝
                Arguments.of("SELECT sf_get_system_path FROM t sf_get_system_path", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT sp_x FROM t AS sp_x", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT sf_x AS sf_x FROM t", "DANGEROUS_FUNCTION"),
                Arguments.of("SELECT * FROM sp_order WHERE sp_order = 1", "DANGEROUS_FUNCTION"),
                // 写入和会话类语句
                Arguments.of("CREATE TABLE x AS SELECT * FROM t", "STATEMENT_TYPE"),
                Arguments.of("COMMIT", "STATEMENT_TYPE"),
                Arguments.of("DESCRIBE t", "STATEMENT_TYPE"));
    }

    // 通用语法不认得的写法（Oracle 式层次查询、闪回、数据库链接、匿名块、TOP 等），解析失败即拒绝
    static Stream<String> rejectedAsParseError() {
        return Stream.of(
                "SELECT * FROM t@dblink",
                "SELECT * FROM V$SESSIONS@dblink",
                "SELECT * FROM t AS OF TIMESTAMP SYSDATE - 1",
                "SELECT LEVEL FROM DUAL CONNECT BY LEVEL <= 100000000",
                "SELECT CURSOR(SELECT * FROM V$SESSIONS) FROM DUAL",
                "SELECT * FROM XMLTABLE('/a' PASSING (SELECT 1 FROM V$SESSIONS))",
                "SELECT * FROM t PARTITION (SELECT 1 FROM V$SESSIONS)",
                "SELECT * FROM t FOR SHARE",
                "SELECT TOP 100000 * FROM t",
                "SELECT * FROM t FETCH FIRST 50 PERCENT ROWS ONLY",
                "DECLARE x INT; BEGIN NULL; END;",
                "EXEC SP_X()",
                "LOCK TABLE t IN EXCLUSIVE MODE",
                "ALTER SESSION SET CURRENT_SCHEMA = SYS",
                "SET SCHEMA SYS",
                "GRANT DBA TO u",
                "SELECT * FROM [SYS].[SYSOBJECTS]");
    }

    // 解析器认不认得这些写法取决于语法，只要求以这两种规则之一拒绝
    static Stream<String> rejectedAsTypeOrParse() {
        return Stream.of("BEGIN DELETE FROM t; END;", "SHOW TABLES");
    }

    // 应当放行的语句和对应的类型
    static Stream<Arguments> allowed() {
        return Stream.of(
                Arguments.of("SELECT * FROM t", StatementKind.SELECT),
                Arguments.of("SELECT 1 FROM DUAL", StatementKind.SELECT),
                Arguments.of("SELECT * FROM t;", StatementKind.SELECT),
                Arguments.of("SELECT * FROM APP.T", StatementKind.SELECT),
                Arguments.of("SELECT * FROM rpt.t", StatementKind.SELECT),
                Arguments.of("SELECT * FROM ALL_TABLES", StatementKind.SELECT),
                Arguments.of("SELECT * FROM ALL_TAB_COLUMNS", StatementKind.SELECT),
                Arguments.of("EXPLAIN SELECT * FROM t", StatementKind.EXPLAIN),
                // 自查补充：业务表名、字段名与黑名单前缀相近但不是系统对象
                Arguments.of("SELECT * FROM sys_user", StatementKind.SELECT),
                Arguments.of("SELECT * FROM file_info", StatementKind.SELECT),
                Arguments.of("SELECT file_name FROM t", StatementKind.SELECT),
                Arguments.of("SELECT t.name FROM t", StatementKind.SELECT),
                Arguments.of("SELECT a.id FROM t a", StatementKind.SELECT),
                Arguments.of("SELECT app.seq.CURRVAL FROM DUAL", StatementKind.SELECT),
                // 限定引用的前缀是可见的表、别名、CTE，或者是允许的模式
                Arguments.of("SELECT app.F FROM DUAL", StatementKind.SELECT),
                Arguments.of("SELECT rpt.pkg.F FROM DUAL", StatementKind.SELECT),
                Arguments.of("SELECT t.id FROM t", StatementKind.SELECT),
                Arguments.of("SELECT \"T\".id FROM t", StatementKind.SELECT),
                Arguments.of("SELECT u.id FROM app.users u", StatementKind.SELECT),
                Arguments.of("SELECT app.t.id FROM app.t", StatementKind.SELECT),
                Arguments.of("SELECT * FROM t JOIN u ON t.id = u.tid", StatementKind.SELECT),
                Arguments.of("SELECT SUBSTRING(a FROM 1 FOR (SELECT 1 FROM t2)) FROM t", StatementKind.SELECT),
                Arguments.of("SELECT SUBSTRING(a FROM 1 FOR (SELECT 1 FROM rpt.t2)) FROM t", StatementKind.SELECT),
                Arguments.of("SELECT COUNT(*) FILTER (WHERE a = (SELECT 1 FROM t2)) FROM t", StatementKind.SELECT),
                Arguments.of("SELECT * FROM t PIVOT (MAX(a) FOR b IN (1))", StatementKind.SELECT),
                Arguments.of("SELECT SUM(a) OVER (ORDER BY a ROWS BETWEEN 1 PRECEDING AND CURRENT ROW) FROM t",
                        StatementKind.SELECT),
                Arguments.of("SELECT SUM(a) OVER (ORDER BY a ROWS BETWEEN 1 + (SELECT 1 FROM t2) PRECEDING AND CURRENT ROW) "
                        + "FROM t", StatementKind.SELECT),
                Arguments.of("(SELECT a FROM t ORDER BY a) LIMIT 1 OFFSET 2", StatementKind.SELECT),
                Arguments.of("SELECT a FROM t WHERE a IN (SELECT a FROM v) MINUS SELECT a FROM u", StatementKind.SELECT),
                Arguments.of("SELECT a FROM t INTERSECT SELECT a FROM u", StatementKind.SELECT),
                Arguments.of("SELECT a FROM t EXCEPT SELECT a FROM u", StatementKind.SELECT),
                Arguments.of("SELECT * FROM t JOIN u ON t.id = u.tid JOIN v ON v.uid = u.id AND v.tid = t.id",
                        StatementKind.SELECT),
                Arguments.of("SELECT * FROM t a JOIN u b ON a.id = b.tid LEFT JOIN v c ON c.uid = b.id AND c.tid = a.id",
                        StatementKind.SELECT),
                Arguments.of("SELECT \"o\".id FROM t \"o\"", StatementKind.SELECT),
                Arguments.of("SELECT o.id FROM t o", StatementKind.SELECT),
                Arguments.of("SELECT O.id FROM t o", StatementKind.SELECT),
                Arguments.of("SELECT \"O\".id FROM t o", StatementKind.SELECT),
                Arguments.of("WITH \"C\" AS (SELECT 1 AS a FROM DUAL) SELECT c.a FROM c", StatementKind.SELECT),
                Arguments.of("SELECT * FROM t o WHERE EXISTS (SELECT 1 FROM u WHERE u.tid = o.id)", StatementKind.SELECT),
                Arguments.of("SELECT * FROM t o WHERE EXISTS (SELECT 1 FROM u WHERE EXISTS "
                        + "(SELECT 1 FROM v WHERE v.uid = u.id AND v.tid = o.id))", StatementKind.SELECT),
                Arguments.of("SELECT (SELECT MAX(u.x) FROM u WHERE u.tid = o.id) FROM t o", StatementKind.SELECT),
                Arguments.of("WITH c AS (SELECT 1 AS a FROM DUAL) SELECT c.a FROM c", StatementKind.SELECT),
                Arguments.of("SELECT d.a FROM (SELECT t.a FROM t) d", StatementKind.SELECT),
                Arguments.of("SELECT t.a FROM t UNION SELECT u.a FROM u", StatementKind.SELECT),
                Arguments.of("SELECT 'sf_x', 'seq.NEXTVAL' FROM DUAL", StatementKind.SELECT),
                Arguments.of("SELECT nextval FROM t", StatementKind.SELECT),
                // 表名、表别名、列别名、CTE 名字不会是函数调用，不按 SF_、SP_ 前缀拒绝；字符串常量同理
                Arguments.of("SELECT * FROM sp_order", StatementKind.SELECT),
                Arguments.of("SELECT * FROM app.sp_order", StatementKind.SELECT),
                Arguments.of("SELECT * FROM \"APP\".\"SP_ORDER\"", StatementKind.SELECT),
                Arguments.of("SELECT a AS sp_x FROM t", StatementKind.SELECT),
                Arguments.of("SELECT a AS \"SF_X\" FROM t", StatementKind.SELECT),
                Arguments.of("SELECT * FROM t sp_x", StatementKind.SELECT),
                Arguments.of("SELECT * FROM t JOIN sf_detail d ON t.id = d.id", StatementKind.SELECT),
                Arguments.of("SELECT * FROM (SELECT 1 AS a FROM DUAL) sp_x", StatementKind.SELECT),
                Arguments.of("WITH sp_x AS (SELECT 1 AS a FROM DUAL) SELECT * FROM sp_x", StatementKind.SELECT),
                Arguments.of("SELECT 'sp_x' FROM t", StatementKind.SELECT),
                Arguments.of("SELECT * FROM t WHERE name = 'dbms_x.y'", StatementKind.SELECT),
                // 前缀是 sp_ 的引用：SP_ 系统对象是单独的过程，不是包，前缀只能是表、别名或模式
                Arguments.of("SELECT sp_x.id FROM t sp_x", StatementKind.SELECT),
                Arguments.of("SELECT sp_order.id FROM sp_order", StatementKind.SELECT),
                Arguments.of("SELECT * FROM all_users", StatementKind.SELECT),
                Arguments.of("SELECT * FROM \"APP\".\"T\"", StatementKind.SELECT),
                Arguments.of("SELECT app.f(1) FROM DUAL", StatementKind.SELECT),
                Arguments.of("SELECT DUAL.* FROM DUAL", StatementKind.SELECT),
                // 注释里的第二条语句不会执行
                Arguments.of("SELECT * FROM t /* ; DELETE FROM t */", StatementKind.SELECT),
                Arguments.of("EXPLAIN PLAN FOR SELECT * FROM t", StatementKind.EXPLAIN));
    }

    @ParameterizedTest
    @MethodSource("rejected")
    void rejects(String sql, String rule) {
        assertRule(rule, sql);
    }

    @ParameterizedTest
    @MethodSource("rejectedBypasses")
    void rejectsBypasses(String sql, String rule) {
        assertRule(rule, sql);
    }

    @ParameterizedTest
    @MethodSource("rejectedAsParseError")
    void rejectsUnsupportedSyntax(String sql) {
        assertRule("PARSE_ERROR", sql);
    }

    @ParameterizedTest
    @MethodSource("rejectedAsTypeOrParse")
    void rejectsAsTypeOrParse(String sql) {
        // 实际结果（DbType.dm 通用语法）：两条都是 PARSE_ERROR，通用解析器不认得 BEGIN 块和 SHOW
        var e = assertThrows(GuardRejectedException.class, () -> guard.check(sql, SCOPE, POLICY, READ));
        assertTrue(Set.of("STATEMENT_TYPE", "PARSE_ERROR").contains(e.rule()), e.rule() + ": " + e.getMessage());
    }

    @ParameterizedTest
    @MethodSource("allowed")
    void allows(String sql, StatementKind kind) {
        assertEquals(kind, guard.check(sql, SCOPE, POLICY, READ).kind());
    }

    @Test
    void addsDefaultLimitInDmSyntax() {
        var c = guard.check("SELECT * FROM t", SCOPE, POLICY, READ);
        assertEquals(200, c.limit());
        assertEquals(ADDED, c.limitChange());
        // 实际形式：通用语法输出 "SELECT * FROM t LIMIT 200"（Oracle 语法才会输出 FETCH FIRST 200 ROWS ONLY）
        String sql = c.sql().toUpperCase();
        assertTrue(sql.contains("LIMIT 200") || sql.contains("FETCH FIRST 200 ROWS ONLY"), c.sql());
    }

    @Test
    void capsFetchFirst() {
        // FETCH FIRST 也按行数上限压低，输出成 LIMIT
        var c = guard.check("SELECT * FROM t OFFSET 10 ROWS FETCH FIRST 5000 ROWS ONLY", SCOPE, POLICY, READ);
        assertEquals(1000, c.limit());
        assertEquals(CAPPED, c.limitChange());
        assertEquals("SELECT * FROM t LIMIT 10, 1000", c.sql());
    }

    @Test
    void limitsOnlyOutermostQuery() {
        var c = guard.check("SELECT * FROM (SELECT * FROM t LIMIT 100000) x", SCOPE, POLICY, READ);
        assertEquals(200, c.limit());
        assertEquals(ADDED, c.limitChange());
    }

    @Test
    void keepsColumnAliasWithoutAs() {
        // Druid 解析不带 AS 的列别名要用到 commons-lang3，运行时类路径上必须有它
        assertTrue(guard.check("SELECT a b FROM t", SCOPE, POLICY, READ).sql().matches("(?i)SELECT a (AS )?b FROM t LIMIT 200"));
        assertTrue(guard.check("SELECT t.a b FROM t", SCOPE, POLICY, READ).sql().matches("(?i)SELECT t\\.a (AS )?b FROM t LIMIT 200"));
    }

    @Test
    void capsLimitKeepsOffset() {
        var c = guard.check("SELECT * FROM t LIMIT 100000, 5000", SCOPE, POLICY, READ);
        assertEquals(1000, c.limit());
        assertEquals(CAPPED, c.limitChange());
        assertEquals("SELECT * FROM t LIMIT 100000, 1000", c.sql());
    }

    @Test
    void rejectsWhenFullWalkMissesQueryBlock() {
        // 方言的访问器漏走一个子查询时，查询块个数与 SELECT 个数对不上，按越界拒绝
        SqlGuard blind = new SqlGuard(new DmDialect() {
            @Override
            public SQLASTVisitor nodeVisitor(Consumer<SQLObject> onEnter) {
                return new SQLASTVisitorAdapter() {
                    @Override
                    public void preVisit(SQLObject x) {
                        onEnter.accept(x);
                    }

                    @Override
                    public boolean visit(SQLQueryExpr x) {
                        return false;
                    }
                };
            }
        });
        var e = assertThrows(GuardRejectedException.class,
                () -> blind.check("SELECT (SELECT 1 FROM t2) FROM t", SCOPE, POLICY, READ));
        assertEquals("SCHEMA_DENIED", e.rule(), e.getMessage());
    }

    @Test
    void rejectsWhenFullWalkFails() {
        // 方言的访问器遍历失败时按越界拒绝
        SqlGuard broken = new SqlGuard(new DmDialect() {
            @Override
            public SQLASTVisitor nodeVisitor(Consumer<SQLObject> onEnter) {
                return new SQLASTVisitorAdapter() {
                    @Override
                    public void preVisit(SQLObject x) {
                        throw new IllegalStateException("不支持的节点");
                    }
                };
            }
        });
        var e = assertThrows(GuardRejectedException.class, () -> broken.check("SELECT * FROM t", SCOPE, POLICY, READ));
        assertEquals("SCHEMA_DENIED", e.rule(), e.getMessage());
    }

    @Test
    void allowedSchemasMatchAsciiCaseOnly() {
        // 允许名单只按 ASCII 忽略大小写：ſtats 不是 stats（Java 的 equalsIgnoreCase 会把 ſ 当成 s）
        SchemaScope scope = new SchemaScope("app", Set.of("app", "stats"));
        assertEquals(StatementKind.SELECT, guard.check("SELECT * FROM STATS.t", scope, POLICY, READ).kind());
        var e = assertThrows(GuardRejectedException.class, () -> guard.check("SELECT * FROM \u017ftats.t", scope, POLICY, READ));
        assertEquals("SCHEMA_DENIED", e.rule(), e.getMessage());
    }

    @Test
    void setOperationsAreNotRewritten() {
        // 达梦最外层的集合运算不在 SQL 里补 LIMIT（再解析会变样），行数由执行时的 setMaxRows 按 limit 限制
        for (String op : List.of("MINUS", "UNION", "INTERSECT", "EXCEPT")) {
            String sql = "SELECT a FROM t " + op + " SELECT a FROM u";
            var c = guard.check(sql, SCOPE, POLICY, READ);
            assertEquals(sql, c.sql(), op);
            assertEquals(200, c.limit(), op);
            assertEquals(ADDED, c.limitChange(), op);
        }
    }

    @Test
    void parenthesizedSetOperationsReachFixpoint() {
        // 括号写法原样执行；使用者写在整个集合运算上的 LIMIT 决定行数
        assertSetOperation("(SELECT a FROM t) UNION (SELECT a FROM u)", 200, ADDED);
        assertSetOperation("(SELECT a FROM t LIMIT 5) UNION SELECT a FROM u", 200, ADDED);
        assertSetOperation("(SELECT a FROM t UNION SELECT a FROM u) LIMIT 5", 5, NONE);
        assertSetOperation("(SELECT a FROM t UNION SELECT a FROM u) ORDER BY a", 200, ADDED);
        assertSetOperation("(SELECT a FROM t ORDER BY a LIMIT 5) UNION (SELECT a FROM u ORDER BY a LIMIT 5)", 200, ADDED);
        assertSetOperation("(SELECT a FROM t ORDER BY a LIMIT 5) UNION (SELECT a FROM u ORDER BY a LIMIT 5) ORDER BY a LIMIT 3",
                3, NONE);
        assertSetOperation("(SELECT a FROM t MINUS SELECT a FROM u) LIMIT 5", 5, NONE);
    }

    @Test
    void capsUserLimitOnSetOperationThroughMaxRows() {
        // 使用者写的 LIMIT 超过上限时 SQL 保留原样，limit 给出上限，由 setMaxRows 截断
        for (String sql : List.of("SELECT a FROM t UNION SELECT a FROM u LIMIT 5000",
                "(SELECT a FROM t UNION SELECT a FROM u) LIMIT 5000", "(SELECT a FROM t MINUS SELECT a FROM u) LIMIT 5000")) {
            var c = guard.check(sql, SCOPE, POLICY, READ);
            assertEquals(sql, c.sql());
            assertEquals(1000, c.limit(), sql);
            assertEquals(CAPPED, c.limitChange(), sql);
        }
    }

    @Test
    void minusWithoutTrailingClausesPasses() {
        var w = guard.check("SELECT a FROM t WHERE a IN (SELECT a FROM v) MINUS SELECT a FROM u", SCOPE, POLICY, READ);
        assertFalse(w.sql().contains("LIMIT"), w.sql());
        assertEquals(200, w.limit());
        // 括号写法里的 ORDER BY 作用于整个 MINUS
        assertSetOperation("(SELECT a FROM t MINUS SELECT a FROM u) ORDER BY a", 200, ADDED);
        assertSetOperation("(SELECT a FROM t MINUS SELECT a FROM u) ORDER BY a LIMIT 5", 5, NONE);
    }

    @Test
    void rejectsTrailingClausesOnMinus() {
        // MINUS 末尾不带括号的 ORDER BY、LIMIT 会被当成右侧分支的，结果超过行数上限时返回哪些行也会变，拒绝
        for (String sql : List.of("SELECT a FROM t MINUS SELECT a FROM u LIMIT 5",
                "SELECT a FROM t MINUS SELECT a FROM u ORDER BY a",
                "SELECT a FROM t MINUS SELECT a FROM u ORDER BY a LIMIT 5",
                "SELECT a FROM t UNION SELECT a FROM u MINUS SELECT a FROM v ORDER BY a")) {
            var e = assertThrows(GuardRejectedException.class, () -> guard.check(sql, SCOPE, POLICY, READ));
            assertEquals("DANGEROUS_SYNTAX", e.rule(), sql + ": " + e.getMessage());
        }
    }

    @Test
    void rejectsTrailingClausesOnMinusAllDistinctAndNested() {
        // MINUS ALL、MINUS DISTINCT 同样把末尾的 ORDER BY、LIMIT 挂到右侧分支；每一层集合运算都要检查
        for (String sql : List.of("SELECT a FROM t1 MINUS ALL SELECT a FROM t2 ORDER BY a LIMIT 5",
                "SELECT a FROM t1 MINUS ALL SELECT a FROM t2 LIMIT 5",
                "SELECT a FROM t1 MINUS DISTINCT SELECT a FROM t2 ORDER BY a",
                "(SELECT a FROM t1 MINUS ALL SELECT a FROM t2 ORDER BY a) UNION SELECT a FROM t3",
                "(SELECT a FROM t1 MINUS SELECT a FROM t2 ORDER BY a) UNION SELECT a FROM t3",
                "SELECT a FROM t3 UNION (SELECT a FROM t1 MINUS DISTINCT SELECT a FROM t2 ORDER BY a)",
                "WITH c AS (SELECT a FROM t1 MINUS ALL SELECT a FROM t2 ORDER BY a) SELECT a FROM c",
                "WITH c AS (SELECT a FROM t1 MINUS SELECT a FROM t2 LIMIT 5) SELECT a FROM c",
                "SELECT a FROM t3 WHERE a IN (SELECT a FROM t1 MINUS ALL SELECT a FROM t2 ORDER BY a LIMIT 5)",
                "SELECT a FROM t3 WHERE a IN (SELECT a FROM t1 MINUS DISTINCT SELECT a FROM t2 ORDER BY a)",
                "SELECT a FROM (SELECT a FROM t1 MINUS SELECT a FROM t2 ORDER BY a) x")) {
            var e = assertThrows(GuardRejectedException.class, () -> guard.check(sql, SCOPE, POLICY, READ), sql);
            assertEquals("DANGEROUS_SYNTAX", e.rule(), sql + ": " + e.getMessage());
        }
    }

    @Test
    void parenthesizedMinusAllDistinctAndNestedPass() {
        // 加了括号的写法含义明确，放行
        assertSetOperation("(SELECT a FROM t1 MINUS ALL SELECT a FROM t2) ORDER BY a LIMIT 5", 5, NONE);
        assertSetOperation("(SELECT a FROM t1 MINUS DISTINCT SELECT a FROM t2) ORDER BY a", 200, ADDED);
        assertSetOperation("SELECT a FROM t1 MINUS ALL SELECT a FROM t2", 200, ADDED);
        assertSetOperation("(SELECT a FROM t1 MINUS ALL SELECT a FROM t2) UNION SELECT a FROM t3", 200, ADDED);
        assertSetOperation("SELECT a FROM t1 MINUS (SELECT a FROM t2 ORDER BY a LIMIT 5)", 200, ADDED);
        var c = guard.check("SELECT a FROM t3 WHERE a IN (SELECT a FROM t1 MINUS ALL SELECT a FROM t2)", SCOPE, POLICY, READ);
        assertEquals(200, c.limit());
        var w = guard.check("WITH c AS (SELECT a FROM t1 MINUS SELECT a FROM t2) SELECT a FROM c", SCOPE, POLICY, READ);
        assertEquals(LimitChange.ADDED, w.limitChange());
    }

    @Test
    void setOperationLimitTakesSmallerOfInnerAndOuter() {
        // 集合运算自身和括号外都写了 LIMIT 时，按较小的那个
        assertSetOperation("(SELECT a FROM t UNION SELECT a FROM u LIMIT 5000) LIMIT 5", 5, NONE);
        assertSetOperation("(SELECT a FROM t UNION SELECT a FROM u LIMIT 5) LIMIT 5000", 5, NONE);
        assertSetOperation("(SELECT a FROM t UNION SELECT a FROM u LIMIT 3000) LIMIT 2000", 1000, CAPPED);
    }

    @Test
    void trailingClausesOnOtherSetOperationsApplyToWholeResult() {
        // UNION、INTERSECT、EXCEPT 末尾的 ORDER BY、LIMIT 由 Druid 挂在整个集合运算上，原样执行
        assertSetOperation("SELECT a FROM t UNION SELECT a FROM u ORDER BY a LIMIT 5", 5, NONE);
        assertSetOperation("SELECT a FROM t UNION ALL SELECT a FROM u ORDER BY a", 200, ADDED);
        assertSetOperation("SELECT a FROM t INTERSECT SELECT a FROM u ORDER BY a LIMIT 5", 5, NONE);
        assertSetOperation("SELECT a FROM t EXCEPT SELECT a FROM u ORDER BY a", 200, ADDED);
        assertSetOperation("SELECT a FROM t MINUS SELECT a FROM u UNION SELECT a FROM v ORDER BY a", 200, ADDED);
    }

    /**
     * 断言集合运算原样执行，行数限制和改动类型符合预期。
     *
     * @param sql    语句
     * @param rows   期望的行数限制
     * @param change 期望的改动类型
     */
    private void assertSetOperation(String sql, int rows, LimitChange change) {
        var c = guard.check(sql, SCOPE, POLICY, READ);
        assertEquals(sql, c.sql());
        assertEquals(rows, c.limit(), sql);
        assertEquals(change, c.limitChange(), sql);
    }

    @Test
    void messagesSayModeAndDoNotBlameBackslash() {
        // 达梦的提示里说「模式」，不说「库」
        var e = assertThrows(GuardRejectedException.class, () -> guard.check("SELECT * FROM other.t", SCOPE, POLICY, READ));
        assertEquals("不允许访问模式 other", e.getMessage());
        e = assertThrows(GuardRejectedException.class, () -> guard.check("SELECT * FROM SYS.T", SCOPE, POLICY, READ));
        assertEquals("不允许访问系统模式 sys", e.getMessage());
        // 别名里连写两个引号被拒时，提示不提反斜杠
        e = assertThrows(GuardRejectedException.class, () -> guard.check("SELECT a AS \"q\"\"x\" FROM t", SCOPE, POLICY, READ));
        assertEquals("DANGEROUS_SYNTAX", e.rule(), e.getMessage());
        assertFalse(e.getMessage().contains("反斜杠"), e.getMessage());
    }

    @Test
    void precheckNotSupported() {
        assertFalse(new DmDialect().supportsPrecheck());
    }

    /**
     * 断言语句以指定规则被拒绝。
     *
     * @param rule 期望的规则编码
     * @param sql  语句
     */
    // 数据源不限模式：字典视图原样执行
    static final SchemaScope OPEN = new SchemaScope("app", Set.of());

    @Test
    void unrestrictedCallerSeesAllMetadata() {
        assertEquals("SELECT TABLE_NAME FROM ALL_TABLES LIMIT 200",
                guard.check("SELECT TABLE_NAME FROM ALL_TABLES", OPEN, POLICY, READ).sql());
        // V 视图与 SYS 字典表一样，不限模式时也拒绝；带下划线的业务表不受影响
        var vsys = assertThrows(GuardRejectedException.class,
                () -> guard.check("SELECT * FROM VSYSACCHISTORIES", OPEN, POLICY, READ));
        assertEquals("SCHEMA_DENIED", vsys.rule(), vsys.getMessage());
        assertEquals("SELECT * FROM vsys_config LIMIT 200",
                guard.check("SELECT * FROM vsys_config", OPEN, POLICY, READ).sql());
        assertEquals("SELECT * FROM USER_TABLES LIMIT 200",
                guard.check("SELECT * FROM USER_TABLES", OPEN, POLICY, READ).sql());
    }

    @Test
    void restrictedCallerMetadataIsFiltered() {
        // 数据源限 app、rpt，个人不限：可见 app、rpt
        assertEquals("SELECT TABLE_NAME FROM ( SELECT * FROM ALL_TABLES hub_mf "
                        + "WHERE COALESCE(LOWER(hub_mf.OWNER), 'information_schema') "
                        + "IN ('app', 'information_schema', 'rpt') LIMIT 2147483647 ) ALL_TABLES LIMIT 200",
                guard.check("SELECT TABLE_NAME FROM ALL_TABLES", SCOPE, POLICY, READ).sql());
        // 个人只能查 APP：取交集；外键引用的模式也过滤
        SqlAccess app = new SqlAccess(new DataPermission(DataPermission.READ_STATEMENTS, Set.of("APP"), Set.of(),
                false), false);
        assertEquals("SELECT c.CONSTRAINT_NAME FROM ( SELECT * FROM ALL_CONSTRAINTS hub_mf "
                        + "WHERE COALESCE(LOWER(hub_mf.OWNER), 'information_schema') IN ('app', 'information_schema') "
                        + "AND COALESCE(LOWER(hub_mf.R_OWNER), 'information_schema') IN ('app', 'information_schema') "
                        + "LIMIT 2147483647 ) c LIMIT 200",
                guard.check("SELECT c.CONSTRAINT_NAME FROM ALL_CONSTRAINTS c", SCOPE, POLICY, app).sql());
        // 用视图名限定列、加引号、小写、联表、子查询和 CTE 里的都改写
        for (String sql : List.of("SELECT ALL_TABLES.TABLE_NAME FROM ALL_TABLES",
                "SELECT * FROM \"ALL_TABLES\"", "SELECT * FROM all_tab_columns",
                "SELECT t.TABLE_NAME, c.COLUMN_NAME FROM ALL_TABLES t JOIN ALL_TAB_COLUMNS c "
                        + "ON c.OWNER = t.OWNER AND c.TABLE_NAME = t.TABLE_NAME "
                        + "WHERE t.OWNER IN (SELECT USERNAME FROM ALL_USERS)",
                "WITH x AS (SELECT OWNER FROM ALL_OBJECTS) SELECT * FROM x",
                // 与字典视图同名的 CTE：引用处同样改写，过滤的是 CTE 自己
                "WITH ALL_TABLES AS (SELECT 'APP' AS OWNER FROM DUAL) SELECT * FROM ALL_TABLES")) {
            String executed = guard.check(sql, SCOPE, POLICY, READ).sql();
            assertTrue(executed.contains("hub_mf"), executed);
            assertFalse(executed.matches("(?is).*FROM\\s+\"?ALL_[A-Z_]+\"?\\s+(?!hub_mf).*"), executed);
        }
        // 写了模式名的是业务表，同名也不改写；与 USER_ 视图不同名的业务表不改写
        assertEquals("SELECT * FROM app.all_orders LIMIT 200",
                guard.check("SELECT * FROM app.all_orders", SCOPE, POLICY, READ).sql());
        assertEquals("SELECT * FROM user_info LIMIT 200",
                guard.check("SELECT * FROM user_info", SCOPE, POLICY, READ).sql());
        // 以 ALL_ 开头的列名、列别名、表别名不是字典视图
        for (String sql : List.of("SELECT SUM(id) AS all_amount FROM t", "SELECT a AS \"ALL_X\" FROM t",
                "SELECT all_flag FROM t WHERE all_flag = 1 AND b IN (all_x, 2) ORDER BY all_flag",
                "SELECT COUNT(all_id), CASE WHEN all_flag BETWEEN 1 AND 2 THEN 1 END FROM t GROUP BY all_flag",
                "SELECT ALL_TABLES.id FROM t ALL_TABLES",
                "SELECT CAST(all_amount AS INT), SUM(a) OVER (PARTITION BY all_grp) FROM t "
                        + "WHERE NOT all_flag = 1 AND -all_x < 0 AND (a, all_y) IN ((1, 2))")) {
            assertFalse(guard.check(sql, SCOPE, POLICY, READ).sql().contains("hub_mf"), sql);
        }
    }

    @Test
    void restrictedMaterializedViewsUseTheSchemaIdButDoNotExposeSystemFunctions() {
        String sql = guard.check("SELECT MVIEW_NAME FROM ALL_MVIEWS", SCOPE, POLICY, READ).sql();
        assertTrue(sql.contains("LOWER(SF_GET_SCHEMA_NAME_BY_ID(hub_mf.SCHID)) IN ('app', 'information_schema', 'rpt')"),
                sql);
        assertRule("DANGEROUS_FUNCTION", "SELECT SF_GET_SCHEMA_NAME_BY_ID(SCHID) FROM ALL_MVIEWS");
    }

    @Test
    void restrictedCallerMetadataRejections() {
        // 没登记过滤列的 ALL_ 视图
        var e = assertThrows(GuardRejectedException.class,
                () -> guard.check("SELECT * FROM ALL_TAB_PRIVS", SCOPE, POLICY, READ));
        assertEquals("SCHEMA_DENIED", e.rule());
        assertEquals("你能查的模式有限制，不能查询 all_tab_privs，它会带出其他模式的信息；同名的业务表请带上模式名；"
                + "查表、字段、约束等请用 ALL_TABLES、ALL_TAB_COLUMNS、ALL_CONSTRAINTS 这类 ALL_ 视图，会按你能查的模式过滤",
                e.getMessage());
        // USER_ 视图：账号名下可能有多个模式，无法过滤
        assertRule("SCHEMA_DENIED", "SELECT * FROM USER_TABLES");
        assertRule("SCHEMA_DENIED", "SELECT * FROM t WHERE id IN (SELECT 1 FROM user_tab_columns)");
        // 默认模式里 ALL_ 开头的业务表要写模式名
        assertRule("SCHEMA_DENIED", "SELECT * FROM all_orders");
        // V 视图
        assertRule("SCHEMA_DENIED", "SELECT * FROM VSYSOBJECTS");
        assertRule("SCHEMA_DENIED", "SELECT * FROM t WHERE id IN (SELECT ID FROM VSYSOBJECTS)");
        // 写公共同义词所有者的，按模式范围拒绝
        assertRule("SCHEMA_DENIED", "SELECT * FROM PUBLIC.ALL_TABLES");
        // information_schema 下的表达梦没有登记
        assertRule("SCHEMA_DENIED", "SELECT * FROM INFORMATION_SCHEMA.TABLES");
        // 以 ALL_ 开头的函数名分不出位置，拒绝
        assertRule("SCHEMA_DENIED", "SELECT all_fn(1) FROM t");
        // 函数参数里的同名名字不认作列（分不清会不会是表名），CTE 名字以 ALL_ 开头按没登记的视图拒绝
        assertRule("SCHEMA_DENIED", "SELECT NVL(all_amount, 0) FROM t");
        assertRule("SCHEMA_DENIED", "WITH ALL_W AS (SELECT 1 AS a FROM DUAL) SELECT * FROM ALL_W");
        // 单引号别名打印成字符串，不能拿来抵掉没改写的字典视图引用；表名位置不是普通名字的，带字典视图名就拒绝
        for (String sql : List.of("SELECT * FROM t 'USER_TABLES' CLUSTER BY (SELECT TABLE_NAME FROM USER_TABLES)",
                "SELECT * FROM t 'VSYSOBJECTS' CLUSTER BY (SELECT NAME FROM VSYSOBJECTS)",
                "SELECT * FROM TABLE(ALL_TABLES) 'ALL_X'", "SELECT * FROM ONLY (ALL_TABLES) 'ALL_X'",
                "SELECT * FROM t 'ALL_X' WHERE a IN (SELECT 1 FROM TABLE(ALL_TABLES))",
                "SELECT * FROM t 'ALL_X' JOIN u ON a = ANY (ALL_TABLES)")) {
            assertRule("SCHEMA_DENIED", sql);
        }
        // Druid 默认不遍历的位置（CLUSTER BY）里的引用也找得到、照样改写
        assertEquals("SELECT * FROM t 'ALL_X' CLUSTER BY ( SELECT COUNT(*) FROM ( SELECT * FROM ALL_TABLES hub_mf "
                        + "WHERE COALESCE(LOWER(hub_mf.OWNER), 'information_schema') IN ('app', 'information_schema', 'rpt') "
                        + "LIMIT 2147483647 ) ALL_TABLES ) LIMIT 200",
                guard.check("SELECT * FROM t 'ALL_X' CLUSTER BY (SELECT COUNT(*) FROM ALL_TABLES)", SCOPE, POLICY, READ)
                        .sql());
        // 带业务表的别名没问题
        assertTrue(guard.check("SELECT v.OWNER FROM ALL_VIEWS v JOIN t ON t.name = v.VIEW_NAME", SCOPE, POLICY, READ)
                .sql().contains("hub_mf"));
    }

    private void assertRule(String rule, String sql) {
        var e = assertThrows(GuardRejectedException.class, () -> guard.check(sql, SCOPE, POLICY, READ));
        assertEquals(rule, e.rule(), e.getMessage());
    }
}
