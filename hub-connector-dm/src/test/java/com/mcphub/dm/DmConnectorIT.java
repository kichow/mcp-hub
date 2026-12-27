package com.mcphub.dm;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import com.mcphub.jdbc.JdbcHandle;
import com.mcphub.jdbc.QueryResult;
import com.mcphub.jdbc.SqlAccess;
import com.mcphub.jdbc.TableDescription;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfEnvironmentVariable(named = "HUB_DM_TEST_URL", matches = ".+",
        disabledReason = "未设置 HUB_DM_TEST_URL，没有达梦测试库，跳过达梦集成测试")
class DmConnectorIT {

    // 只读调用方：只能用读类语句，不限库
    private static final SqlAccess READ = new SqlAccess(DataPermission.readOnly(), false);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private JdbcHandle handle;

    private JdbcHandle open(Env env, GuardOverrides overrides) {
        DatasourceDef def = TestDm.def(env, Map.of());
        GuardPolicy policy = TestDm.policy(def, overrides);
        handle = new DmConnector().open(def, policy);
        return handle;
    }

    private static JdbcHandle withLimits(int maxChars, int maxBytes) {
        var policy = new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, maxChars, maxBytes,
                true, TestDm.DEFAULTS.maskRules());
        return new DmConnector().open(TestDm.def(Env.TEST, Map.of()), policy);
    }

    private static int bytes(Object result) {
        return JSON.writeValueAsString(result).getBytes(StandardCharsets.UTF_8).length;
    }

    @AfterEach
    void closeHandle() {
        if (handle != null) {
            handle.close();
        }
    }

    @Test
    void queryMaskedAndLimited() {
        var h = open(Env.TEST, GuardOverrides.none());
        var r = h.query("SELECT ID, PHONE FROM USERS ORDER BY ID", List.of(), READ);
        assertEquals(3, r.rows().size());
        assertEquals("138****5678", r.rows().get(0).get(1));
        // 没写 LIMIT 时按默认行数截断
        var big = h.query("SELECT V FROM BIG", List.of(), READ);
        assertEquals(200, big.rows().size());
        assertTrue(big.truncated());
    }

    @Test
    void offsetAndLimitExecuteOnDm() {
        var r = open(Env.TEST, GuardOverrides.none())
                .query("SELECT ID FROM USERS ORDER BY ID LIMIT 1, 1", List.of(), READ);
        assertEquals(1, r.rows().size());
        assertEquals(2, ((Number) r.rows().getFirst().getFirst()).intValue());
        assertFalse(r.truncated());
    }

    @ParameterizedTest
    @ValueSource(ints = {1999, 2000, 2001, 8193})
    void clobPreservesCodePointsAndCountsTheWholeValue(int count) throws SQLException {
        String body = "中" + "😀".repeat(count - 1);
        try (var conn = DriverManager.getConnection(TestDm.URL, TestDm.USER, TestDm.PASSWORD);
             var insert = conn.prepareStatement("INSERT INTO HUB_IT.UNICODE_TEXT (ID, BODY) VALUES (?, ?)");
             var read = conn.prepareStatement("SELECT BODY FROM HUB_IT.UNICODE_TEXT WHERE ID = ?")) {
            insert.setInt(1, count);
            insert.setString(2, body);
            assertEquals(1, insert.executeUpdate());
            read.setInt(1, count);
            try (var rows = read.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(body, rows.getString(1), "先确认达梦端保存和驱动回读的原文");
            }
        }
        try (var h = withLimits(2000, 32768)) {
            var result = h.query("SELECT BODY FROM UNICODE_TEXT WHERE ID = ?", List.of(count), READ);
            String expected = count > 2000 ? "中" + "😀".repeat(1999) + "…(共 " + count + " 字符)" : body;
            assertEquals(expected, result.rows().getFirst().getFirst());
            assertEquals(count > 2000 ? 1 : 0, result.warnings().size());
        }
    }

    @Test
    void clobIdCardMaskUsesWholeCodePointsEvenWithAnAlias() throws SQLException {
        List<String> values = List.of("😀A", "😀AB", "A😀Z", "😀文A😄");
        try (var conn = DriverManager.getConnection(TestDm.URL, TestDm.USER, TestDm.PASSWORD);
             var insert = conn.prepareStatement("INSERT INTO HUB_IT.UNICODE_TEXT (ID, BODY) VALUES (?, ?)")) {
            for (int i = 0; i < values.size(); i++) {
                insert.setInt(1, i + 1);
                insert.setString(2, values.get(i));
                assertEquals(1, insert.executeUpdate());
            }
        }
        var rules = List.of(new MaskRule("^BODY$", MaskStrategy.ID_CARD));
        var h = open(Env.TEST, new GuardOverrides(null, null, null, null, null, null, rules));
        var result = h.query("SELECT BODY AS V FROM UNICODE_TEXT WHERE ID BETWEEN 1 AND 4 ORDER BY ID",
                List.of(), READ);
        assertEquals(List.of(List.of("******"), List.of("😀*B"), List.of("A*Z"), List.of("😀**😄")), result.rows());
    }

    @ParameterizedTest
    @ValueSource(ints = {9, 10})
    void shortValueLimitPreservesTheOriginalPhoneSuffix(int maxChars) {
        try (var h = withLimits(maxChars, 4096)) {
            var result = h.query("SELECT PHONE AS P FROM USERS WHERE ID = 1", List.of(), READ);
            assertEquals("138****5678", result.rows().getFirst().getFirst());
            assertEquals(1, result.warnings().size());
        }
    }

    @Test
    void escapedRowsRespectTheBudgetAndReturnTheConnection() {
        String sql = "SELECT SESSID(), RPAD(CHR(10), 1024, CHR(10)) AS V FROM BIG";
        try (var h = withLimits(2000, 2560)) {
            // 在同一线程连续借还，直接核对达梦会话，防止驱逐重连被误判为复用。
            Object session = sessionId(h);
            for (int i = 0; i < 6; i++) {
                var result = h.query(sql, List.of(), READ);
                assertEquals(List.of(List.of(session, "\n".repeat(1024))), result.rows());
                assertTrue(result.truncated());
                assertNotNull(result.truncatedReason());
                assertTrue(bytes(result) <= 2560);
            }
            assertEquals(session, sessionId(h));
        }
        try (var h = withLimits(2000, 2048)) {
            Object session = sessionId(h);
            var error = assertThrows(ToolUserException.class, () -> h.query(sql, List.of(), READ));
            assertTrue(error.getMessage().contains("字节上限"));
            assertEquals(session, sessionId(h));
        }
    }

    private static Object sessionId(JdbcHandle handle) {
        Object id = handle.query("SELECT SESSID() FROM DUAL", List.of(), READ).rows().getFirst().getFirst();
        assertNotNull(id);
        return id;
    }

    @Test
    void descriptionSharesOneBudgetAcrossTableCommentColumnsAndIndexes() throws SQLException {
        try (var conn = DriverManager.getConnection(TestDm.URL, TestDm.USER, TestDm.PASSWORD);
             var st = conn.createStatement()) {
            st.execute("CREATE TABLE HUB_IT.BUDGET (ID INT PRIMARY KEY, C1 INT, C2 INT, C3 INT, C4 INT, C5 INT)");
            st.execute("COMMENT ON TABLE HUB_IT.BUDGET IS '表注释'");
            st.execute("CREATE INDEX HUB_IT.IDX_BUDGET ON HUB_IT.BUDGET (C1, C2, C3)");
        }
        var full = open(Env.TEST, GuardOverrides.none()).describe("BUDGET", READ.permission());
        assertEquals(6, full.columns().rows().size());
        assertFalse(full.indexes().rows().isEmpty());
        int exact = bytes(full);
        try (var h = withLimits(2000, exact)) {
            assertEquals(full, h.describe("BUDGET", READ.permission()));
        }
        try (var h = withLimits(2000, exact - 1)) {
            var result = h.describe("BUDGET", READ.permission());
            assertEquals("表注释", result.comment());
            assertTrue(result.columns().truncated() || result.indexes().truncated());
            assertFalse(result.columns().rows().isEmpty());
            assertFalse(result.indexes().rows().isEmpty());
            assertTrue(bytes(result) < exact);
        }
    }

    @Test
    void aliasDoesNotBypassMasking() {
        // 驱动默认 columnLabelFirst=true 时 getColumnName 返回别名，连接参数里强制关掉后返回原列名
        var r = open(Env.TEST, GuardOverrides.none()).query("SELECT PHONE AS P FROM USERS WHERE ID = 1",
                List.of(), READ);
        assertEquals("P", r.columns().get(0).name());
        assertEquals("138****5678", r.rows().get(0).get(0));
    }

    @Test
    void timeoutInterrupts() {
        var h = open(Env.PRE, new GuardOverrides(null, null, 1, null, null, null, null));
        var e = assertThrows(ToolUserException.class,
                () -> h.query("SELECT COUNT(*) FROM BIG a, BIG b WHERE a.V + b.V = 7", List.of(), READ));
        assertTrue(e.getMessage().contains("查询超时"), e.getMessage());
        // 池只有 5 个连接，连续成功超过 5 次说明超时的连接已经归还
        for (int i = 0; i < 6; i++) {
            assertEquals(1, h.query("SELECT 1 FROM DUAL", List.of(), READ).rows().size());
        }
    }

    @Test
    void readOnlySession() throws SQLException {
        // 绕过护栏，按连接器同样的方式开连接池直接写：同一个账号、同一个地址，只差连接池的只读设置；
        // 非只读时写入成功、只读时被拒，说明拒绝来自会话只读，而不是权限或语句本身
        String insert = "INSERT INTO USERS VALUES (9, 'x', '13000000000')";
        try (HikariDataSource writable = pool(false); Connection conn = writable.getConnection();
             Statement st = conn.createStatement()) {
            assertEquals(1, st.executeUpdate(insert));
            assertEquals(1, st.executeUpdate("DELETE FROM USERS WHERE ID = 9"));
        }
        try (HikariDataSource readOnly = pool(true); Connection conn = readOnly.getConnection();
             Statement st = conn.createStatement()) {
            assertThrows(SQLException.class, () -> st.executeUpdate(insert));
        }
    }

    @Test
    void materializedViewsAreFilteredBySchemaId() throws SQLException {
        try (Connection conn = DriverManager.getConnection(TestDm.URL, TestDm.USER, TestDm.PASSWORD);
             Statement st = conn.createStatement()) {
            dropQuietly(st, "DROP SCHEMA HUB_IT_SECRET CASCADE");
            st.execute("CREATE SCHEMA HUB_IT_SECRET");
            try {
                st.execute("CREATE MATERIALIZED VIEW HUB_IT.HUB_IT_PUBLIC_MV REFRESH COMPLETE ON DEMAND "
                        + "AS SELECT ID FROM HUB_IT.USERS");
                st.execute("CREATE MATERIALIZED VIEW HUB_IT_SECRET.HUB_IT_PRIVATE_MV REFRESH COMPLETE ON DEMAND "
                        + "AS SELECT ID FROM HUB_IT.USERS");
                var h = open(Env.TEST, GuardOverrides.none());
                String sql = "SELECT MVIEW_NAME FROM ALL_MVIEWS WHERE MVIEW_NAME IN "
                        + "('HUB_IT_PUBLIC_MV', 'HUB_IT_PRIVATE_MV') ORDER BY MVIEW_NAME";
                assertEquals(2, h.query(sql, List.of(), READ).rows().size());
                SqlAccess mine = new SqlAccess(new DataPermission(DataPermission.READ_STATEMENTS, Set.of(TestDm.SCHEMA),
                        Set.of(), false), false);
                assertEquals(List.of(List.of("HUB_IT_PUBLIC_MV")), h.query(sql, List.of(), mine).rows());
            } finally {
                dropQuietly(st, "DROP MATERIALIZED VIEW HUB_IT.HUB_IT_PUBLIC_MV");
                dropQuietly(st, "DROP SCHEMA HUB_IT_SECRET CASCADE");
            }
        }
    }

    @Test
    void metadataFilteredByReadableSchemas() throws SQLException {
        try {
            // 另建一个模式，受限的调用方不该在字典视图里看到它；建到一半失败时也由 finally 清理
            try (Connection conn = DriverManager.getConnection(TestDm.URL, TestDm.USER, TestDm.PASSWORD);
                 Statement st = conn.createStatement()) {
                dropQuietly(st, "DROP SCHEMA HUB_IT_SECRET CASCADE");
                st.execute("CREATE SCHEMA HUB_IT_SECRET");
                st.execute("CREATE TABLE HUB_IT_SECRET.SALARY (ID BIGINT PRIMARY KEY, AMOUNT INT)");
                st.execute("CREATE TABLE HUB_IT.MF_PARENT (ID BIGINT PRIMARY KEY)");
                st.execute("CREATE TABLE HUB_IT.MF_CHILD (ID BIGINT PRIMARY KEY, PID BIGINT REFERENCES HUB_IT.MF_PARENT (ID), "
                        + "SID BIGINT REFERENCES HUB_IT_SECRET.SALARY (ID))");
            }
            var h = open(Env.TEST, GuardOverrides.none());
            SqlAccess mine = new SqlAccess(new DataPermission(DataPermission.READ_STATEMENTS, Set.of("HUB_IT"), Set.of(),
                    false), false);
            // 受限：只看到 HUB_IT
            var owners = h.query("SELECT DISTINCT OWNER FROM ALL_TABLES", List.of(), mine);
            assertEquals(List.of(List.of("HUB_IT")), owners.rows());
            assertTrue(h.query("SELECT COLUMN_NAME FROM ALL_TAB_COLUMNS WHERE OWNER = 'HUB_IT_SECRET'", List.of(), mine)
                    .rows().isEmpty());
            // 多个模式列、联表和子查询真实可执行
            var fk = h.query("SELECT c.TABLE_NAME FROM ALL_CONSTRAINTS c JOIN ALL_TABLES t "
                    + "ON t.OWNER = c.OWNER AND t.TABLE_NAME = c.TABLE_NAME WHERE c.CONSTRAINT_TYPE = 'R' "
                    + "AND c.OWNER IN (SELECT USERNAME FROM ALL_USERS UNION SELECT 'HUB_IT' FROM DUAL)", List.of(), mine);
            assertTrue(fk.rows().contains(List.of("MF_CHILD")), fk.rows().toString());
            String crossSchema = "SELECT TABLE_NAME FROM ALL_CONSTRAINTS WHERE OWNER = 'HUB_IT' AND "
                    + "TABLE_NAME = 'MF_CHILD' AND CONSTRAINT_TYPE = 'R' AND R_OWNER = 'HUB_IT_SECRET'";
            assertEquals(List.of(List.of("MF_CHILD")), h.query(crossSchema, List.of(), READ).rows());
            assertTrue(h.query(crossSchema, List.of(), mine).rows().isEmpty());
            // 外层条件只作用在过滤后的行上：靠报错不能探出隐藏的模式
            var probe = h.query("SELECT COUNT(*) FROM ALL_TABLES "
                    + "WHERE CASE WHEN OWNER = 'HUB_IT_SECRET' THEN 1 / 0 ELSE 0 END = 1", List.of(), mine);
            assertEquals(0L, ((Number) probe.rows().get(0).get(0)).longValue());
            // 每个登记的字典视图在受限时都能执行（视图存在、过滤列都对）
            for (String view : new DmDialect().metadataSchemaColumns().keySet()) {
                assertDoesNotThrow(() -> h.query("SELECT COUNT(*) FROM " + view, List.of(), mine), view);
            }
            // USER_ 视图受限时拒绝，不受限时照常
            assertThrows(RuntimeException.class, () -> h.query("SELECT TABLE_NAME FROM USER_TABLES", List.of(), mine));
            assertDoesNotThrow(() -> h.query("SELECT TABLE_NAME FROM USER_TABLES", List.of(), READ));
            // 不受限：能看到 HUB_IT_SECRET
            assertFalse(h.query("SELECT 1 FROM ALL_TABLES WHERE OWNER = 'HUB_IT_SECRET'", List.of(), READ)
                    .rows().isEmpty());
        } finally {
            // 每条单独执行、忽略「不存在」，不盖掉前面真正的失败原因
            try (Connection conn = DriverManager.getConnection(TestDm.URL, TestDm.USER, TestDm.PASSWORD);
                 Statement st = conn.createStatement()) {
                dropQuietly(st, "DROP TABLE HUB_IT.MF_CHILD");
                dropQuietly(st, "DROP TABLE HUB_IT.MF_PARENT");
                dropQuietly(st, "DROP SCHEMA HUB_IT_SECRET CASCADE");
            }
        }
    }

    // 执行清理语句，对象不存在等错误忽略
    private static void dropQuietly(Statement st, String sql) {
        try {
            st.execute(sql);
        } catch (SQLException ignored) {
            // 对象不存在，或建到一半就失败了
        }
    }

    // 与连接器相同的连接地址和账号，只读设置由参数决定
    private static HikariDataSource pool(boolean readOnly) {
        DatasourceDef def = TestDm.def(Env.TEST, Map.of());
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(new DmDialect().jdbcUrl(def, TestDm.policy(def, GuardOverrides.none())));
        ds.setUsername(TestDm.USER);
        ds.setPassword(TestDm.PASSWORD);
        ds.setReadOnly(readOnly);
        return ds;
    }

    @Test
    void listTablesAndDescribe() {
        var h = open(Env.TEST, GuardOverrides.none());
        QueryResult tables = h.listTables(TestDm.SCHEMA, "US%", READ.permission());
        assertEquals(1, tables.rows().size());
        assertEquals("USERS", tables.rows().get(0).get(0));
        assertEquals("用户表", tables.rows().get(0).get(2));
        TableDescription d = h.describe("USERS", READ.permission());
        assertEquals(TestDm.SCHEMA, d.schema());
        assertEquals("用户表", d.comment());
        assertTrue(d.columns().rows().stream().anyMatch(row -> "PHONE".equals(row.get(0))));
        assertFalse(d.indexes().rows().isEmpty());
    }

    @Test
    void a5LobColumnsAreShaped() throws SQLException {
        // 大对象只取开头和长度，结果能序列化
        try (Connection conn = java.sql.DriverManager.getConnection(TestDm.URL, TestDm.USER, TestDm.PASSWORD);
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE HUB_IT.LOBS (ID INT PRIMARY KEY, C CLOB, B BLOB)");
            try (var ps = conn.prepareStatement("INSERT INTO HUB_IT.LOBS VALUES (1, ?, ?)")) {
                ps.setString(1, "a".repeat(3000));
                ps.setBytes(2, new byte[300]);
                ps.executeUpdate();
            }
        }
        var r = open(Env.TEST, GuardOverrides.none()).query("SELECT C, B FROM LOBS", List.of(), READ);
        assertEquals("a".repeat(2000) + "…(共 3000 字符)", r.rows().get(0).get(0));
        assertEquals("<二进制 300 字节>", r.rows().get(0).get(1));
    }

    @Test
    void a13LowerCaseNamesFoundLikeInSql() {
        var h = open(Env.TEST, GuardOverrides.none());
        // 不加引号的小写名字与 SQL 里一样按大写查找
        assertEquals(1, h.listTables(TestDm.SCHEMA.toLowerCase(java.util.Locale.ROOT), "us%", READ.permission())
                .rows().size());
        assertEquals("USERS", h.describe("users", READ.permission()).table());
        // 真的查不到时提示大小写规则
        var empty = h.listTables(TestDm.SCHEMA, "\"users\"", READ.permission());
        assertTrue(empty.rows().isEmpty());
        assertTrue(empty.warnings().get(0).contains("大写"), empty.warnings().toString());
    }

    @Test
    void connectionFailureIsNotUserError() {
        var def = TestDm.unreachableDef();
        var policy = TestDm.policy(def, GuardOverrides.none());
        var e = assertThrows(RuntimeException.class, () -> new DmConnector().open(def, policy));
        assertFalse(e instanceof ToolUserException);
        assertNotNull(e.getCause());
        assertFalse(e.getMessage().contains("127.0.0.1"));
    }
}
