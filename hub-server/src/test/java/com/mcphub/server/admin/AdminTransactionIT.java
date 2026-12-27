package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.mcphub.core.Env;
import com.mcphub.server.runtime.DatasourceRuntime;
import com.mcphub.server.store.AdminLogRepository;
import com.mcphub.server.store.DatasourceRepository;
import com.mcphub.server.support.FakeConnectorConfig;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/**
 * C9：管理操作与操作日志在同一事务，日志写失败时变更回滚；刷新运行时在提交后执行，失败不影响返回。
 */
class AdminTransactionIT extends AdminApiTestBase {

    @MockitoSpyBean
    AdminLogRepository adminLog;

    @MockitoSpyBean
    DatasourceRuntime runtime;

    @MockitoSpyBean
    DatasourceRepository sources;

    // Tomcat 对未处理异常打的 ERROR 日志是预期内的，测试期间静音，保持输出干净
    private final Logger tomcat = (Logger) LoggerFactory.getLogger("org.apache.catalina.core.ContainerBase");
    private Level tomcatLevel;

    @BeforeEach
    void muteTomcat() {
        tomcatLevel = tomcat.getLevel();
        tomcat.setLevel(Level.OFF);
    }

    @AfterEach
    void resetSpies() {
        reset(adminLog, runtime, sources);
        tomcat.setLevel(tomcatLevel);
    }

    private void failLog(String action) {
        doThrow(new IllegalStateException("模拟操作日志写入失败")).when(adminLog)
                .insert(anyLong(), anyString(), eq(action), anyString(), any(), any());
    }

    private Map<String, Object> body(String code) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("code", code);
        b.put("name", code);
        b.put("type", FakeConnectorConfig.TYPE);
        b.put("env", "test");
        b.put("config", Map.of("url", "fake://a"));
        return b;
    }

    private int count(String sql, Object arg) {
        return jdbc.sql(sql).param(arg).query(Integer.class).single();
    }

    @Test
    void c9CreateRolledBackWhenLogFails() {
        failLog("DATASOURCE_CREATE");
        String code = uniq("c9");
        assertEquals(500, post("/datasources", body(code)).status());
        assertEquals(0, count("SELECT COUNT(*) FROM hub_datasource WHERE code = ?", code));
    }

    @Test
    void c9UpdateAndToggleRolledBackWhenLogFails() {
        String code = uniq("c9");
        long id = json(post("/datasources", body(code))).get("id").asLong();
        failLog("DATASOURCE_UPDATE");
        failLog("DATASOURCE_DISABLE");
        Map<String, Object> b = body(code);
        b.put("name", "不应生效");
        assertEquals(500, put("/datasources/" + id, b).status());
        assertEquals(500, post("/datasources/" + id + "/disable?version=1", null).status());
        var d = datasources.findById(id).orElseThrow();
        assertEquals(code, d.name());
        assertTrue(d.enabled());
        assertEquals(1, d.version());
    }

    @Test
    void permissionReplacementRollsBackIfDatasourceChangesAfterValidationRead() {
        long ds = insertDatasource(uniq("race"), "mysql", Env.TEST, Map.of("host", "h", "username", "u"), Map.of());
        long subject = adminId(adminName);
        doAnswer(inv -> {
            var observed = inv.callRealMethod();
            // 读到旧配置后，另一个会话在写授权进入事务前已提交生产环境变更。
            try (var connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                 var stmt = connection.prepareStatement(
                         "UPDATE hub_datasource SET env = 'prod', version = version + 1 WHERE id = ?")) {
                stmt.setLong(1, ds);
                stmt.executeUpdate();
            }
            return observed;
        }).when(sources).permissionSources(List.of(ds));
        var item = Map.of("datasourceId", ds, "datasourceVersion", 1, "statements", List.of("UPDATE"),
                "writeSchemas", List.of("app"));
        Resp response = putExact("/permissions?subjectType=ADMIN&subjectId=" + subject,
                Map.of("version", 1, "items", List.of(item)));
        assertEquals(409, response.status(), response.body());
        assertEquals("VERSION_CONFLICT", json(response).get("code").asString());
        assertEquals(Env.PROD, datasources.findById(ds).orElseThrow().env());
        assertEquals(1, count("SELECT permission_version FROM hub_admin WHERE id = ?", subject));
        assertEquals(0, count("SELECT COUNT(*) FROM hub_permission WHERE subject_type = 'ADMIN' AND subject_id = ?", subject));
        assertEquals(0, count("SELECT COUNT(*) FROM hub_admin_log WHERE action = 'PERMISSION_REPLACE' "
                + "AND target_type = 'ADMIN' AND target_id = ?", subject));
    }

    @Test
    void expandedWriteLocksTheDatasourceUntilPermissionCommit() {
        long ds = insertDatasource(uniq("lock"), "mysql", Env.TEST, Map.of("host", "h", "username", "u"), Map.of());
        long read = insertDatasource(uniq("read"), "mysql", Env.TEST, Map.of("host", "h", "username", "u"), Map.of());
        AtomicInteger conflict = new AtomicInteger();
        doAnswer(inv -> {
            // 已写入授权，事务尚未提交。另一连接此时必须无法修改同一行。
            try (var connection = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
                 var stmt = connection.prepareStatement("SELECT id FROM hub_datasource WHERE id = ? FOR UPDATE NOWAIT")) {
                stmt.setLong(1, read);
                stmt.executeQuery().close();
                stmt.setLong(1, ds);
                try {
                    stmt.executeQuery().close();
                } catch (SQLException e) {
                    conflict.set(e.getErrorCode());
                }
            }
            return inv.callRealMethod();
        }).when(adminLog).insert(anyLong(), anyString(), eq("PERMISSION_REPLACE"), anyString(), any(), any());
        var item = Map.of("datasourceId", ds, "datasourceVersion", 1, "statements", List.of("INSERT"),
                "writeSchemas", List.of("app"));
        var readOnly = Map.of("datasourceId", read, "statements", List.of("SELECT"));
        Resp response = putExact("/permissions?subjectType=ADMIN&subjectId=" + adminId(adminName),
                Map.of("version", 1, "items", List.of(item, readOnly)));
        assertEquals(204, response.status(), response.body());
        assertEquals(3572, conflict.get(), "应触发 MySQL ER_LOCK_NOWAIT");
    }

    @Test
    void c9TokenChangesRolledBackWhenLogFails() {
        failLog("TOKEN_CREATE");
        String user = uniq("u");
        assertEquals(500, post("/tokens", Map.of("userName", user)).status());
        assertEquals(0, count("SELECT COUNT(*) FROM hub_token WHERE user_name = ?", user));

        reset(adminLog);
        long tokenId = json(post("/tokens", Map.of("userName", user))).get("token").get("id").asLong();
        long ds = json(post("/datasources", body(uniq("c9")))).get("id").asLong();
        failLog("PERMISSION_REPLACE");
        failLog("TOKEN_DISABLE");
        assertEquals(500, putExact("/permissions?subjectType=TOKEN&subjectId=" + tokenId,
                Map.of("version", 1, "items", List.of(Map.of("datasourceId", ds))))
                .status());
        assertEquals(0, count("SELECT COUNT(*) FROM hub_permission WHERE subject_type = 'TOKEN' AND subject_id = ?", tokenId));
        assertEquals(1, count("SELECT permission_version FROM hub_token WHERE id = ?", tokenId));
        assertEquals(500, post("/tokens/" + tokenId + "/disable", null).status());
        assertEquals(1, count("SELECT enabled FROM hub_token WHERE id = ?", tokenId));
    }

    @Test
    void c9RefreshFailureAfterCommitDoesNotFailRequest() {
        // 只让请求线程里的刷新失败，定时刷新照常
        doAnswer(inv -> {
            if (Thread.currentThread().getName().startsWith("scheduling")) {
                return inv.callRealMethod();
            }
            throw new IllegalStateException("模拟刷新失败");
        }).when(runtime).refreshNow();
        String code = uniq("c9");
        assertEquals(201, post("/datasources", body(code)).status());
        assertEquals(1, count("SELECT COUNT(*) FROM hub_datasource WHERE code = ?", code));
    }
}
