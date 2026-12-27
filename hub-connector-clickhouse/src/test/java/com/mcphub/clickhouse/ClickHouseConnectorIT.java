package com.mcphub.clickhouse;

import static com.mcphub.clickhouse.ClickHouseTestSupport.ACCESS;
import static com.mcphub.clickhouse.ClickHouseTestSupport.POLICY;
import static com.mcphub.clickhouse.ClickHouseTestSupport.SALES;
import static com.mcphub.clickhouse.ClickHouseTestSupport.def;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.ConnectorContractTest;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolUserException;
import com.mcphub.jdbc.SqlAccess;
import com.mcphub.jdbc.StatementTimeoutSignal;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** 在独立的真实 ClickHouse 中建两个仅大小写不同的库，并使用严格只读账号验证查询。 */
@Testcontainers
class ClickHouseConnectorIT extends ConnectorContractTest {

    private static final String PASSWORD = UUID.randomUUID().toString();
    private static final String READER_PASSWORD = UUID.randomUUID().toString();

    @Container
    static final GenericContainer<?> CK = new GenericContainer<>("clickhouse/clickhouse-server:25.8")
            .withEnv("CLICKHOUSE_USER", "fixture")
            .withEnv("CLICKHOUSE_PASSWORD", PASSWORD)
            .withEnv("CLICKHOUSE_DEFAULT_ACCESS_MANAGEMENT", "1")
            .withExposedPorts(8123)
            .waitingFor(Wait.forHttp("/ping").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(2)));

    @BeforeAll
    static void seed() throws Exception {
        var result = CK.execInContainer("clickhouse-client", "--user", "fixture", "--password", PASSWORD,
                "--multiquery", "--query", """
                        CREATE DATABASE Sales;
                        CREATE DATABASE sales;
                        CREATE DATABASE `订单库`;
                        CREATE TABLE `订单库`.`交易明细` (id UInt64) ENGINE = Memory;
                        INSERT INTO `订单库`.`交易明细` VALUES (123);
                        CREATE TABLE Sales.orders (
                          id UInt64 COMMENT '订单编号', email String, token String, amount Decimal(12, 3),
                          created DateTime64(3), tags Array(String), INDEX amount_idx amount TYPE minmax GRANULARITY 2
                        ) ENGINE = ReplacingMergeTree ORDER BY id COMMENT '订单';
                        INSERT INTO Sales.orders SELECT number, 'tester@example.org', 'sensitive',
                          toDecimal64(12, 3), toDateTime64('2026-01-01 09:00:00.123', 3), ['a', 'b']
                          FROM numbers(20);
                        CREATE TABLE sales.orders (id UInt64) ENGINE = Memory;
                        INSERT INTO sales.orders VALUES (999);
                        CREATE USER reader IDENTIFIED BY '%s' SETTINGS readonly=1;
                        GRANT SELECT ON Sales.* TO reader;
                        """.formatted(READER_PASSWORD));
        assertEquals(0, result.getExitCode(), "构造 ClickHouse 测试数据失败");
    }

    @Override
    protected ClickHouseConnector connector() {
        return new ClickHouseConnector();
    }

    private DatasourceDef source(String user, String allowed) {
        return def(Map.of("host", CK.getHost(), "port", CK.getMappedPort(8123).toString(),
                "username", user, "defaultSchema", "Sales", "allowedSchemas", allowed),
                "reader".equals(user) ? READER_PASSWORD : PASSWORD);
    }

    @Override
    protected DatasourceDef reachableDef() {
        return source("reader", "Sales");
    }

    @Override
    protected DatasourceDef unreachableDef() {
        return def(Map.of("host", "127.0.0.1", "port", "1", "username", "reader", "defaultSchema", "Sales"),
                READER_PASSWORD);
    }

    @Test
    void unicodeDatabaseIsTheActualDefaultAndRetainsItsSpelling() {
        var config = new java.util.HashMap<>(source("fixture", "订单库").config());
        config.put("defaultSchema", "订单库");
        connector().validateConfig(config);
        var all = new SqlAccess(DataPermission.readOnly(), false);
        try (var h = connector().open(def(config, PASSWORD), POLICY)) {
            assertEquals(List.of("订单库"), h.schemas());
            assertEquals("交易明细", h.listTables(null, null, all.permission()).rows().getFirst().getFirst());
            var row = h.query("SELECT currentDatabase(), id FROM `交易明细`", List.of(), all).rows().getFirst();
            assertEquals("订单库", row.get(0));
            assertEquals(123, ((Number) row.get(1)).intValue());
        }
    }

    @Test
    void connectionInitRejectsDifferentDatabaseOrMissingReadonly() throws SQLException {
        var dialect = connector().dialect();
        var source = source("fixture", "Sales");
        String init = dialect.readConnectionInitSql(source);
        String url = dialect.jdbcUrl(source, POLICY);
        for (String mismatch : List.of(url.replace("Sales", "sales"), url.replace("&clickhouse_setting_readonly=1", ""))) {
            try (var c = DriverManager.getConnection(mismatch, "fixture", PASSWORD);
                 var statement = c.createStatement()) {
                var error = assertThrows(SQLException.class, () -> statement.execute(init));
                assertTrue(error.getMessage().contains("database or readonly setting mismatch"));
            }
        }
    }

    @Test
    void strictAccountSupportsClientSideQueryTimeout() throws SQLException {
        var dialect = connector().dialect();
        // 只在隔离库用驱动直接模拟慢查询。平台的查询护栏始终拒绝 sleep。
        try (var c = DriverManager.getConnection(dialect.jdbcUrl(reachableDef(), POLICY), "reader", READER_PASSWORD);
             var statement = c.createStatement()) {
            statement.setQueryTimeout(1);
            var error = assertThrows(SQLException.class, () -> statement.executeQuery("SELECT sleep(2)"));
            assertTrue(dialect.translate(error).orElseThrow() instanceof StatementTimeoutSignal);
        }
    }

    @Test
    void restrictedAccountReadsMetadataWithoutDirectSystemAccess() {
        try (var h = connector().open(reachableDef(), POLICY)) {
            assertEquals(List.of("Sales"), h.schemas());
            var tables = h.listTables(null, "ord%", SALES);
            assertEquals(1, tables.rows().size());
            assertEquals(List.of("orders", "ReplacingMergeTree", "订单"), tables.rows().getFirst().subList(0, 3));
            assertTrue(h.listTables("Sales", "ORD%", SALES).rows().isEmpty());
            var description = h.describe("Sales.orders", SALES);
            assertEquals("订单", description.comment());
            assertEquals(6, description.columns().rows().size());
            assertEquals(List.of("id", "UInt64", "订单编号"), description.columns().rows().getFirst().subList(0, 3));
            assertEquals(List.of("ReplacingMergeTree", "id", "id"), description.indexes().rows().getFirst().subList(0, 3));
            assertTrue(description.indexes().warnings().getFirst().contains("跳数索引"));
            assertThrows(ToolUserException.class, () -> h.describe("ORDERS", SALES));
            assertThrows(GuardRejectedException.class, () -> h.query("SELECT name FROM system.tables", List.of(), ACCESS));
            assertThrows(GuardRejectedException.class, () -> h.listTables("system", null, SALES));
        }
    }

    @Test
    void authorizedMetadataIncludesDataSkippingIndexes() {
        try (var h = connector().open(source("fixture", "Sales"), POLICY)) {
            var indexes = h.describe("Sales.orders", SALES).indexes();
            assertTrue(indexes.warnings().isEmpty());
            assertEquals(List.of("amount_idx", "minmax", "amount"), indexes.rows().getFirst().subList(5, 8));
            assertEquals(2, ((Number) indexes.rows().getFirst().get(8)).intValue());
        }
    }

    @Test
    void bindsParametersAndPreservesClickHouseValues() {
        try (var h = connector().open(reachableDef(), POLICY)) {
            var rows = h.query("SELECT id, email, token, amount, created, tags FROM orders FINAL PREWHERE id = ?",
                    List.of(2), ACCESS).rows();
            assertEquals(1, rows.size());
            var row = rows.getFirst();
            assertEquals(2, ((Number) row.getFirst()).intValue());
            assertEquals("***@example.org", row.get(1));
            assertFalse(row.get(2).toString().contains("sensitive"));
            assertEquals("12.000", row.get(3));
            assertTrue(row.get(4).toString().endsWith(".123"));
            assertEquals("[\"a\",\"b\"]", row.get(5));
            String literal = "O'Brien ? 中文";
            assertEquals(literal, h.query("SELECT ? AS value", List.of(literal), ACCESS).rows().getFirst().getFirst());
            var count = h.query("SELECT countIf(id >= ?) FROM orders", List.of(18), ACCESS);
            assertEquals(2, ((Number) count.rows().getFirst().getFirst()).intValue());
        }
    }

    @Test
    void masksSimpleAliasesEvenWhenJdbcOnlyReturnsLabels() {
        try (var h = connector().open(reachableDef(), POLICY)) {
            var row = h.query("SELECT o.email AS contact, o.token AS ref, o.token AS email "
                    + "FROM orders o LIMIT 1", List.of(), ACCESS).rows().getFirst();
            assertEquals(List.of("***@example.org", "******", "******"), row);
        }
    }

    @Test
    void structuredTypesAndUInt64KeepPrecision() {
        try (var h = connector().open(reachableDef(), POLICY)) {
            var row = h.query("SELECT tuple('order', 2) AS t, map('key', 3) AS m, "
                    + "toUInt64('18446744073709551615') AS big", List.of(), ACCESS).rows().getFirst();
            assertEquals(List.of("[\"order\",2]", "{\"key\":3}", "18446744073709551615"), row);
        }
    }

    @Test
    void largeArraysAreTruncatedAndMaskedOncePerColumn() {
        try (var h = connector().open(reachableDef(), POLICY)) {
            var result = h.query("SELECT arrayWithConstant(10000, toInt32(0)) AS items, "
                    + "arrayWithConstant(100, 'secret') AS token FROM numbers(2)", List.of(), ACCESS);
            var row = List.of("[" + "0,".repeat(63) + "0…(共 20001 字符)", "******");
            assertEquals(List.of(row, row), result.rows());
            assertFalse(result.truncated());
            assertEquals(2, result.warnings().size());
            assertTrue(result.warnings().getFirst().contains("列 items 的值超过 128"));
            assertTrue(result.warnings().getLast().contains("列 token 的值超过 128"));
        }
    }

    @Test
    void supportsShowDescribeAndExplain() {
        try (var h = connector().open(reachableDef(), POLICY)) {
            assertEquals(List.of(List.of("orders")),
                    h.query("SHOW TABLES FROM Sales LIKE 'ord%'", List.of(), ACCESS).rows());
            assertEquals("id", h.query("DESC TABLE Sales.orders", List.of(), ACCESS).rows().getFirst().getFirst());
            assertFalse(h.explain("SELECT id FROM orders WHERE id = 1", SALES).rows().isEmpty());
        }
    }

    @Test
    void limitsOrdinaryAndSetQueries() {
        try (var h = connector().open(reachableDef(), POLICY)) {
            var rows = h.query("SELECT id FROM orders ORDER BY id", List.of(), ACCESS);
            assertEquals(3, rows.rows().size());
            assertTrue(rows.truncated());
            assertEquals(8, h.query("SELECT number FROM numbers(50) LIMIT 1000", List.of(), ACCESS).rows().size());
            assertEquals(3, h.query("SELECT id FROM orders UNION ALL SELECT id FROM orders", List.of(), ACCESS)
                    .rows().size());
            var longValue = h.query("SELECT repeat('a', 300) AS content", List.of(), ACCESS);
            assertFalse(longValue.warnings().isEmpty());
        }
    }

    @Test
    void privilegedAccountStillUsesServerReadonlyAndExactDatabaseScopes() {
        try (var h = connector().open(source("fixture", "Sales,sales"), POLICY)) {
            assertEquals(List.of("Sales", "sales"), h.schemas());
            var flag = h.query("SELECT getSetting('readonly')", List.of(), ACCESS).rows().getFirst().getFirst();
            assertEquals(1, ((Number) flag).intValue());
            assertThrows(GuardRejectedException.class, () -> h.query("SELECT id FROM sales.orders", List.of(), ACCESS));
            assertThrows(GuardRejectedException.class, () -> h.describe("sales.orders", SALES));
            assertThrows(GuardRejectedException.class, () -> h.listTables("sales", null, SALES));
            var lower = new SqlAccess(new DataPermission(DataPermission.READ_STATEMENTS, Set.of("sales"), Set.of(), false),
                    false);
            assertEquals("Memory", h.describe("sales.orders", lower.permission()).indexes().rows().getFirst().getFirst());
            assertThrows(GuardRejectedException.class, () -> h.query("SELECT id FROM orders", List.of(), lower));
            assertEquals(999, ((Number) h.query("SELECT id FROM sales.orders", List.of(), lower)
                    .rows().getFirst().getFirst()).intValue());
            var write = new SqlAccess(new DataPermission(Set.of("INSERT"), Set.of("Sales"), Set.of("Sales"), true), true);
            assertThrows(ToolUserException.class, () -> h.execute("INSERT INTO orders (id) VALUES (999)", List.of(), write));
            assertThrows(GuardRejectedException.class, () -> h.query("DELETE FROM orders WHERE id = 1", List.of(), write));
        }
        try (var h = connector().open(source("fixture", "Sales"), POLICY)) {
            assertEquals(List.of("Sales"), h.schemas());
            assertThrows(GuardRejectedException.class, () -> h.describe("sales.orders", DataPermission.readOnly()));
        }
    }

    @Test
    void parameterArityErrorsAreSafeAndDoNotBreakThePool() {
        try (var h = connector().open(reachableDef(), POLICY)) {
            for (var values : List.<List<Object>>of(List.of(), List.of("private", "unexpected"))) {
                var error = assertThrows(ToolUserException.class,
                        () -> h.query("SELECT ? AS x, '?' AS y", values, ACCESS));
                assertEquals("SQL 有 1 个占位符，params 提供了 " + values.size() + " 个参数", error.getMessage());
            }
            assertEquals(List.of("ok", "?"), h.query("SELECT ? AS x, '?' AS y", List.of("ok"), ACCESS)
                    .rows().getFirst());
        }
    }

    @Test
    void serverErrorsDoNotEchoSqlOrBoundValues() {
        try (var h = connector().open(reachableDef(), POLICY)) {
            var error = assertThrows(ToolUserException.class,
                    () -> h.query("SELECT missing FROM orders WHERE email = ?", List.of("test-secret"), ACCESS));
            assertTrue(error.getMessage().contains("47"), error.getMessage());
            assertFalse(error.getMessage().contains("test-secret"));
            assertFalse(error.getMessage().contains("missing"));
        }
    }
}
