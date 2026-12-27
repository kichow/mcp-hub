package com.mcphub.mysql;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import com.mcphub.jdbc.JdbcHandle;
import com.mcphub.jdbc.QueryResult;
import com.mcphub.jdbc.SqlAccess;
import com.mcphub.jdbc.TableDescription;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class MySqlConnectorIT {

    // 只读调用方：只能用读类语句，不限库
    private static final SqlAccess READ = new SqlAccess(DataPermission.readOnly(), false);

    private JdbcHandle handle;

    private JdbcHandle open(Env env, GuardOverrides overrides, Map<String, String> extraConfig) {
        DatasourceDef def = TestMysql.def(env, extraConfig);
        GuardPolicy policy = TestMysql.policy(def, overrides);
        handle = new MySqlConnector().open(def, policy);
        return handle;
    }

    private JdbcHandle openLimited(int maxChars, int maxBytes) {
        var policy = new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, maxChars, maxBytes, true,
                TestMysql.DEFAULTS.maskRules());
        return new MySqlConnector().open(TestMysql.def(Env.TEST, Map.of()), policy);
    }

    @AfterEach
    void closeHandle() {
        if (handle != null) {
            handle.close();
        }
    }

    @Test
    void systemSchemaReadableOnlyWithBothSwitches() {
        String sql = "SELECT COUNT(*) AS n FROM performance_schema.threads";
        SqlAccess sys = new SqlAccess(new DataPermission(DataPermission.READ_STATEMENTS, java.util.Set.of(),
                java.util.Set.of(), false, true), false);
        // 数据源没开启：拒绝
        assertThrows(GuardRejectedException.class,
                () -> open(Env.TEST, GuardOverrides.none(), Map.of()).query(sql, List.of(), sys));
        handle.close();
        handle = null;
        var h = open(Env.TEST, GuardOverrides.none(), Map.of("allowSystemSchemas", "true"));
        // 数据源开启、个人没勾：拒绝
        assertThrows(GuardRejectedException.class, () -> h.query(sql, List.of(), READ));
        // 两个都开：真实执行
        QueryResult r = h.query(sql, List.of(), sys);
        assertEquals(1, r.rows().size());
        // 看结构的工具同样放行
        assertFalse(h.listTables("sys", null, sys.permission()).rows().isEmpty());
    }

    @Test
    void metadataFilteredByReadableSchemas() {
        TestMysql.exec("CREATE DATABASE IF NOT EXISTS mf_secret",
                "CREATE TABLE IF NOT EXISTS mf_secret.salary (id int PRIMARY KEY, amount int)",
                "CREATE TABLE IF NOT EXISTS app.mf_parent (id int PRIMARY KEY)",
                "CREATE TABLE IF NOT EXISTS app.mf_child (id int PRIMARY KEY, pid int, "
                        + "FOREIGN KEY (pid) REFERENCES app.mf_parent (id))");
        var h = open(Env.TEST, GuardOverrides.none(), Map.of());
        SqlAccess appOnly = new SqlAccess(new DataPermission(DataPermission.READ_STATEMENTS, java.util.Set.of("app"),
                java.util.Set.of(), false), false);
        // 受限：只看到 app 和 information_schema
        var schemas = h.query("SELECT DISTINCT table_schema FROM information_schema.tables", List.of(), appOnly);
        assertEquals(java.util.Set.of("app", "information_schema"),
                schemas.rows().stream().map(r -> String.valueOf(r.get(0)).toLowerCase()).collect(
                        java.util.stream.Collectors.toSet()));
        var schemata = h.query("SELECT schema_name FROM information_schema.schemata ORDER BY 1", List.of(), appOnly);
        assertEquals(List.of(List.of("app"), List.of("information_schema")), schemata.rows());
        assertTrue(h.query("SELECT column_name FROM information_schema.columns WHERE table_schema = 'mf_secret'",
                List.of(), appOnly).rows().isEmpty());
        // 多个库名列、JOIN 和子查询真实可执行
        var fk = h.query("SELECT k.table_name, k.referenced_table_name FROM information_schema.key_column_usage k "
                + "JOIN information_schema.tables t ON t.table_schema = k.table_schema AND t.table_name = k.table_name "
                + "WHERE k.referenced_table_name IS NOT NULL AND k.table_schema IN "
                + "(SELECT schema_name FROM information_schema.schemata)", List.of(), appOnly);
        assertTrue(fk.rows().contains(List.of("mf_child", "mf_parent")), fk.rows().toString());
        // 外层条件只作用在过滤后的行上：靠报错不能探出隐藏的库名
        var err = assertThrows(RuntimeException.class, () -> h.query(
                "SELECT 1 FROM information_schema.schemata WHERE UUID_TO_BIN(schema_name)", List.of(), appOnly));
        assertFalse(String.valueOf(err.getMessage()).contains("mf_secret"), err.getMessage());
        assertEquals(List.of(List.of(0L)), h.query("SELECT COUNT(*) FROM information_schema.schemata "
                + "WHERE IF(schema_name LIKE 'mf\\_%', EXP(1000), 0)", List.of(), appOnly).rows());
        // 每张登记的元数据表在受限时都能执行（过滤列都存在）
        for (String table : new MySqlDialect().metadataSchemaColumns().keySet()) {
            assertDoesNotThrow(() -> h.query("SELECT COUNT(*) FROM information_schema." + table, List.of(), appOnly),
                    table);
        }
        // 不受限：能看到 mf_secret
        assertFalse(h.query("SELECT 1 FROM information_schema.tables WHERE table_schema = 'mf_secret'", List.of(), READ)
                .rows().isEmpty());
    }

    @Test
    void queryReturnsMaskedRows() {
        var r = open(Env.TEST, GuardOverrides.none(), Map.of()).query("SELECT id, phone FROM users", List.of(), READ);
        assertEquals(3, r.rows().size());
        assertEquals("138****5678", r.rows().get(0).get(1));
        assertEquals(List.of("id", "phone"), r.columns().stream().map(c -> c.name()).toList());
    }

    @Test
    void maskedPhoneDoesNotIncludeTheTruncationLength() {
        for (int chars : List.of(9, 10, 11)) {
            try (var h = openLimited(chars, 2048)) {
                var result = h.query("SELECT phone AS p FROM users WHERE id = 1", List.of(), READ);
                assertEquals(List.of(List.of("138****5678")), result.rows());
            }
        }
    }

    @Test
    void numericPhoneColumnsUseTheOriginalIntegerDigits() {
        TestMysql.exec("CREATE TABLE IF NOT EXISTS app.numeric_contacts (id int PRIMARY KEY, phone DOUBLE, "
                        + "mobile DECIMAL(13, 2), phone_approx FLOAT)",
                "REPLACE INTO app.numeric_contacts VALUES (1, 13812345678, 13812345678.00, 13812345678)");
        for (int chars : List.of(9, 2000)) {
            try (var h = openLimited(chars, 2048)) {
                var result = h.query("SELECT phone AS p, mobile AS m, phone_approx AS f FROM numeric_contacts",
                        List.of(), READ);
                assertEquals(List.of(List.of("138****5678", "138****5678", "******")), result.rows());
            }
        }
    }

    @Test
    void escapedNewlinesAreBudgetedAsReturnedJson() {
        String sql = "SELECT REPEAT(CHAR(10 USING utf8mb4), 2000) AS v FROM big LIMIT 100";
        try (var h = openLimited(2000, 2048)) {
            var error = assertThrows(ToolUserException.class, () -> h.query(sql, List.of(), READ));
            assertTrue(error.getMessage().contains("字节上限"), error.getMessage());
            assertEquals(1, h.query("SELECT 1", List.of(), READ).rows().size());
        }
        try (var h = openLimited(2000, 256 * 1024)) {
            QueryResult result = h.query(sql, List.of(), READ);
            assertEquals(65, result.rows().size());
            assertEquals("\n".repeat(2000), result.rows().getFirst().getFirst());
            assertTrue(result.truncated());
            assertTrue(new JsonMapper().writeValueAsBytes(result).length <= 256 * 1024);
        }
    }

    @Test
    void describeCanReadIndexesAfterTheColumnStreamIsAborted() {
        StringBuilder ddl = new StringBuilder("CREATE TABLE IF NOT EXISTS app.wide_budget (id int PRIMARY KEY");
        for (int i = 0; i < 20; i++) {
            ddl.append(", c").append(i).append(" int COMMENT '").append("中".repeat(100)).append("'");
        }
        TestMysql.exec(ddl.append(") COMMENT='宽表'").toString());
        try (var h = openLimited(2000, 2048)) {
            var description = h.describe("wide_budget", READ.permission());
            assertTrue(description.columns().truncated());
            assertFalse(description.columns().rows().isEmpty());
            assertEquals("宽表", description.comment());
            assertEquals("PRIMARY", description.indexes().rows().getFirst().getFirst());
            assertTrue(new JsonMapper().writeValueAsBytes(description).length <= 2048);
            assertEquals(1, h.query("SELECT 1", List.of(), READ).rows().size());
        }
    }

    @Test
    void aliasDoesNotBypassMasking() {
        var r = open(Env.TEST, GuardOverrides.none(), Map.of()).query("SELECT phone AS p FROM users WHERE id = 1",
                List.of(), READ);
        assertEquals("p", r.columns().get(0).name());
        assertEquals("138****5678", r.rows().get(0).get(0));
    }

    @Test
    void paramsBind() {
        assertEquals(1, open(Env.TEST, GuardOverrides.none(), Map.of())
                .query("SELECT * FROM users WHERE id = ?", List.of(1), READ).rows().size());
    }

    @Test
    void serverEnforcesExecutionTime() {
        // 服务端按超时设置执行时间上限，逐行读取期间驱动不再计时时由它兜底
        var h = open(Env.PRE, new GuardOverrides(null, null, 3, null, null, null, null), Map.of());
        assertEquals(List.of(3000L), h.query("SELECT @@max_execution_time AS t", List.of(), READ).rows().get(0).stream()
                .map(v -> ((Number) v).longValue()).toList());
    }

    @Test
    void slowStreamedQueryStopsNearTimeout() {
        // 每行很大且逐行慢慢算出：第一批数据很快到达，之后驱动不再计时；没有服务端上限时会持续数分钟
        var h = open(Env.PRE, new GuardOverrides(null, 10000, 1, null, null, null, null), Map.of());
        String sql = "SELECT REPEAT('x', 20000) AS pad, (SELECT COUNT(*) FROM big b WHERE b.v = a.v) AS c "
                + "FROM big a LIMIT 10000";
        assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
            try {
                // 读到总量上限后提前停止：剩余行在收尾时被服务端中断，已拿到的结果照常返回
                assertTrue(h.query(sql, List.of(), READ).truncated());
            } catch (ToolUserException e) {
                // 在读满上限前就被服务端中断，同样是正常结束
                assertFalse(e.getMessage().isBlank());
            }
        });
        // 被中断的连接不再复用，之后的查询照常可用
        for (int i = 0; i < 6; i++) {
            assertEquals(1, h.query("SELECT 1", List.of(), READ).rows().size());
        }
    }

    @Test
    void timeoutInterruptsAndReturnsConnection() {
        var h = open(Env.PRE, new GuardOverrides(null, null, 1, null, null, null, null), Map.of());
        var e = assertThrows(ToolUserException.class,
                () -> h.query("SELECT COUNT(*) FROM big a, big b WHERE a.v + b.v = 7", List.of(), READ));
        assertTrue(e.getMessage().contains("超时"), e.getMessage());
        // 池只有 5 个连接，连续成功超过 5 次说明超时的连接已经归还
        for (int i = 0; i < 6; i++) {
            assertEquals(1, h.query("SELECT 1", List.of(), READ).rows().size());
        }
    }

    @Test
    void prodPrecheckRejectsFullScan() {
        var h = open(Env.PROD, GuardOverrides.none(), Map.of());
        var e = assertThrows(GuardRejectedException.class, () -> h.query("SELECT COUNT(*) FROM big", List.of(), READ));
        assertEquals("FULL_SCAN", e.rule());
        assertTrue(e.getMessage().contains("big"), e.getMessage());
        assertTrue(e.getMessage().matches(".*约 \\d+ 行.*"), e.getMessage());
    }

    @Test
    void prodPrecheckRejectsUnindexedFilter() {
        var h = open(Env.PROD, GuardOverrides.none(), Map.of());
        var e = assertThrows(GuardRejectedException.class, () -> h.query("SELECT * FROM big WHERE v = 3",
                List.of(), READ));
        assertEquals("FULL_SCAN", e.rule());
    }

    @Test
    void prodSampleScanAllowed() {
        assertEquals(10, open(Env.PROD, GuardOverrides.none(), Map.of())
                .query("SELECT * FROM big LIMIT 10", List.of(), READ).rows().size());
    }

    @Test
    void warnModeAddsWarning() {
        var r = open(Env.TEST, TestMysql.precheck(PrecheckMode.WARN), Map.of())
                .query("SELECT COUNT(*) FROM big", List.of(), READ);
        assertFalse(r.warnings().isEmpty());
        assertEquals(1, r.rows().size());
    }

    @Test
    void readOnlyConnection() {
        var r = open(Env.TEST, GuardOverrides.none(), Map.of()).query("SELECT @@transaction_read_only",
                List.of(), READ);
        assertEquals(1L, ((Number) r.rows().get(0).get(0)).longValue());
    }

    @Test
    void autoLimitIsReported() {
        var r = open(Env.TEST, new GuardOverrides(2, null, null, null, null, null, null), Map.of())
                .query("SELECT * FROM users", List.of(), READ);
        assertEquals(2, r.rows().size());
        assertTrue(r.truncated());
    }

    @Test
    void listTablesAndDescribe() {
        var h = open(Env.TEST, GuardOverrides.none(), Map.of());
        QueryResult tables = h.listTables("app", "us%", READ.permission());
        assertEquals(1, tables.rows().size());
        assertEquals("users", tables.rows().get(0).get(0));
        assertEquals("用户表", tables.rows().get(0).get(2));
        TableDescription d = h.describe("users", READ.permission());
        assertEquals("app", d.schema());
        assertEquals("用户表", d.comment());
        assertTrue(d.columns().rows().stream().anyMatch(row -> "phone".equals(row.get(0))));
        assertTrue(d.indexes().rows().stream().anyMatch(row -> "PRIMARY".equals(row.get(0))));
        assertEquals("users", h.describe("app.users", READ.permission()).table());
    }

    @Test
    void describeMissingTableIsUserError() {
        var h = open(Env.TEST, GuardOverrides.none(), Map.of());
        assertThrows(ToolUserException.class, () -> h.describe("nope", READ.permission()));
    }

    @Test
    void listTablesOutsideScopeDenied() {
        var h = open(Env.TEST, GuardOverrides.none(), Map.of("allowedSchemas", "app"));
        var e = assertThrows(GuardRejectedException.class, () -> h.listTables("mysql", null, READ.permission()));
        assertEquals("SCHEMA_DENIED", e.rule());
        assertThrows(GuardRejectedException.class, () -> h.describe("invest.users", READ.permission()));
    }

    @Test
    void explainReturnsPlan() {
        var r = open(Env.TEST, GuardOverrides.none(), Map.of()).explain("SELECT * FROM users WHERE id = 1",
                READ.permission());
        assertFalse(r.rows().isEmpty());
    }

    @Test
    void syntaxErrorPassedThrough() {
        var h = open(Env.TEST, GuardOverrides.none(), Map.of());
        var e = assertThrows(ToolUserException.class, () -> h.query("SELECT nope FROM users", List.of(), READ));
        assertTrue(e.getMessage().contains("Unknown column"), e.getMessage());
    }

    @Test
    void queryCausedErrorsPassedThrough() {
        var h = open(Env.TEST, GuardOverrides.none(), Map.of());
        // 子查询返回多行（SQLState 21000）对模型有用，原样返回
        var e = assertThrows(ToolUserException.class, () -> h.query("SELECT (SELECT id FROM users) AS v",
                List.of(), READ));
        assertTrue(e.getMessage().contains("more than 1 row"), e.getMessage());
        // 带占位符却没给参数（SQLState 07001）
        var p = assertThrows(ToolUserException.class,
                () -> h.explain("SELECT * FROM users WHERE id = ?", READ.permission()));
        assertTrue(p.getMessage().contains("parameter"), p.getMessage());
    }

    @Test
    void largeStreamedResultIsCutByTotalSize() {
        // 大结果逐行读取，超过总量上限后不再保留并标注截断
        var h = open(Env.TEST, new GuardOverrides(null, 10000, null, null, null, null, null), Map.of());
        var r = h.query("SELECT id, REPEAT('x', 1000) AS pad FROM big LIMIT 10000", List.of(), READ);
        assertTrue(r.truncated());
        assertTrue(r.rows().size() < 300, String.valueOf(r.rows().size()));
        // 提前停止后连接照常可用
        assertEquals(1, h.query("SELECT 1", List.of(), READ).rows().size());
    }

    @Test
    void a1TinyIntOneAndYearKeepTheirValues() {
        TestMysql.exec("CREATE TABLE IF NOT EXISTS app.a1_types (id int PRIMARY KEY, flag tinyint(1), y year)",
                "REPLACE INTO app.a1_types VALUES (1, 5, 2026)");
        var r = open(Env.TEST, GuardOverrides.none(), Map.of()).query("SELECT flag, y FROM a1_types", List.of(), READ);
        // tinyint(1) 存 5 原样返回 5，不被当成布尔 true
        assertEquals(5L, ((Number) r.rows().get(0).get(0)).longValue());
        // YEAR 返回年份，不被转成 2026-01-01
        assertEquals("2026", String.valueOf(r.rows().get(0).get(1)));
    }

    @Test
    void a4TemporalValuesKeepServerText() {
        TestMysql.exec("SET SESSION sql_mode = ''",
                "CREATE TABLE IF NOT EXISTS app.a4_times (id int PRIMARY KEY, d date, dt datetime, t time, y year)",
                "REPLACE INTO app.a4_times VALUES (1, '0000-00-00', '2026-00-15 10:00:00', '49:00:00', 2026),"
                        + " (2, '2026-00-15', '0000-00-00 00:00:00', '-01:00:00', 0)");
        var r = open(Env.TEST, GuardOverrides.none(), Map.of())
                .query("SELECT d, dt, t, y FROM a4_times ORDER BY id", List.of(), READ);
        // 零日期、月份为 0 的日期、超过 24 小时和负数的 TIME 都按服务端原文返回
        assertEquals(List.of("0000-00-00", "2026-00-15 10:00:00", "49:00:00", "2026"), r.rows().get(0));
        // 驱动把 YEAR 的零值按数值解出，getString 得到 "0"（服务端文本是 0000）
        assertEquals(List.of("2026-00-15", "0000-00-00 00:00:00", "-01:00:00", "0"), r.rows().get(1));
    }

    @Test
    void a9BitColumnsAreNumbers() {
        TestMysql.exec("CREATE TABLE IF NOT EXISTS app.a9_bits (id int PRIMARY KEY, b8 bit(8), b1 bit(1), b64 bit(64))",
                "REPLACE INTO app.a9_bits VALUES (1, b'101', b'1', ~0), (2, 0, b'0', NULL)");
        var r = open(Env.TEST, GuardOverrides.none(), Map.of())
                .query("SELECT b8, b1, b64 FROM a9_bits ORDER BY id", List.of(), READ);
        assertEquals(java.util.Arrays.asList(5L, 1L, "18446744073709551615"), r.rows().get(0));
        assertEquals(java.util.Arrays.asList(0L, 0L, null), r.rows().get(1));
    }

    @Test
    void a11LongFieldWarnsAndShowCreateTableIsWhole() {
        StringBuilder ddl = new StringBuilder("CREATE TABLE IF NOT EXISTS app.a11_wide (id int PRIMARY KEY");
        for (int i = 0; i < 40; i++) {
            ddl.append(", c").append(i).append(" int COMMENT '").append("说明".repeat(30)).append('\'');
        }
        TestMysql.exec(ddl.append(')').toString());
        var h = open(Env.TEST, GuardOverrides.none(), Map.of());
        // SHOW CREATE TABLE 的建表语句只受总量上限约束，不按单字段长度截断
        String created = String.valueOf(h.query("SHOW CREATE TABLE a11_wide", List.of(), READ).rows().get(0).get(1));
        assertTrue(created.length() > 2000 && created.contains("`c39`") && !created.contains("…(共"),
                created.substring(created.length() - 50));
        // 普通查询的长字段截断时给出提示，同一列只提示一次
        var r = h.query("SELECT REPEAT('x', 3000) AS body FROM users", List.of(), READ);
        assertTrue(String.valueOf(r.rows().get(0).get(0)).endsWith("…(共 3000 字符)"));
        assertEquals(1, r.warnings().size(), r.warnings().toString());
        assertTrue(r.warnings().get(0).contains("body"), r.warnings().get(0));
    }

    @Test
    void a2HugeTextIsNotMaterialized() throws Exception {
        TestMysql.exec("CREATE TABLE IF NOT EXISTS app.a2_big (id int PRIMARY KEY, body longtext)",
                "REPLACE INTO app.a2_big VALUES (1, REPEAT('中', 20 * 1024 * 1024))");
        try {
            var h = open(Env.TEST, GuardOverrides.none(), Map.of());
            String sql = "SELECT body FROM a2_big WHERE id = 1";
            DatasourceDef def = TestMysql.def(Env.TEST, Map.of());
            String url = new MySqlDialect().jdbcUrl(def, TestMysql.policy(def, GuardOverrides.none()));
            try (var conn = java.sql.DriverManager.getConnection(url, "root", TestMysql.CONTAINER.getPassword())) {
                // 先各跑一次，排除类加载
                rawRead(conn, sql);
                Object value = h.query(sql, List.of(), READ).rows().get(0).get(0);
                assertEquals("中".repeat(2000) + "…(共 20971520 字符)", value);
                // 驱动流式读取仍会整行接收：同样的读法只调 next、不取值，得到驱动自己的分配量
                long driverOnly = allocatedDuring(() -> rawRead(conn, sql));
                long ours = allocatedDuring(() -> h.query(sql, List.of(), READ));
                // 字段 60 MB；在驱动整行接收之外，整理结果只多分配很少的内存
                assertTrue(ours - driverOnly < 8L * 1024 * 1024, (ours - driverOnly) / 1024 + " KB");
            }
        } finally {
            TestMysql.exec("DELETE FROM app.a2_big");
        }
    }

    @Test
    void a2StreamedTextUsesTheColumnCharset() {
        TestMysql.exec("CREATE TABLE IF NOT EXISTS app.a2_text (id int PRIMARY KEY, l text CHARACTER SET latin1, "
                        + "u mediumtext, j json, b blob)",
                "REPLACE INTO app.a2_text VALUES (1, 'café', '中文😀', '{\"k\": \"中\"}', x'0102')");
        var r = open(Env.TEST, GuardOverrides.none(), Map.of()).query("SELECT l, u, j, b FROM a2_text",
                List.of(), READ);
        assertEquals(List.of("café", "中文😀", "{\"k\": \"中\"}", "<二进制 2 字节>"), r.rows().get(0));
    }

    // 流式执行并只移到第一行
    private static void rawRead(java.sql.Connection conn, String sql) {
        try (var ps = conn.prepareStatement(sql, java.sql.ResultSet.TYPE_FORWARD_ONLY,
                java.sql.ResultSet.CONCUR_READ_ONLY)) {
            ps.setFetchSize(Integer.MIN_VALUE);
            try (var rs = ps.executeQuery()) {
                rs.next();
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    // 当前线程在执行期间分配的字节数
    private static long allocatedDuring(Runnable r) {
        var bean = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long before = bean.getCurrentThreadAllocatedBytes();
        r.run();
        return bean.getCurrentThreadAllocatedBytes() - before;
    }

    @Test
    void a6ViewOnlyAccountGetsAClearPrecheckError() throws Exception {
        TestMysql.exec("CREATE OR REPLACE VIEW app.a6_view AS SELECT id, v FROM app.big",
                "CREATE USER IF NOT EXISTS 'view_only'@'%' IDENTIFIED BY 'view_pass'",
                "GRANT SELECT ON app.a6_view TO 'view_only'@'%'");
        Map<String, String> account = Map.of("username", "view_only");
        String sql = "SELECT * FROM a6_view WHERE id = 1";
        // 拒绝模式：EXPLAIN 看不到底层表（1345），给出明确提示而不是通用错误
        DatasourceDef prod = withPassword(TestMysql.def(Env.PROD, account), "view_pass");
        handle = new MySqlConnector().open(prod, TestMysql.policy(prod, GuardOverrides.none()));
        var e = assertThrows(ToolUserException.class, () -> handle.query(sql, List.of(), READ));
        assertEquals("执行计划预检失败：账号无权查看执行计划或语句无法解释，请联系管理员关闭预检或授予权限", e.getMessage());
        handle.close();
        // 警告模式：跳过预检照常执行，并带一条警告
        DatasourceDef warn = withPassword(TestMysql.def(Env.TEST, account), "view_pass");
        handle = new MySqlConnector().open(warn, TestMysql.policy(warn, TestMysql.precheck(PrecheckMode.WARN)));
        var r = handle.query(sql, List.of(), READ);
        assertEquals(1, r.rows().size());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("预检失败")), r.warnings().toString());
    }

    @Test
    void a6UsersOwnSqlErrorsAreNotReportedAsPrecheckFailure() {
        var prod = open(Env.PROD, GuardOverrides.none(), Map.of());
        JdbcHandle test = new MySqlConnector().open(TestMysql.def(Env.TEST, Map.of()),
                TestMysql.policy(TestMysql.def(Env.TEST, Map.of()), GuardOverrides.none()));
        try {
            for (String sql : List.of("SELECT * FROM users WHERE id = 1 AND DATE '2026-13-45' IS NOT NULL",
                    "SELECT * FROM users WHERE id = 1 AND name REGEXP '('",
                    "SELECT * FROM users WHERE id = 1 AND name REGEXP '[a'",
                    "SELECT * FROM users WHERE id = 1 AND name REGEXP '[z-a]'",
                    "SELECT * FROM users WHERE id = 1 AND TIMESTAMP '2026-02-30 10:00:00' IS NOT NULL")) {
                // 拒绝模式下 EXPLAIN 报的是使用者 SQL 的错误，返回的与不预检时完全一样
                ToolUserException withPrecheck = assertThrows(ToolUserException.class, () -> prod.query(sql,
                        List.of(), READ));
                ToolUserException without = assertThrows(ToolUserException.class, () -> test.query(sql, List.of(), READ));
                assertEquals(without.getMessage(), withPrecheck.getMessage(), sql);
                assertTrue(withPrecheck.getMessage().contains(sql.contains("REGEXP") ? "正则表达式" : "日期"),
                        withPrecheck.getMessage());
            }
        } finally {
            test.close();
        }
    }

    // 换成另一个账号的密码
    private static DatasourceDef withPassword(DatasourceDef base, String password) {
        return new DatasourceDef(base.id(), base.code(), base.name(), base.type(), base.env(), null, base.config(),
                Map.of("password", password), GuardOverrides.none(), true, false, 1);
    }

    @Test
    void a7EarlyStopReturnsQuicklyAndPoolStaysUsable() {
        var h = open(Env.TEST, GuardOverrides.none(), Map.of());
        // 1000 行、每行 1 MB：读到总量上限就停，不再在关闭结果集时把剩下近 1 GB 读完
        long start = System.nanoTime();
        var r = h.query("SELECT id, REPEAT('x', 1048576) AS pad FROM big LIMIT 1000", List.of(), READ);
        long millis = (System.nanoTime() - start) / 1_000_000;
        assertTrue(r.truncated());
        assertTrue(millis < 1000, millis + " ms");
        // 中止的连接已被驱逐，池只有 5 个连接，连续成功超过 5 次说明连接池照常可用
        for (int i = 0; i < 6; i++) {
            assertEquals(1, h.query("SELECT 1", List.of(), READ).rows().size());
        }
    }

    @Test
    void a8ViewCannotPassAsSampleScan() {
        TestMysql.exec("CREATE OR REPLACE VIEW app.a8_agg AS SELECT v, COUNT(*) AS c FROM app.big GROUP BY v",
                "CREATE OR REPLACE VIEW app.a8_merge AS SELECT id, v FROM app.big",
                "CREATE OR REPLACE VIEW app.a8_where AS SELECT id, v FROM app.big WHERE v > 5");
        var h = open(Env.PROD, GuardOverrides.none(), Map.of());
        // 聚合视图看起来是单表样例查询，实际要扫完整张大表
        var e = assertThrows(GuardRejectedException.class, () -> h.query("SELECT * FROM a8_agg LIMIT 10",
                List.of(), READ));
        assertEquals("FULL_SCAN", e.rule());
        // 视图里藏着过滤条件，同样可能扫完整张表
        assertThrows(GuardRejectedException.class, () -> h.query("SELECT * FROM a8_where LIMIT 10", List.of(), READ));
        // 可合并的简单视图和基表一样，取够行数就停
        assertEquals(10, h.query("SELECT * FROM a8_merge LIMIT 10", List.of(), READ).rows().size());
        assertEquals(10, h.query("SELECT * FROM big LIMIT 10", List.of(), READ).rows().size());
    }

    @Test
    void a14OnlyTheNeededStatementsReachTheServer() throws Exception {
        try (var conn = TestMysql.root(); var st = conn.createStatement()) {
            // 记下原来的全局设置，结束时还原
            String logOutput = globalVariable(st, "log_output");
            String generalLog = globalVariable(st, "general_log");
            st.execute("SET GLOBAL log_output = 'TABLE'");
            st.execute("SET GLOBAL general_log = 'ON'");
            try {
                var test = open(Env.TEST, GuardOverrides.none(), Map.of());
                long id = connectionId(test);
                st.execute("TRUNCATE TABLE mysql.general_log");
                test.query("SELECT * FROM users WHERE id = 1", List.of(), READ);
                // 不再有 SET net_write_timeout 和 SET sql_select_limit 的来回
                assertEquals(List.of("SELECT * FROM users WHERE id = 1 LIMIT 200"), statements(st, id));
                test.close();
                var prod = open(Env.PROD, GuardOverrides.none(), Map.of());
                id = connectionId(prod);
                st.execute("TRUNCATE TABLE mysql.general_log");
                prod.query("SELECT * FROM users WHERE id = 1", List.of(), READ);
                assertEquals(List.of("EXPLAIN SELECT * FROM users WHERE id = 1 LIMIT 200",
                        "SELECT * FROM users WHERE id = 1 LIMIT 200"), statements(st, id));
            } finally {
                st.execute("SET GLOBAL general_log = " + ("1".equals(generalLog) || "ON".equalsIgnoreCase(generalLog)
                        ? "'ON'" : "'OFF'"));
                st.execute("SET GLOBAL log_output = '" + logOutput + "'");
            }
            assertEquals(logOutput, globalVariable(st, "log_output"));
            assertEquals(generalLog, globalVariable(st, "general_log"));
        }
    }

    // 全局变量的当前值
    private static String globalVariable(java.sql.Statement st, String name) throws java.sql.SQLException {
        try (var rs = st.executeQuery("SELECT @@GLOBAL." + name)) {
            rs.next();
            return rs.getString(1);
        }
    }

    // 句柄连接池里唯一一个连接的编号
    private static long connectionId(JdbcHandle h) {
        return ((Number) h.query("SELECT CONNECTION_ID() AS c", List.of(), READ).rows().get(0).get(0)).longValue();
    }

    // 某个连接发到服务端的语句
    private static List<String> statements(java.sql.Statement st, long connectionId) throws java.sql.SQLException {
        List<String> out = new java.util.ArrayList<>();
        try (var rs = st.executeQuery("SELECT CAST(argument AS CHAR) FROM mysql.general_log WHERE thread_id = "
                + connectionId + " AND command_type = 'Query' ORDER BY event_time")) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    @Test
    void a15SyntaxErrorDoesNotDropTheConnection() throws Exception {
        var h = open(Env.TEST, GuardOverrides.none(), Map.of());
        try (var conn = TestMysql.root(); var st = conn.createStatement()) {
            long before = connections(st);
            assertThrows(ToolUserException.class, () -> h.query("SELECT nope FROM users", List.of(), READ));
            assertEquals(1, h.query("SELECT 1", List.of(), READ).rows().size());
            // 执行阶段的普通 SQL 错误不驱逐连接，下一次查询不用重新建连
            assertEquals(0, connections(st) - before);
        }
    }

    @Test
    void a17OpeningHandshakesOnce() throws Exception {
        try (var conn = TestMysql.root(); var st = conn.createStatement()) {
            long before = connections(st);
            open(Env.TEST, GuardOverrides.none(), Map.of());
            // 连接池初始化探测的连接留给首次取连接用，打开数据源只建立一个连接；
            // 等过连接池后台维护的首轮（100 毫秒后），确认最小空闲调回 0 后不会再补连接
            Thread.sleep(500);
            assertEquals(1, connections(st) - before);
        }
    }

    // 服务端累计的连接次数
    private static long connections(java.sql.Statement st) throws java.sql.SQLException {
        try (var rs = st.executeQuery("SHOW GLOBAL STATUS LIKE 'Connections'")) {
            rs.next();
            return rs.getLong(2);
        }
    }

    @Test
    void connectionFailureIsNotUserError() {
        var def = TestMysql.unreachableDef();
        var policy = TestMysql.policy(def, GuardOverrides.none());
        long start = System.nanoTime();
        var e = assertThrows(RuntimeException.class, () -> new MySqlConnector().open(def, policy));
        long millis = (System.nanoTime() - start) / 1_000_000;
        // A17：连接池初始化时自己探测，失败约 1 秒内报错，不等满 5 秒的取连接超时
        assertTrue(millis < 3000, millis + " ms");
        assertFalse(e instanceof ToolUserException);
        assertNotNull(e.getCause());
        assertFalse(e.getMessage().contains("127.0.0.1"));
        // cause 直接是驱动的连接错误，不是连接池的异常，管理端测试连接据此显示驱动信息
        assertTrue(e.getCause() instanceof java.sql.SQLException, String.valueOf(e.getCause()));
        assertFalse(e.getCause() instanceof java.sql.SQLTransientConnectionException, e.getCause().getMessage());
    }

    @Test
    void prodPrecheckWorksWithParams() {
        var h = open(Env.PROD, GuardOverrides.none(), Map.of());
        assertEquals(1, h.query("SELECT * FROM users WHERE id = ?", List.of(1), READ).rows().size());
        var e = assertThrows(GuardRejectedException.class, () -> h.query("SELECT * FROM big WHERE v = ?",
                List.of(3), READ));
        assertEquals("FULL_SCAN", e.rule());
    }

    @Test
    void privilegeErrorDoesNotLeakAccount() throws Exception {
        try (var conn = java.sql.DriverManager.getConnection(TestMysql.CONTAINER.getJdbcUrl(), "root",
                TestMysql.CONTAINER.getPassword()); var st = conn.createStatement()) {
            st.execute("CREATE DATABASE IF NOT EXISTS invest");
            st.execute("CREATE TABLE IF NOT EXISTS invest.orders (id bigint PRIMARY KEY)");
            st.execute("CREATE USER IF NOT EXISTS 'ro_user'@'%' IDENTIFIED BY 'ro_pass'");
            st.execute("GRANT SELECT ON app.users TO 'ro_user'@'%'");
        }
        DatasourceDef base = TestMysql.def(Env.TEST, Map.of("username", "ro_user"));
        DatasourceDef def = new DatasourceDef(base.id(), base.code(), base.name(), base.type(), base.env(), null,
                base.config(), Map.of("password", "ro_pass"), GuardOverrides.none(), true, false, 1);
        handle = new MySqlConnector().open(def, TestMysql.policy(def, GuardOverrides.none()));
        // 权限错误的原文按设计写告警日志，测试里不打印，保持输出干净
        var log = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(JdbcHandle.class);
        log.setLevel(ch.qos.logback.classic.Level.OFF);
        ToolUserException e;
        try {
            e = assertThrows(ToolUserException.class, () -> handle.query("SELECT * FROM invest.orders",
                    List.of(), READ));
        } finally {
            log.setLevel(null);
        }
        // 只隐藏账号和客户端地址，其余原样返回，模型能看出是哪张表没有权限
        assertTrue(e.getMessage().contains("<已隐藏>"), e.getMessage());
        assertTrue(e.getMessage().contains("orders"), e.getMessage());
        assertFalse(e.getMessage().contains("ro_user"));
        assertFalse(e.getMessage().contains("@"));
    }

    @Test
    void testWarnsWhenAccountCanWrite() {
        // root 拥有全部权限，测试连接时应提示改用只读账号，并列出命中的权限名
        List<String> warnings = open(Env.TEST, GuardOverrides.none(), Map.of()).privilegeWarnings();
        assertEquals(1, warnings.size(), warnings.toString());
        String w = warnings.get(0);
        assertTrue(w.startsWith("账号有写权限（"), w);
        assertTrue(w.endsWith("），建议改用只读账号"), w);
        for (String p : List.of("INSERT", "UPDATE", "DELETE", "CREATE", "DROP", "ALTER", "INDEX", "CREATE VIEW",
                "TRIGGER", "FILE", "GRANT OPTION")) {
            assertTrue(w.contains(p), w);
        }
    }

    @Test
    void warningListsOnlyThePrivilegesActuallyGranted() {
        TestMysql.exec("CREATE USER IF NOT EXISTS 'ins_user'@'%' IDENTIFIED BY 'ins_pass'",
                "GRANT SELECT ON app.* TO 'ins_user'@'%'",
                "GRANT INSERT ON app.users TO 'ins_user'@'%'",
                "GRANT UPDATE (name) ON app.users TO 'ins_user'@'%'");
        DatasourceDef def = withPassword(TestMysql.def(Env.TEST, Map.of("username", "ins_user")), "ins_pass");
        handle = new MySqlConnector().open(def, TestMysql.policy(def, GuardOverrides.none()));
        assertEquals(List.of("账号有写权限（INSERT、UPDATE），建议改用只读账号"), handle.privilegeWarnings());
    }

    @Test
    void noWarningForReadOnlyAccount() {
        // 只读账号；对 performance_schema 的写权限只能改监控配置，不算写业务数据
        TestMysql.exec("CREATE USER IF NOT EXISTS 'sel_user'@'%' IDENTIFIED BY 'sel_pass'",
                "GRANT SELECT, SHOW VIEW ON app.* TO 'sel_user'@'%'",
                "GRANT SELECT, UPDATE ON performance_schema.setup_instruments TO 'sel_user'@'%'");
        DatasourceDef def = withPassword(TestMysql.def(Env.TEST, Map.of("username", "sel_user")), "sel_pass");
        handle = new MySqlConnector().open(def, TestMysql.policy(def, GuardOverrides.none()));
        handle.ping();
        assertEquals(List.of(), handle.privilegeWarnings());
    }

    @Test
    void privilegeCheckFailureAddsNoWarning() {
        // 检查本身失败（这里是连接池已关闭）时不报错，也不给警告
        JdbcHandle h = open(Env.TEST, GuardOverrides.none(), Map.of());
        h.close();
        assertEquals(List.of(), h.privilegeWarnings());
    }
}
