package com.mcphub.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.SQLTransientException;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class JdbcHandleTranslateTest {

    private final JdbcHandle handle = handle(e -> Optional.empty());

    // 只实现 translate 的方言，其余默认方法照常，抽象方法不会被调用
    private static JdbcHandle handle(Function<SQLException, Optional<RuntimeException>> translate) {
        InvocationHandler h = (proxy, method, args) -> {
            if (method.getName().equals("translate")) {
                return translate.apply((SQLException) args[0]);
            }
            if (method.isDefault()) {
                return InvocationHandler.invokeDefault(proxy, method, args);
            }
            throw new UnsupportedOperationException(method.getName());
        };
        SqlDialect dialect = (SqlDialect) Proxy.newProxyInstance(SqlDialect.class.getClassLoader(),
                new Class<?>[] {SqlDialect.class}, h);
        return new JdbcHandle(new HikariDataSource(), dialect,
                new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, 2000, 256 * 1024, true, List.of()),
                new SchemaScope(null, Set.of()));
    }

    private final Logger log = (Logger) LoggerFactory.getLogger(JdbcHandle.class);

    @BeforeEach
    void quiet() {
        // 本组包含大量预期的权限错误，避免重复打印告警。
        log.setLevel(Level.OFF);
    }

    @AfterEach
    void restore() {
        log.setLevel(null);
    }

    private void assertPassedThrough(String message, String state, int code) {
        RuntimeException e = handle.translate(new SQLException(message, state, code));
        assertInstanceOf(ToolUserException.class, e);
        assertEquals(message, e.getMessage());
    }

    private void assertGeneric(SQLException cause) {
        RuntimeException e = handle.translate(cause);
        assertFalse(e instanceof ToolUserException, e.getMessage());
        assertFalse(e.getMessage().contains(cause.getMessage()));
    }

    @Test
    void permissionErrorsHideOnlyTheAccount() {
        RuntimeException e = handle.translate(new SQLException(
                "SELECT command denied to user 'ro'@'10.1.2.3' for table 'orders'", "42000", 1142));
        assertInstanceOf(ToolUserException.class, e);
        assertEquals("SELECT command denied to user <已隐藏> for table 'orders'", e.getMessage());
        e = handle.translate(new SQLException("Access denied for user 'ro'@'%' to database 'invest'", "42000", 1044));
        assertEquals("Access denied for user <已隐藏> to database 'invest'", e.getMessage());
    }

    @Test
    void permissionCodesWithoutAccountFallBackToFixedText() {
        for (int code : new int[] {1044, 1142, 1143, 1370}) {
            RuntimeException e = handle.translate(new SQLException("denied", "42000", code));
            assertEquals(JdbcHandle.PERMISSION_DENIED, e.getMessage());
        }
    }

    @Test
    void accountPatternInAnyMessageIsHidden() {
        RuntimeException e = handle.translate(
                new SQLException("Something about 'ro'@'10.1.2.3' and 'x'@'y'", "HY000", 9999));
        assertInstanceOf(ToolUserException.class, e);
        assertEquals("Something about <已隐藏> and <已隐藏>", e.getMessage());
    }

    @Test
    void connectionAndAuthErrorsStayGeneric() {
        // 认证失败带账号和客户端地址，连接失败可能带地址，都不透传
        assertGeneric(new SQLException("Access denied for user 'ro'@'10.1.2.3' (using password: YES)", "28000", 1045));
        assertGeneric(new SQLException("Communications link failure to db.internal:3306", "08S01", 0));
        assertGeneric(new SQLTransientConnectionException("pool timeout", "08001", 0, new RuntimeException("x")));
        assertGeneric(new SQLTransientException("Deadlock found", "22001", 1213));
        assertGeneric(new SQLException("Unknown error", "HY000", 1105));
    }

    @Test
    void ordinarySyntaxErrorsStillPassThrough() {
        RuntimeException e = handle.translate(new SQLException("Unknown column 'x' in 'field list'", "42S22", 1054));
        assertTrue(e.getMessage().contains("Unknown column"));
        assertFalse(e.getMessage().contains("没有权限"));
    }

    @Test
    void queryCausedErrorsPassThrough() {
        // 占位符个数不对、子查询多行、数据越界
        assertPassedThrough("No value specified for parameter 1", "07001", 0);
        assertPassedThrough("Subquery returns more than 1 row", "21000", 1242);
        assertPassedThrough("BIGINT UNSIGNED value is out of range in '(1 - 2)'", "22003", 1690);
        // HY000 下只放行确认只涉及使用者 SQL 的错误码
        assertPassedThrough("Illegal mix of collations (utf8mb4_bin,IMPLICIT) and (utf8mb4_0900_ai_ci,IMPLICIT) "
                + "for operation '='", "HY000", 1267);
        assertPassedThrough("Invalid use of group function", "HY000", 1111);
        assertPassedThrough("Subquery returns more than 1 row", "HY000", 1242);
        assertPassedThrough("Out of range value", "HY000", 1690);
    }

    @Test
    void a4DriverValueConversionErrorIsUserError() {
        // Connector/J 取值转换失败（SQLState S1009，如非法日期转 Java 类型）只涉及查到的数据，原样返回
        assertPassedThrough("Zero date value prohibited", "S1009", 0);
    }

    @Test
    void serverExecutionTimeLimitIsReportedAsTimeout() {
        // 服务端按执行时间上限中断与驱动计时超时是同一件事，提示保持一致
        RuntimeException e = handle.translate(new SQLException(
                "Query execution was interrupted, maximum statement execution time exceeded", "HY000", 3024));
        assertInstanceOf(ToolUserException.class, e);
        assertTrue(e.getMessage().startsWith("查询超时（超过 "), e.getMessage());
    }

    @Test
    void poolWaitTimeoutIsBusy() {
        RuntimeException e = handle.translate(new SQLTransientConnectionException("Connection is not available"));
        assertEquals("数据源繁忙，请稍后重试", e.getMessage());
    }

    @Test
    void dialectAnswerComesBeforeGenericRules() {
        // 通用规则会透传 22000，方言判定为通用错误时以方言为准
        SQLException cause = new SQLException("unknown server error at 10.0.0.1", "22000", -9999);
        JdbcHandle h = handle(e -> Optional.of(new IllegalStateException("数据源执行失败", e)));
        RuntimeException e = h.translate(cause);
        assertFalse(e instanceof ToolUserException, e.getMessage());
        assertFalse(e.getMessage().contains("10.0.0.1"));
    }

    @Test
    void dialectPassThroughStillHidesAccount() {
        JdbcHandle h = handle(e -> Optional.of(new ToolUserException(e.getMessage())));
        RuntimeException e = h.translate(new SQLException("invalid table for 'ro'@'10.1.2.3'", "22000", -2106));
        assertInstanceOf(ToolUserException.class, e);
        assertEquals("invalid table for <已隐藏>", e.getMessage());
    }

    @Test
    void dialectTimeoutSignalGetsTheSameTimeoutText() {
        // 方言认出的服务端超时与驱动计时超时是同一件事，提示里同样带上超时秒数
        JdbcHandle h = handle(e -> Optional.of(new StatementTimeoutSignal()));
        RuntimeException e = h.translate(new SQLException("语句执行超时", "22000", -7049));
        assertInstanceOf(ToolUserException.class, e);
        assertEquals("查询超时（超过 10 秒），已中断", e.getMessage());
    }
}
