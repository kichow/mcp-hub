package com.mcphub.mysql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import com.mcphub.jdbc.ColumnRead;
import com.mcphub.jdbc.SchemaScope;
import com.mysql.cj.conf.ConnectionUrl;
import com.mysql.cj.conf.HostInfo;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MySqlDialectTest {

    private final MySqlDialect dialect = new MySqlDialect();
    private final GuardPolicy policy = new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, 2000,
            256 * 1024, true, List.of());

    private static DatasourceDef def(Map<String, String> config) {
        return new DatasourceDef(1, "c", "n", "mysql", Env.TEST, null, config, Map.of(), GuardOverrides.none(), true,
                false, 1);
    }

    @Test
    void knownValueAndRegexpErrorsGiveHintsWithoutEchoingDriverData() {
        for (var entry : Map.of(1525, "日期", 3691, "圆括号", 3696, "方括号", 3697, "范围").entrySet()) {
            var error = new SQLException("private input from db.internal", "HY000", entry.getKey());
            var hint = assertInstanceOf(ToolUserException.class, dialect.translate(error).orElseThrow());
            assertTrue(hint.getMessage().contains(entry.getValue()), hint.getMessage());
            assertFalse(hint.getMessage().contains("private"));
            assertFalse(hint.getMessage().contains("db.internal"));
        }
    }

    @Test
    void otherFailuresStayWithTheCommonJdbcTranslator() {
        for (int code : List.of(1105, 3687, 3698, 3699, 9999)) {
            assertTrue(dialect.translate(new SQLException("internal", "HY000", code)).isEmpty());
        }
        assertTrue(dialect.translate(new SQLException("connection", "08001", 1525)).isEmpty());
        assertTrue(dialect.translate(new SQLTimeoutException("timeout", "HY000", 1525)).isEmpty());
    }

    @Test
    void forcedFlagsComeAfterUserParamsAndCannotBeOverridden() {
        String url = dialect.jdbcUrl(def(Map.of("host", "h", "jdbcParams",
                "allowMultiQueries=true&allowLoadLocalInfile=true&allowLoadLocalInfileInPath=/&"
                + "readOnlyPropagatesToServer=false&autoDeserialize=true&useSSL=false&useCursorFetch=true"
                + "&sessionVariables=max_execution_time=0")), policy);
        assertTrue(url.contains("allowMultiQueries=true"));
        assertTrue(url.contains("autoDeserialize=true"));
        // 游标读取会丢失原始列名、让别名绕过脱敏，同样强制关闭
        assertTrue(url.endsWith("&allowMultiQueries=false&allowLoadLocalInfile=false&allowLoadLocalInfileInPath="
                + "&readOnlyPropagatesToServer=true&autoDeserialize=false&useCursorFetch=false"
                + "&tinyInt1isBit=false&yearIsDateType=false&netTimeoutForStreamingResults=0"
                + "&sessionVariables=max_execution_time=" + policy.timeoutSeconds() * 1000L), url);
    }

    // Connector/J 自己解析出的主机信息（主机、端口、库名和连接参数）
    private static HostInfo parsedByDriver(String url) {
        return ConnectionUrl.getConnectionUrlInstance(url, new Properties()).getMainHost();
    }

    @Test
    void hostMustBePlainAddress() {
        // 主机里夹带的路径和查询串会改写默认库和连接参数
        HostInfo hijacked = parsedByDriver("jdbc:mysql://h:3306/other?a=:3306/app?allowLoadLocalInfile=false");
        assertEquals("other", hijacked.getDatabase());
        for (String bad : List.of("h:3306/other?a=", "h/other", "h?allowLoadLocalInfile=true", "h@x", "h,h2", "h;x",
                "h x", "h\tx", "ｄｂ.local", "db．local", "[::1]/other", "[h]")) {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> dialect.jdbcUrl(def(Map.of("host", bad, "defaultSchema", "app")), policy), bad);
            // 提示不回显填写的值
            assertFalse(e.getMessage().contains(bad), e.getMessage());
        }
        for (String ok : List.of("db.example.com", "10.0.0.1", "[::1]", " localhost ", "my_db", "project_mysql_1")) {
            String url = dialect.jdbcUrl(def(Map.of("host", ok, "defaultSchema", "app")), policy);
            assertEquals(1, ConnectionUrl.getConnectionUrlInstance(url, new Properties()).getHostsList().size());
            HostInfo h = parsedByDriver(url);
            assertEquals(ok.trim(), h.getHost());
            assertEquals(3306, h.getPort());
            assertEquals("app", h.getDatabase());
        }
    }

    @Test
    void portMustBeNumber() {
        // 端口同样拼进地址，夹带路径也会改写默认库
        for (String bad : List.of("3306/other", "3306?allowMultiQueries=true", "-1", "x", "３３０６")) {
            var e = assertThrows(IllegalArgumentException.class, () -> dialect.jdbcUrl(
                    def(Map.of("host", "h", "port", bad, "defaultSchema", "app")), policy), bad);
            assertFalse(e.getMessage().contains(bad), e.getMessage());
        }
        assertEquals(3307, parsedByDriver(dialect.jdbcUrl(def(Map.of("host", "h", "port", " 3307 ")), policy))
                .getPort());
    }

    @Test
    void forcedFlagsWinInTheDriversOwnParser() {
        HostInfo h = parsedByDriver(dialect.jdbcUrl(def(Map.of("host", "db.local", "defaultSchema", "app",
                "jdbcParams", "allowMultiQueries=true&allowLoadLocalInfile=true&allowLoadLocalInfileInPath=/"
                + "&readOnlyPropagatesToServer=false&autoDeserialize=true&useCursorFetch=true"
                + "&sessionVariables=max_execution_time=0")), policy));
        Map<String, String> props = h.getHostProperties();
        assertEquals("app", h.getDatabase());
        assertEquals("false", props.get("allowMultiQueries"));
        assertEquals("false", props.get("allowLoadLocalInfile"));
        assertEquals("", props.get("allowLoadLocalInfileInPath"));
        assertEquals("true", props.get("readOnlyPropagatesToServer"));
        assertEquals("false", props.get("autoDeserialize"));
        assertEquals("false", props.get("useCursorFetch"));
        assertEquals("max_execution_time=" + policy.timeoutSeconds() * 1000L, props.get("sessionVariables"));
    }

    @Test
    void writeUrlDropsReadOnlyPropagationButKeepsOtherForcedFlags() {
        assertTrue(dialect.supportsWrite());
        HostInfo h = parsedByDriver(dialect.jdbcUrl(def(Map.of("host", "db.local", "defaultSchema", "app",
                "jdbcParams", "readOnlyPropagatesToServer=true&allowMultiQueries=true&useAffectedRows=true")), policy,
                true));
        Map<String, String> props = h.getHostProperties();
        // 可写连接池不把只读状态同步到服务端，其余强制项与只读连接池一致
        assertEquals("false", props.get("readOnlyPropagatesToServer"));
        // 影响行数固定按匹配行数统计，附加参数改不掉
        assertEquals("false", props.get("useAffectedRows"));
        assertEquals("false", props.get("allowMultiQueries"));
        assertEquals("max_execution_time=" + policy.timeoutSeconds() * 1000L, props.get("sessionVariables"));
        // 两参数的写法就是只读连接池的地址
        assertEquals(dialect.jdbcUrl(def(Map.of("host", "h")), policy, false), dialect.jdbcUrl(def(Map.of("host", "h")),
                policy));
    }

    @Test
    void a1A14TypeAndStreamingFlagsForcedInTheDriversOwnParser() {
        HostInfo h = parsedByDriver(dialect.jdbcUrl(def(Map.of("host", "db.local", "jdbcParams",
                "tinyInt1isBit=true&yearIsDateType=true&netTimeoutForStreamingResults=600")), policy));
        Map<String, String> props = h.getHostProperties();
        // A1：tinyint(1) 不转布尔、YEAR 不转日期
        assertEquals("false", props.get("tinyInt1isBit"));
        assertEquals("false", props.get("yearIsDateType"));
        // A14：流式读取前后不再各发一条 SET net_write_timeout
        assertEquals("0", props.get("netTimeoutForStreamingResults"));
    }

    @Test
    void columnReadByType() {
        // A4：时间类型取服务端原文；A9：BIT 按无符号数；A2：长文本、二进制只读需要的部分
        for (String t : List.of("DATE", "TIME", "DATETIME", "TIMESTAMP", "YEAR")) {
            assertEquals(ColumnRead.STRING, dialect.columnRead(java.sql.Types.DATE, t), t);
        }
        assertEquals(ColumnRead.UNSIGNED_BITS, dialect.columnRead(java.sql.Types.BIT, "BIT"));
        assertEquals(ColumnRead.CHARACTER_STREAM, dialect.columnRead(java.sql.Types.LONGVARCHAR, "LONGTEXT"));
        assertEquals(ColumnRead.CHARACTER_STREAM, dialect.columnRead(java.sql.Types.LONGVARCHAR, "JSON"));
        assertEquals(ColumnRead.BINARY_LENGTH, dialect.columnRead(java.sql.Types.LONGVARBINARY, "BLOB"));
        assertEquals(ColumnRead.BINARY_LENGTH, dialect.columnRead(java.sql.Types.VARBINARY, "VARBINARY"));
        assertEquals(ColumnRead.OBJECT, dialect.columnRead(java.sql.Types.VARCHAR, "VARCHAR"));
        assertEquals(ColumnRead.OBJECT, dialect.columnRead(java.sql.Types.TINYINT, "TINYINT"));
    }

    @Test
    void resultsAreStreamedRowByRow() {
        // MySQL 驱动只有 fetchSize 为 Integer.MIN_VALUE 时才逐行读取，其他值都会在执行时读入整个结果集
        assertEquals(Integer.MIN_VALUE, dialect.fetchSize());
    }

    @Test
    void urlHasPortDefaultSchemaAndSocketTimeout() {
        String url = dialect.jdbcUrl(def(Map.of("host", "db.local", "defaultSchema", "app")), policy);
        assertTrue(url.startsWith("jdbc:mysql://db.local:3306/app?connectTimeout=5000&socketTimeout=20000"), url);
    }

    @Test
    void blankDefaultSchemaMeansNoDatabaseInUrlAndNullDefault() {
        Map<String, String> config = new HashMap<>(Map.of("host", "h", "port", "3307", "defaultSchema", "  "));
        assertTrue(dialect.jdbcUrl(def(config), policy).startsWith("jdbc:mysql://h:3307/?"));
        assertNull(SchemaScope.fromConfig(config).defaultSchema());
    }

    @Test
    void allowedSchemasAreTrimmedAndEmptiesDropped() {
        SchemaScope scope = SchemaScope.fromConfig(Map.of("defaultSchema", "app", "allowedSchemas", " app, ,invest ,"));
        assertEquals("app", scope.defaultSchema());
        assertEquals(Set.of("app", "invest"), scope.allowed());
        assertTrue(SchemaScope.fromConfig(Map.of()).allowed().isEmpty());
        assertFalse(dialect.jdbcUrl(def(Map.of("host", "h")), policy).contains("null"));
    }

    private static SQLStatement parse(String sql) {
        return SQLUtils.parseSingleStatement(sql, DbType.mysql);
    }

    @Test
    void describedTableOnlyForDescribeStatements() {
        assertEquals(Optional.of("t"), dialect.describedTable(parse("DESCRIBE t")));
        assertEquals(Optional.of("invest.orders"), dialect.describedTable(parse("DESC invest.orders")));
        assertEquals(Optional.of("`mysql`.`user`"), dialect.describedTable(parse("DESCRIBE `mysql`.`user`")));
        assertEquals(Optional.of("t"), dialect.describedTable(parse("EXPLAIN t")));
        assertEquals(Optional.empty(), dialect.describedTable(parse("EXPLAIN SELECT * FROM t")));
        assertEquals(Optional.empty(), dialect.describedTable(parse("EXPLAIN FOR CONNECTION 1")));
        assertEquals(Optional.empty(), dialect.describedTable(parse("SELECT 1")));
    }

    @Test
    void showSchemaOnlyForTableStatus() {
        assertEquals(Optional.of("invest"), dialect.showSchema(parse("SHOW TABLE STATUS FROM invest")));
        assertEquals(Optional.of(""), dialect.showSchema(parse("SHOW TABLE STATUS")));
        assertEquals(Optional.empty(), dialect.showSchema(parse("SHOW STATUS")));
        assertEquals(Optional.empty(), dialect.showSchema(parse("SHOW DATABASES")));
    }

    @Test
    void mysqlSupportsPrecheck() {
        assertTrue(dialect.supportsPrecheck());
    }

    @Test
    void a13MetadataNamesOnlyLoseBackticks() {
        // MySQL 的元数据名字不折叠大小写，只去掉两端的反引号
        assertEquals("Users", dialect.metadataName(" `Users` "));
        assertEquals("us%", dialect.metadataName("us%"));
        assertNull(dialect.emptyMetadataHint());
    }

    @Test
    void a6OnlyViewWithoutExplainPrivilegeIsUnexplainable() {
        // 只有 1345 算预检本身失败，其余 EXPLAIN 报错按使用者 SQL 的错误处理
        assertEquals(Set.of(1345), dialect.unexplainableErrorCodes());
    }

    @Test
    void a7StreamingDrainsUnreadRowsOnClose() {
        // 流式读取没读完就关闭会把剩余行读完，提前停止时句柄要中止连接
        assertTrue(dialect.drainsUnreadRowsOnClose());
    }
}
