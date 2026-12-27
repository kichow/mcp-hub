package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Caller;
import com.mcphub.core.DatasourceDef;
import com.mcphub.server.crypto.SecretCipher;
import com.mcphub.server.crypto.SecretFormatMigrator;
import com.mcphub.server.mcp.DispatchOutcome;
import com.mcphub.server.mcp.ToolDispatcher;
import com.mcphub.server.runtime.DatasourceRuntime;
import com.mcphub.server.store.PermissionRepository;
import com.mcphub.server.support.LegacySecretFormat;
import com.mcphub.server.support.MySqlTestBase;
import com.mcphub.server.support.ReadGrants;
import com.mcphub.server.token.TokenService;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * C15：升级前用旧格式保存的数据源，升级后仍能解密、测试连接、执行查询；启动迁移把它换成新格式后照常可用。
 */
class LegacySecretIT extends AdminApiTestBase {

    private static final String RO_USER = "legacy_ro";
    private static final String RO_PASSWORD = "legacy-ro-Secret-1";

    @Autowired
    SecretCipher cipher;

    @Autowired
    SecretFormatMigrator migrator;

    @Autowired
    DatasourceRuntime runtime;

    @Autowired
    ToolDispatcher dispatcher;

    @Autowired
    TokenService tokens;

    @Autowired
    PermissionRepository permissions;

    private Map<String, String> config() {
        return Map.of("host", MYSQL.getHost(), "port", String.valueOf(MYSQL.getMappedPort(3306)),
                "defaultSchema", "legacy_app", "allowedSchemas", "legacy_app", "username", RO_USER);
    }

    private String storedSecret(long id) {
        return jdbc.sql("SELECT secret_config FROM hub_datasource WHERE id = ?").param(id).query(String.class).single();
    }

    @Test
    void c15LegacyRowStillWorksAndIsMigrated() throws Exception {
        try (Connection c = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE IF NOT EXISTS legacy_app");
            s.execute("CREATE TABLE IF NOT EXISTS legacy_app.t (id int PRIMARY KEY)");
            s.execute("INSERT IGNORE INTO legacy_app.t VALUES (1)");
            s.execute("CREATE USER IF NOT EXISTS '" + RO_USER + "'@'%' IDENTIFIED BY '" + RO_PASSWORD + "'");
            s.execute("GRANT SELECT ON legacy_app.* TO '" + RO_USER + "'@'%'");
        }
        // 模拟升级前写入的行：secret_config 是旧格式
        String code = uniq("legacy");
        String legacy = LegacySecretFormat.encrypt(MySqlTestBase.TEST_MASTER_KEY,
                "{\"password\":\"" + RO_PASSWORD + "\"}", null);
        jdbc.sql("INSERT INTO hub_datasource (code, name, type, env, config, secret_config, guard) "
                        + "VALUES (?, ?, 'mysql', 'test', ?, ?, '{}')")
                .params(code, code, mapper.writeValueAsString(config()), legacy).update();
        long id = jdbc.sql("SELECT id FROM hub_datasource WHERE code = ?").param(code).query(Long.class).single();

        // 升级后直接读：能解密，不要求重填
        DatasourceDef def = datasources.findById(id).orElseThrow();
        assertFalse(def.secretsBroken());
        assertEquals(RO_PASSWORD, def.secrets().get("password"));
        assertFalse(json(get("/datasources/" + id)).get("needsSecretReentry").asBoolean());
        assertUsable(id, code);
        // 关闭 hub.crypto.accept-legacy-secrets 时，旧格式按需要重填处理
        var strict = new com.mcphub.server.store.DatasourceRepository(jdbc, mapper,
                new SecretCipher(com.mcphub.server.crypto.MasterKey.fromEnv(MySqlTestBase.TEST_MASTER_KEY), false));
        assertTrue(strict.findById(id).orElseThrow().secretsBroken());

        // 启动迁移：换成新格式，版本号不变（不触发句柄重开），照常可用
        migrator.migrate();
        String migrated = storedSecret(id);
        assertTrue(cipher.isCurrentFormat(id, migrated));
        assertEquals(def.version(), datasources.findById(id).orElseThrow().version());
        assertEquals(RO_PASSWORD, datasources.findById(id).orElseThrow().secrets().get("password"));
        assertUsable(id, code);
        // 再跑一次不再改动
        migrator.migrate();
        assertEquals(migrated, storedSecret(id));
    }

    @Test
    void c15CiphertextCopiedToAnotherRowIsRejected() {
        long a = insertDatasource(uniq("aad"), "mysql", com.mcphub.core.Env.TEST, config(), Map.of("password", "pw-a"));
        long b = insertDatasource(uniq("aad"), "mysql", com.mcphub.core.Env.TEST, config(), Map.of("password", "pw-b"));
        assertTrue(cipher.isCurrentFormat(a, storedSecret(a)));
        // 把 a 的密文拷到 b：关联数据是数据源 id，b 解不开
        jdbc.sql("UPDATE hub_datasource SET secret_config = ? WHERE id = ?").params(storedSecret(a), b).update();
        assertTrue(datasources.findById(b).orElseThrow().secretsBroken());
        assertEquals("pw-a", datasources.findById(a).orElseThrow().secrets().get("password"));
    }

    private void assertUsable(long id, String code) {
        Resp test = post("/datasources/test", Map.of("id", id, "type", "mysql", "env", "test", "config", config()));
        assertTrue(json(test).get("ok").asBoolean(), test.body());
        runtime.refreshNow();
        var issued = tokens.issue(uniq("u"), null, null);
        ReadGrants.replace(permissions, issued.id(), Set.of(id));
        DispatchOutcome o = dispatcher.dispatch("sql_query", Map.of("datasource", code, "sql", "SELECT id FROM t"),
                new Caller(issued.id(), "u"), "127.0.0.1");
        assertFalse(o.error(), String.valueOf(o.content()));
    }
}
