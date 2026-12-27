package com.mcphub.server.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Connector;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.ToolUserException;
import com.mcphub.server.HubProperties;
import com.mcphub.server.admin.DatasourceService;
import com.mcphub.server.crypto.SecretCipher;
import com.mcphub.server.store.DatasourceRepository;
import com.mcphub.server.support.FakeConnectorConfig;
import com.mcphub.server.support.MySqlTestBase;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

@Transactional
class DatasourceRefreshIT extends MySqlTestBase {
    @Autowired DatasourceRepository repo;
    @Autowired SecretCipher cipher;
    @Autowired DatasourceService service;
    @Autowired List<Connector> connectors;
    @Autowired HubProperties properties;
    private DatasourceRuntime runtime;

    @BeforeEach
    void setup() {
        // 独立快照，避免将事务内的测试数据发布到共用的运行时。
        runtime = new DatasourceRuntime(repo, connectors, properties, Clock.systemUTC(), Runnable::run);
    }

    @AfterEach
    void shutdown() {
        runtime.shutdown();
    }

    private String insert(String name) {
        String code = "ds-" + UUID.randomUUID();
        repo.insert(new DatasourceDef(0, code, name, FakeConnectorConfig.TYPE, Env.TEST, null,
                Map.of("url", "fake://one"), Map.of("password", "test-only"), GuardOverrides.none(), true, false, 0));
        return code;
    }

    @Test
    void reusesUnchangedDefinitionsAndDetectsOutOfBandEditsAndDeletes() {
        String a = insert("甲");
        String b = insert("乙");
        runtime.refreshNow();
        var old = runtime.find(a).orElseThrow();
        var stable = runtime.find(b).orElseThrow();
        var live = runtime.handle(old);
        runtime.refreshNow();
        assertSame(stable, runtime.find(b).orElseThrow());
        assertSame(live, runtime.handle(old));

        // 版本与时间戳都没变，不能继续交出旧配置。
        jdbc.sql("UPDATE hub_datasource SET config=JSON_OBJECT('url','fake://two'), updated_at=updated_at WHERE code=?")
                .param(a).update();
        runtime.refreshNow();
        var moved = runtime.find(a).orElseThrow();
        assertEquals("fake://two", moved.config().get("url"));
        assertSame(stable, runtime.find(b).orElseThrow());
        assertNotSame(live, runtime.handle(moved));
        assertThrows(ToolUserException.class, () -> runtime.handle(old));

        jdbc.sql("UPDATE hub_datasource SET env='invalid' WHERE code=?").param(a).update();
        runtime.refreshNow();
        assertTrue(runtime.find(a).isEmpty());
        jdbc.sql("UPDATE hub_datasource SET env='test' WHERE code=?").param(a).update();
        runtime.refreshNow();
        assertTrue(runtime.find(a).isPresent());
        jdbc.sql("UPDATE hub_datasource SET enabled=0 WHERE code=?").param(a).update();
        runtime.refreshNow();
        assertTrue(runtime.find(a).isEmpty());
        jdbc.sql("DELETE FROM hub_datasource WHERE code=?").param(b).update();
        runtime.refreshNow();
        assertTrue(runtime.find(b).isEmpty());
    }

    @Test
    void detectsCredentialDamageAndRepairWithoutBumpingVersion() {
        String code = insert("连接");
        runtime.refreshNow();
        var def = runtime.find(code).orElseThrow();
        var old = runtime.handle(def);
        var secret = jdbc.sql("SELECT secret_config FROM hub_datasource WHERE code=?").param(code).query(String.class).single();
        jdbc.sql("UPDATE hub_datasource SET secret_config='invalid', updated_at=updated_at WHERE code=?").param(code).update();
        runtime.refreshNow();
        assertTrue(runtime.find(code).orElseThrow().secretsBroken());
        assertThrows(ToolUserException.class, () -> runtime.handle(def));
        jdbc.sql("UPDATE hub_datasource SET secret_config=?, updated_at=updated_at WHERE code=?").params(secret, code).update();
        runtime.refreshNow();
        var repaired = runtime.find(code).orElseThrow();
        assertFalse(repaired.secretsBroken());
        assertNotSame(old, runtime.handle(repaired));
    }

    @Test
    void invalidJsonShapesAreIsolatedAndRepairsAreVisible() {
        String damaged = insert("损坏");
        String working = insert("正常");
        runtime.refreshNow();
        long id = runtime.find(damaged).orElseThrow().id();
        var unchanged = runtime.find(working).orElseThrow();
        for (String malformed : List.of("null", "{\"url\":null}", "{\"url\":[\"private-value\"]}")) {
            jdbc.sql("UPDATE hub_datasource SET config=? WHERE id=?").params(malformed, id).update();
            runtime.refreshNow();
            assertTrue(runtime.refreshStatus().ok());
            assertTrue(runtime.find(damaged).isEmpty());
            assertNotNull(repo.findStored(id).orElseThrow().loadError());
            assertSame(unchanged, runtime.find(working).orElseThrow());
        }
        jdbc.sql("UPDATE hub_datasource SET config=JSON_OBJECT('url','fake://fixed'), guard='null' WHERE id=?")
                .param(id).update();
        runtime.refreshNow();
        assertTrue(runtime.find(damaged).isEmpty());
        jdbc.sql("UPDATE hub_datasource SET guard=NULL, secret_config=? WHERE id=?")
                .params(cipher.encrypt(id, "null"), id).update();
        runtime.refreshNow();
        var restored = runtime.find(damaged).orElseThrow();
        assertEquals("fake://fixed", restored.config().get("url"));
        assertEquals(GuardOverrides.none(), restored.guard());
        assertTrue(restored.secretsBroken());
        assertTrue(restored.secrets().isEmpty());
        assertThrows(ToolUserException.class, () -> runtime.handle(restored));
    }

    @Test
    void reusedSnapshotCannotBeMutatedByCallers() {
        String code = insert("配置");
        jdbc.sql("UPDATE hub_datasource SET guard=? WHERE code=?")
                .params("{\"extraMaskRules\":[{\"columnPattern\":\"phone\",\"strategy\":\"FULL\"}]}", code).update();
        runtime.refreshNow();
        var d = runtime.find(code).orElseThrow();
        assertThrows(UnsupportedOperationException.class, () -> d.config().put("url", "fake://old"));
        assertThrows(UnsupportedOperationException.class, () -> d.secrets().clear());
        assertThrows(UnsupportedOperationException.class, () -> d.guard().extraMaskRules().clear());
        assertThrows(UnsupportedOperationException.class, () -> runtime.list().clear());
    }

    @Test
    void largeChangesAreReadInBatchesAndUnchangedSnapshotsOnlyReadTheIndex() {
        String stable = insert("不变");
        runtime.refreshNow();
        var kept = runtime.find(stable).orElseThrow();
        String prefix = "ref-" + UUID.randomUUID() + "-";
        jdbc.sql("INSERT INTO hub_datasource(code, name, type, env, config, enabled) "
                        + "WITH RECURSIVE seq AS (SELECT 1 AS n UNION ALL SELECT n+1 FROM seq WHERE n < 201) "
                        + "SELECT CONCAT(?,n), '新增', ?, 'test', JSON_OBJECT('url','fake://two'), 1 FROM seq")
                .params(prefix, FakeConnectorConfig.TYPE).update();
        long before = selects();
        runtime.refreshNow();
        assertEquals(4, selects() - before);
        assertEquals(201, runtime.list().stream().filter(d -> d.code().startsWith(prefix)).count());
        assertSame(kept, runtime.find(stable).orElseThrow());
        var list = runtime.list();
        before = selects();
        runtime.refreshNow();
        assertEquals(1, selects() - before);
        assertSame(list, runtime.list());
        jdbc.sql("DELETE FROM hub_datasource WHERE code LIKE ?").param(prefix + "%").update();
        before = selects();
        runtime.refreshNow();
        assertEquals(1, selects() - before);
        assertTrue(runtime.list().stream().noneMatch(d -> d.code().startsWith(prefix)));
    }

    @Test
    void adminSearchKeepsJavaCaseFoldingAndEnvironmentWhitespaceRules() {
        String marker = UUID.randomUUID().toString().substring(0, 8);
        String code = insert("İSTANBUL " + marker);
        assertEquals(List.of(code), service.list(null, null, "İstanbul " + marker).stream()
                .map(DatasourceService.DatasourceView::code).toList());
        jdbc.sql("UPDATE hub_datasource SET env=? WHERE code=?").params("\ttEst\n", code).update();
        assertEquals(List.of(code), service.list(null, "test", marker).stream()
                .map(DatasourceService.DatasourceView::code).toList());
    }

    @Test
    void adminListReadsStampsInTheSameQueryAndMatchesLiteralCharacters() {
        String marker = UUID.randomUUID().toString().substring(0, 8);
        String match = insert("名称" + marker + "%_ABC");
        insert("名称" + marker + "xyzabc");
        long before = selects();
        var found = service.list(FakeConnectorConfig.TYPE, "TEST", marker + "%_abc");
        long after = selects();
        assertEquals(1, found.size());
        assertEquals(match, found.getFirst().code());
        assertNotNull(found.getFirst().updatedAt());
        assertNotNull(found.getFirst().createdAt());
        assertEquals(1, after - before);
    }

    private long selects() {
        return jdbc.sql("SHOW SESSION STATUS LIKE 'Com_select'").query((rs, n) -> rs.getLong(2)).single();
    }
}
