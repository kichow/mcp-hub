package com.mcphub.clickhouse;

import static com.mcphub.clickhouse.ClickHouseTestSupport.ACCESS;
import static com.mcphub.clickhouse.ClickHouseTestSupport.POLICY;
import static com.mcphub.clickhouse.ClickHouseTestSupport.def;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.DataPermission;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolUserException;
import com.mcphub.jdbc.CheckedSql;
import com.mcphub.jdbc.SchemaScope;
import com.mcphub.jdbc.SqlAccess;
import com.mcphub.jdbc.SqlGuard;
import com.mcphub.jdbc.StatementKind;
import com.mcphub.jdbc.StatementTimeoutSignal;
import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ClickHouseDialectTest {

    private final ClickHouseConnector connector = new ClickHouseConnector();
    private final ClickHouseDialect dialect = connector.dialect();
    private final SqlGuard guard = new SqlGuard(dialect);
    private final SchemaScope scope = new SchemaScope("Sales", Set.of("Sales", "sales"));

    private CheckedSql check(String sql) {
        return guard.check(sql, scope, POLICY, ACCESS);
    }

    @Test
    void readOnlyConnectionAndConfiguration() {
        connector.warmUp();
        assertEquals("clickhouse", connector.type());
        assertEquals("sql", connector.toolGroup());
        assertFalse(connector.supportsWrite());
        assertTrue(connector.schemaCaseSensitive());
        assertFalse(dialect.supportsPrecheck());
        var plain = def(Map.of("host", "ck", "defaultSchema", "Sales"), "secret");
        var secure = def(Map.of("host", "[::1]", "port", "8443", "tls", "true", "defaultSchema", "Sales"), "secret");
        assertTrue(dialect.jdbcUrl(plain, POLICY).startsWith("jdbc:clickhouse:http://ck:8123/Sales?ssl=false"));
        String url = dialect.jdbcUrl(secure, POLICY);
        assertTrue(url.startsWith("jdbc:clickhouse:https://[::1]:8443/Sales?ssl=true"));
        assertFalse(url.contains("secret"));
        assertTrue(url.contains("clickhouse_setting_readonly=1"));
        assertTrue(url.contains("socket_timeout=5000"));
        assertThrows(IllegalArgumentException.class, () -> dialect.jdbcUrl(plain, POLICY, true));
        assertEquals(Set.of("defaultSchema", "allowedSchemas"), connector.configFields().stream()
                .filter(f -> f.exposed()).map(f -> f.key()).collect(java.util.stream.Collectors.toSet()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"host=https://ck", "host=ck:8123", "port=0", "port=65536", "port=8123/else",
            "tls=maybe", "defaultSchema=", "defaultSchema=Sales?readonly=0", "defaultSchema=Sales/other",
            "defaultSchema=system", "allowedSchemas=Sales,INFORMATION_SCHEMA", "allowSystemSchemas=true"})
    void malformedSettingsFailBeforeConnecting(String assignment) {
        var config = new java.util.HashMap<>(Map.of("host", "ck", "defaultSchema", "Sales"));
        String[] pair = assignment.split("=", 2);
        config.put(pair[0], pair[1]);
        assertThrows(IllegalArgumentException.class, () -> connector.validateConfig(config));
    }

    @Test
    void limitsAndIntrospection() {
        var checked = check("SELECT id FROM Sales.orders FINAL PREWHERE id > ? ORDER BY id");
        assertTrue(checked.sql().contains("FINAL PREWHERE"));
        assertEquals(3, checked.limit());
        assertEquals(8, check("SELECT number FROM numbers(12) LIMIT 99").limit());
        assertFalse(check("SELECT 1 UNION ALL SELECT 2").limitInSql());
        assertEquals(StatementKind.SHOW, check("SHOW TABLES FROM Sales LIKE 'ord%'").kind());
        assertEquals(StatementKind.DESCRIBE, check("DESC TABLE Sales.orders").kind());
        assertEquals(StatementKind.DESCRIBE, check("DESCRIBE orders").kind());
        assertEquals(StatementKind.EXPLAIN, check("EXPLAIN SELECT id FROM Sales.orders").kind());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT countIf(id > 0) FROM orders", "SELECT 'SETTINGS FORMAT' AS label",
            "SELECT id FROM Sales.orders WHERE id IN (1,2,3)",
            "SELECT id FROM Sales.orders WHERE id IN (SELECT id FROM Sales.orders)",
            "SELECT id FROM orders FINAL PREWHERE id IN (1,2)",
            "WITH recent AS (SELECT id FROM orders) SELECT * FROM recent"
    })
    void acceptsBusinessQueries(String sql) {
        assertEquals(StatementKind.SELECT, check(sql).kind());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT * FROM sales.orders", "SELECT * FROM SALES.orders", "SHOW TABLES FROM sales", "SHOW DATABASES",
            "DESC sales.orders", "EXPLAIN SELECT * FROM sales.orders", "SELECT 1 UNION ALL SELECT id FROM sales.orders",
            "SELECT * FROM Sales.orders JOIN sales.orders USING (id)",
            "SELECT * FROM Sales.orders WHERE id IN (SELECT id FROM sales.orders)",
            "SELECT * FROM Sales.orders PREWHERE id IN (SELECT id FROM sales.orders)",
            "SELECT * FROM system.tables", "SELECT * FROM INFORMATION_SCHEMA.COLUMNS",
            "SELECT * FROM information_schema.tables", "SHOW CREATE TABLE Sales.orders", "SHOW USERS",
            "SHOW TABLES FROM Sales WHERE 1", "SELECT * FROM orders WHERE id IN sales.orders",
            "SELECT * FROM orders PREWHERE id IN sales.orders", "SELECT * FROM orders WHERE id NOT IN sales.orders",
            "SELECT * FROM orders SETTINGS max_threads=1", "SELECT 1 FORMAT JSON", "SELECT * FROM orders LIMIT 1 BY id",
            "SELECT * FROM otherFunction(1)", "SELECT * FROM remote('example.invalid', 'Sales', 'orders')",
            "SELECT * FROM url('http://example.invalid/', 'CSV')", "SELECT file('example')",
            "SELECT dictGet('test', 'name', 1)", "SELECT joinGet('test', 'name', 1)", "SELECT getMacro('shard')",
            "SELECT getSetting('max_threads')", "SELECT getSetting(?)", "SELECT sleep(1)",
            "SELECT 1; SELECT 2", "USE sales", "DROP TABLE Sales.orders",
            "INSERT INTO orders VALUES (1)", "ALTER TABLE orders ADD COLUMN n UInt32", "SET max_threads = 2"
    })
    void rejectsUnsupportedOrOutOfScopeQueries(String sql) {
        assertThrows(GuardRejectedException.class, () -> check(sql), sql);
    }

    @Test
    void enforcesDatasourceAndCallerScopesIndependently() {
        var one = new SchemaScope("Sales", Set.of("Sales"));
        var all = new SqlAccess(DataPermission.readOnly(), false);
        assertThrows(GuardRejectedException.class, () -> guard.check("SELECT * FROM sales.orders", one, POLICY, all));
        assertThrows(GuardRejectedException.class,
                () -> guard.check("SELECT * FROM orders", new SchemaScope("sales", Set.of()), POLICY, ACCESS));
        assertEquals(StatementKind.SHOW, guard.check("SHOW DATABASES", new SchemaScope("Sales", Set.of()),
                POLICY, all).kind());
    }

    @Test
    void hidesSqlAndCredentialsInDriverErrors() {
        var e = dialect.translate(new SQLException("user password SQL", "22000", 516)).orElseThrow();
        assertInstanceOf(ToolUserException.class, e);
        assertFalse(e.getMessage().contains("password"));
        assertInstanceOf(StatementTimeoutSignal.class, dialect.translate(new SQLException(new SocketTimeoutException()))
                .orElseThrow());
        assertInstanceOf(StatementTimeoutSignal.class, dialect.translate(new SQLException("timeout", "HY000", 159))
                .orElseThrow());
    }
}
