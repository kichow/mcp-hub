package com.mcphub.dm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.alibaba.druid.DbType;
import com.alibaba.druid.sql.SQLUtils;
import com.alibaba.druid.sql.ast.SQLStatement;
import com.alibaba.druid.sql.visitor.SchemaStatVisitor;
import com.alibaba.druid.stat.TableStat;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import com.mcphub.jdbc.StatementTimeoutSignal;
import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class DmDialectTest {

    private final DmDialect dialect = new DmDialect();
    private final GuardPolicy policy = new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, 2000,
            256 * 1024, true, List.of());

    private static DatasourceDef def(Map<String, String> config) {
        return new DatasourceDef(1, "c", "n", "dm", Env.TEST, null, config, Map.of(), GuardOverrides.none(), true,
                false, 1);
    }

    // 驱动自己的 URL 解析结果（键名小写），用来确认同名参数取最后一个
    @SuppressWarnings("unchecked")
    private static Map<Object, Object> parsedByDriver(String url) throws Exception {
        Class<?> driver = Class.forName("dm.jdbc.driver.DmDriver");
        Method parse = driver.getDeclaredMethod("parseURL", String.class, Properties.class);
        parse.setAccessible(true);
        Object props = parse.invoke(driver.getDeclaredConstructor().newInstance(), url, new Properties());
        return (Map<Object, Object>) props.getClass().getMethod("getProperties").invoke(props);
    }

    @Test
    void jdbcUrlHasSchemaAndForcedParamsLast() {
        String url = dialect.jdbcUrl(def(Map.of("host", "h", "defaultSchema", "APP", "jdbcParams",
                "?schema=OTHER&socketTimeout=0&columnLabelFirst=true&compatibleMode=oracle&quoteReplace=1&")), policy);
        assertTrue(url.startsWith("jdbc:dm://h:5236?connectTimeout=5000&schema=OTHER&socketTimeout=0"), url);
        // 当前模式和平台强制项在最后，驱动对重复参数取最后一个，使用者的连接参数无法覆盖
        assertTrue(url.endsWith("&schema=APP&socketTimeout=20000&columnLabelFirst=false&compatibleMode=off"
                + "&quoteReplace=0"), url);
    }

    @Test
    void forcedParamsWinInTheDriversOwnParser() throws Exception {
        String url = dialect.jdbcUrl(def(Map.of("host", "db.local", "port", "15236", "defaultSchema", "APP",
                "jdbcParams", "schema=OTHER&socketTimeout=0&columnLabelFirst=true&compatibleMode=oracle"
                        // 驱动把别名归并到正式参数名，别名同样被后面的强制项覆盖
                        + "&column_label_first=true&socket_timeout=0&compatible_mode=oracle&quote_replace=1")),
                policy);
        Map<Object, Object> parsed = parsedByDriver(url);
        assertEquals("db.local", parsed.get("host"));
        assertEquals("15236", parsed.get("port"));
        assertEquals("APP", parsed.get("schema"));
        assertEquals("20000", parsed.get("sockettimeout"));
        assertEquals("false", parsed.get("columnlabelfirst"));
        assertEquals("off", parsed.get("compatiblemode"));
        assertEquals("0", parsed.get("quotereplace"));
    }

    @Test
    void hostMustBePlainAddress() throws Exception {
        // 驱动在查询参数之后才解析主机和端口，主机里夹带的路径会覆盖当前模式，与护栏的默认模式不一致
        assertEquals("OTHER", parsedByDriver("jdbc:dm://h:5236/OTHER?a=:5236?schema=APP").get("schema"));
        for (String bad : List.of("h:5236/OTHER?a=", "h/DB", "h?schema=X", "h@x", "h,h2", "h;x", "h x", "h\tx",
                "[::1]/DB", "[h]")) {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> dialect.jdbcUrl(def(Map.of("host", bad, "defaultSchema", "APP")), policy), bad);
            // 提示不回显填写的值
            assertFalse(e.getMessage().contains(bad), e.getMessage());
        }
        for (String ok : List.of("db.example.com", "10.0.0.1", "[::1]", " db-1.local ", "my_db", "dm_db_1")) {
            Map<Object, Object> parsed = parsedByDriver(
                    dialect.jdbcUrl(def(Map.of("host", ok, "defaultSchema", "APP")), policy));
            assertEquals(ok.trim(), parsed.get("host"));
            assertEquals("5236", parsed.get("port"));
            assertEquals("APP", parsed.get("schema"));
        }
    }

    @Test
    void portMustBeNumber() {
        // 端口同样拼进地址，夹带路径也会覆盖当前模式
        for (String bad : List.of("5236/OTHER", "5236?schema=X", "-1", "x")) {
            assertThrows(IllegalArgumentException.class, () -> dialect.jdbcUrl(
                    def(Map.of("host", "h", "port", bad, "defaultSchema", "APP")), policy), bad);
        }
    }

    @Test
    void defaultSchemaIsRequired() {
        // 没有默认模式时会话落在账号自己的模式上，护栏却按"未写模式"放行，模式白名单形同虚设
        Map<String, String> config = new HashMap<>(Map.of("host", "h", "defaultSchema", "  "));
        assertThrows(IllegalArgumentException.class, () -> dialect.jdbcUrl(def(config), policy));
        config.put("defaultSchema", "");
        assertThrows(IllegalArgumentException.class, () -> dialect.jdbcUrl(def(config), policy));
        assertThrows(IllegalArgumentException.class, () -> dialect.jdbcUrl(def(Map.of("host", "h")), policy));
    }

    @Test
    void defaultSchemaMustBePlainIdentifier() {
        // 驱动只按 & 分隔参数、不做 URL 解码；默认模式不是连接地址字段，不能借它改写账号等连接参数
        for (String bad : List.of("APP&user=X", "APP;x", "APP?a=b", "A PP", "\"APP\"", "1APP", "中文",
                "A".repeat(129))) {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> dialect.jdbcUrl(def(Map.of("host", "h", "defaultSchema", bad)), policy), bad);
            // 提示不回显填写的值
            assertFalse(e.getMessage().contains(bad), e.getMessage());
        }
        for (String ok : List.of("APP", "app_1", "RPT$X", "_A#1", "A".repeat(128))) {
            assertTrue(dialect.jdbcUrl(def(Map.of("host", "h", "defaultSchema", ok)), policy)
                    .contains("&schema=" + ok + "&"), ok);
        }
    }

    @Test
    void pingUsesDual() {
        // 达梦手册里的单行查询都写 FROM DUAL，不依赖省略 FROM 的写法
        assertEquals("SELECT 1 FROM DUAL", dialect.pingSql());
    }

    @Test
    void hostIsRequired() {
        assertThrows(IllegalArgumentException.class,
                () -> dialect.jdbcUrl(def(Map.of("defaultSchema", "APP")), policy));
    }

    @Test
    void metadataSqlUsesAllViews() {
        for (String sql : List.of(dialect.listTablesSql(), dialect.describeColumnsSql(),
                dialect.describeIndexesSql(), dialect.tableCommentSql())) {
            // 模式名、表名都按参数绑定
            assertEquals(2, sql.chars().filter(c -> c == '?').count(), sql);
            SQLStatement stmt = SQLUtils.parseSingleStatement(sql, DbType.dm);
            SchemaStatVisitor visitor = SQLUtils.createSchemaStatVisitor(DbType.dm);
            stmt.accept(visitor);
            Set<String> tables = visitor.getTables().keySet().stream().map(TableStat.Name::getName)
                    .collect(Collectors.toSet());
            assertFalse(tables.isEmpty(), sql);
            assertTrue(tables.stream().allMatch(t -> t.toUpperCase().startsWith("ALL_")), tables::toString);
        }
    }

    @Test
    void a13MetadataNamesFoldLikeUnquotedIdentifiers() {
        // 不加引号的名字按达梦规则折成大写（只折 ASCII 字母，与护栏一致）；加双引号的原样保留（未在真实达梦上验证）
        assertEquals("HUB_IT", dialect.metadataName(" hub_it "));
        assertEquals("USER%", dialect.metadataName("user%"));
        assertEquals("MixedCase", dialect.metadataName("\"MixedCase\""));
        assertEquals("a\"b", dialect.metadataName("\"a\"\"b\""));
        assertEquals("ÄB", dialect.metadataName("Äb"));
        assertTrue(dialect.emptyMetadataHint().contains("大写"));
    }

    @Test
    void a6NoUnexplainableCodesBecausePrecheckUnsupported() {
        // 达梦不做预检，也没有能从驱动或文档确认的「无法解释」错误码
        assertEquals(Set.of(), dialect.unexplainableErrorCodes());
    }

    @Test
    void a7FetchedInBatchesSoCloseDoesNotDrain() {
        // 达梦按 fetchSize 分批取数，提前停止时照常关闭结果集（未在真实达梦上验证）
        assertFalse(dialect.drainsUnreadRowsOnClose());
    }

    @Test
    void fullScansNeverCalledBecausePrecheckUnsupported() throws SQLException {
        assertFalse(dialect.supportsPrecheck());
        assertEquals(List.of(), dialect.fullScans(null, "SELECT 1", List.of(), 1, 1, false));
    }

    @Test
    void resultsAreFetchedInBatches() {
        // 达梦驱动按 fetchSize 分批取数，正数即可避免一次读入整个结果集
        assertTrue(dialect.fetchSize() > 0);
    }

    @Test
    void statementTimeoutIsReportedAsTimeout() {
        // -7049 是驱动里的 EC_RN_STMT_TIMEOUT，驱动没给它登记 SQLState，落到默认的 22000
        // 交给句柄换成带超时秒数的统一提示
        Optional<RuntimeException> e = dialect.translate(new SQLException("语句执行超时", "22000", -7049));
        assertInstanceOf(StatementTimeoutSignal.class, e.orElseThrow());
        assertInstanceOf(StatementTimeoutSignal.class,
                dialect.translate(new SQLException("session request timeout", "22000", -608)).orElseThrow());
        assertInstanceOf(IllegalStateException.class,
                dialect.translate(new SQLException("session request timeout", "22000", -99999)).orElseThrow());
    }

    @Test
    void queryCausedErrorsPassThrough() {
        for (int code : new int[] {-2106, -2111, -5004, -6111}) {
            String message = "第1 行附近出现错误: 错误 " + code;
            RuntimeException e = dialect.translate(new SQLException(message, "22000", code)).orElseThrow();
            assertInstanceOf(ToolUserException.class, e);
            assertEquals(message, e.getMessage());
        }
    }

    @Test
    void unknownServerErrorsWithDefaultStateStayGeneric() {
        // 驱动对未登记的服务端错误码一律给 22000，通用规则会把它当数据错误透传，这里改走通用错误
        for (int code : new int[] {-6015, -2501, -9999}) {
            SQLException cause = new SQLException("用户名或密码错误 10.0.0.1", "22000", code);
            RuntimeException e = dialect.translate(cause).orElseThrow();
            assertFalse(e instanceof ToolUserException, e.getMessage());
            assertFalse(e.getMessage().contains("10.0.0.1"));
        }
    }

    @Test
    void errorsWithRegisteredStateUseGenericRules() {
        // 语法错误（42000）、权限和认证类（28000）、连接类（08xxx）照通用规则处理
        assertTrue(dialect.translate(new SQLException("语法分析出错", "42000", -2007)).isEmpty());
        assertTrue(dialect.translate(new SQLException("没有权限", "28000", -5504)).isEmpty());
        assertTrue(dialect.translate(new SQLException("网络通信异常", "08S01", 6001)).isEmpty());
        assertTrue(dialect.translate(new SQLException("除零错误", "22012", -6103)).isEmpty());
    }
}
