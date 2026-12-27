package com.mcphub.server.mcp;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mcphub.core.Caller;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.server.runtime.DatasourceRuntime;
import com.mcphub.server.store.AuditQuery;
import com.mcphub.server.store.AuditRepository;
import com.mcphub.server.store.AuditView;
import com.mcphub.server.store.DatasourceRepository;
import com.mcphub.server.store.PermissionRepository;
import com.mcphub.server.support.MySqlTestBase;
import com.mcphub.server.support.ReadGrants;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 请求编号：每次调用在分发入口生成一个，通用错误提示与审计记录用同一个值，成功调用也记录；V3 迁移能在 V2 的旧库上执行。
 */
class RequestIdAuditIT extends MySqlTestBase {

    // 只授权不可达数据源的令牌，与其他测试类的令牌编号错开
    private static final long TOKEN = 61_001;
    private static final Pattern REQUEST_ID = Pattern.compile("（请求编号 ([0-9a-f-]{36})）$");

    @Autowired
    ToolDispatcher dispatcher;

    @Autowired
    DatasourceRuntime runtime;

    @Autowired
    DatasourceRepository datasources;

    @Autowired
    PermissionRepository permissions;

    @Autowired
    AuditRepository audit;

    // 等异步审计落库，返回该使用者的记录（按 id 倒序）
    private List<AuditView> auditsOf(Caller caller, int expected) {
        var q = new AuditQuery(null, null, null, caller.userName(), null, null, null, 1, 50);
        await().atMost(Duration.ofSeconds(10)).until(() -> audit.search(q).total() >= expected);
        List<AuditView> rows = audit.search(q).items();
        assertEquals(expected, rows.size());
        return rows;
    }

    @Test
    void genericErrorIdMatchesAuditRow() throws Exception {
        int downPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            downPort = socket.getLocalPort();
        }
        String code = "rid-down-" + UUID.randomUUID().toString().substring(0, 8);
        long id = datasources.insert(new DatasourceDef(0, code, code, "mysql", Env.TEST, null,
                Map.of("host", "127.0.0.1", "port", String.valueOf(downPort), "username", "rid_user"),
                Map.of("password", "rid-Secret-1"), GuardOverrides.none(), true, false, 0));
        ReadGrants.replace(permissions, TOKEN, Set.of(id));
        runtime.refreshNow();

        Caller caller = new Caller(TOKEN, "rid-" + UUID.randomUUID());
        Logger dispatcherLog = (Logger) LoggerFactory.getLogger(ToolDispatcher.class);
        Logger hikariLog = (Logger) LoggerFactory.getLogger("com.zaxxer.hikari");
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        // 预期内的错误日志只收集、不打印，保持测试输出干净
        dispatcherLog.addAppender(captured);
        dispatcherLog.setAdditive(false);
        hikariLog.setLevel(Level.OFF);
        DispatchOutcome outcome;
        try {
            outcome = dispatcher.dispatch("sql_query", Map.of("datasource", code, "sql", "SELECT 1"), caller,
                    "10.0.0.9");
        } finally {
            dispatcherLog.detachAppender(captured);
            dispatcherLog.setAdditive(true);
            hikariLog.setLevel(null);
        }
        assertTrue(outcome.error());
        String message = (String) ((Map<?, ?>) outcome.content()).get("error");
        Matcher m = REQUEST_ID.matcher(message);
        assertTrue(m.find(), message);
        String requestId = m.group(1);
        assertEquals(requestId, outcome.requestId());
        assertTrue(captured.list.getFirst().getFormattedMessage().contains(requestId));

        AuditView row = auditsOf(caller, 1).getFirst();
        assertEquals("ERROR", row.outcome());
        assertEquals(requestId, row.requestId());
    }

    @Test
    void rejectedAndDeniedCallsRecordRequestId() {
        String granted = "rid-rej-" + UUID.randomUUID().toString().substring(0, 8);
        String other = "rid-deny-" + UUID.randomUUID().toString().substring(0, 8);
        Map<String, String> config = Map.of("host", "127.0.0.1", "port", "1", "username", "rid_user");
        long grantedId = datasources.insert(new DatasourceDef(0, granted, granted, "mysql", Env.TEST, null, config,
                Map.of("password", "rid-Secret-1"), GuardOverrides.none(), true, false, 0));
        datasources.insert(new DatasourceDef(0, other, other, "mysql", Env.TEST, null, config,
                Map.of("password", "rid-Secret-1"), GuardOverrides.none(), true, false, 0));
        long token = TOKEN + 1;
        ReadGrants.replace(permissions, token, Set.of(grantedId));
        runtime.refreshNow();

        // 护栏拒绝：SQL 超长，打开连接前就被拒绝
        Caller rejectedCaller = new Caller(token, "rid-rej-" + UUID.randomUUID());
        String longSql = "SELECT " + "1".repeat(DispatchLimits.DEFAULT_MAX_SQL_CHARS);
        DispatchOutcome rejected = dispatcher.dispatch("sql_query", Map.of("datasource", granted, "sql", longSql),
                rejectedCaller, "10.0.0.9");
        assertTrue(rejected.error());
        AuditView rejectedRow = auditsOf(rejectedCaller, 1).getFirst();
        assertEquals("REJECTED", rejectedRow.outcome());
        assertNotNull(rejected.requestId());
        assertEquals(rejected.requestId(), rejectedRow.requestId());

        // 无权限：令牌没有授权这个数据源
        Caller deniedCaller = new Caller(token, "rid-deny-" + UUID.randomUUID());
        DispatchOutcome denied = dispatcher.dispatch("sql_query", Map.of("datasource", other, "sql", "SELECT 1"),
                deniedCaller, "10.0.0.9");
        assertTrue(denied.error());
        AuditView deniedRow = auditsOf(deniedCaller, 1).getFirst();
        assertEquals("DENIED", deniedRow.outcome());
        assertNotNull(denied.requestId());
        assertEquals(denied.requestId(), deniedRow.requestId());
        assertFalse(denied.requestId().equals(rejected.requestId()));
    }

    @Test
    void successfulCallsGetDistinctRequestIds() {
        Caller caller = new Caller(TOKEN, "rid-ok-" + UUID.randomUUID());
        Set<String> returned = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            DispatchOutcome o = dispatcher.dispatch("list_datasources", Map.of(), caller, "10.0.0.9");
            assertFalse(o.error(), String.valueOf(o.content()));
            assertNotNull(o.requestId());
            returned.add(o.requestId());
        }
        assertEquals(3, returned.size());
        List<AuditView> rows = auditsOf(caller, 3);
        Set<String> recorded = rows.stream().map(AuditView::requestId).collect(Collectors.toSet());
        rows.forEach(r -> assertEquals("SUCCESS", r.outcome()));
        assertEquals(returned, recorded);
    }

    // 操作日志 target_type 列的类型、可空、默认值、字符集、排序规则和注释
    private static List<String> targetTypeColumn(Statement s, String db) throws Exception {
        try (ResultSet rs = s.executeQuery("SELECT COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT, CHARACTER_SET_NAME, "
                + "COLLATION_NAME, COLUMN_COMMENT FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = '" + db
                + "' AND TABLE_NAME = 'hub_admin_log' AND COLUMN_NAME = 'target_type'")) {
            assertTrue(rs.next());
            List<String> v = new java.util.ArrayList<>();
            for (int i = 1; i <= 6; i++) {
                v.add(rs.getString(i));
            }
            return v;
        }
    }

    @Test
    void v3MigratesV2DatabaseKeepingOldRows() throws Exception {
        String db = "v3_upgrade_" + UUID.randomUUID().toString().substring(0, 8);
        String url = "jdbc:mysql://" + MYSQL.getHost() + ":" + MYSQL.getMappedPort(3306) + "/" + db
                + "?useSSL=false&allowPublicKeyRetrieval=true";
        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE " + db);
        }
        List<String> before;
        try {
            // 先迁到 V2，模拟升级前的平台库，再写一条旧审计
            Flyway.configure().dataSource(url, "root", MYSQL.getPassword()).target("2").load().migrate();
            try (Connection c = DriverManager.getConnection(url, "root", MYSQL.getPassword());
                 Statement s = c.createStatement()) {
                s.execute("INSERT INTO hub_audit_log (tool, duration_ms, outcome) VALUES ('sql_query', 1, 'SUCCESS')");
                before = targetTypeColumn(s, db);
            }
            // 只迁到 V3，后续迁移有各自的测试
            MigrateResult result = Flyway.configure().dataSource(url, "root", MYSQL.getPassword()).target("3").load().migrate();
            assertEquals(1, result.migrationsExecuted);
            assertEquals("3", result.targetSchemaVersion);
            try (Connection c = DriverManager.getConnection(url, "root", MYSQL.getPassword());
                 Statement s = c.createStatement()) {
                try (ResultSet rs = s.executeQuery("SELECT IS_NULLABLE, CHARACTER_MAXIMUM_LENGTH, COLUMN_COMMENT "
                        + "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = '" + db
                        + "' AND TABLE_NAME = 'hub_audit_log' AND COLUMN_NAME = 'request_id'")) {
                    assertTrue(rs.next());
                    assertEquals("YES", rs.getString(1));
                    assertEquals(36, rs.getInt(2));
                    assertEquals("请求编号，与通用错误提示里的编号一致", rs.getString(3));
                }
                // 数据源「上次修改人」按 (target_type, target_id) 取操作日志最近一条，要有对应索引
                List<String> columns = new java.util.ArrayList<>();
                try (ResultSet rs = s.executeQuery("SELECT COLUMN_NAME FROM information_schema.STATISTICS "
                        + "WHERE TABLE_SCHEMA = '" + db + "' AND TABLE_NAME = 'hub_admin_log' "
                        + "AND INDEX_NAME = 'idx_target' ORDER BY SEQ_IN_INDEX")) {
                    while (rs.next()) {
                        columns.add(rs.getString(1));
                    }
                }
                assertEquals(List.of("target_type", "target_id", "id"), columns);
                // 操作日志对象类型多了 ADMIN：只改注释，类型、可空、默认值、字符集、排序规则保持原样
                List<String> after = targetTypeColumn(s, db);
                assertEquals("对象类型：DATASOURCE/TOKEN/ADMIN", after.get(5));
                assertEquals(before.subList(0, 5), after.subList(0, 5));
                assertEquals(List.of("varchar(32)", "NO"), after.subList(0, 2));
                // 升级前的记录没有请求编号
                try (ResultSet rs = s.executeQuery("SELECT request_id FROM hub_audit_log")) {
                    assertTrue(rs.next());
                    assertNull(rs.getString(1));
                    assertFalse(rs.next());
                }
            }
        } finally {
            try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                 Statement s = c.createStatement()) {
                s.execute("DROP DATABASE " + db);
            }
        }
    }
}
