package com.mcphub.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.server.crypto.MasterKey;
import com.mcphub.server.crypto.SecretCipher;
import com.mcphub.server.support.MySqlTestBase;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

class DatasourceRepositoryIT extends MySqlTestBase {

    @Autowired
    DatasourceRepository repo;

    @Autowired
    JsonMapper mapper;

    private static DatasourceDef def(String code, GuardOverrides guard) {
        return new DatasourceDef(0, code, "名称", "mysql", Env.PROD, "备注", Map.of("host", "h", "port", "3306"),
                Map.of("password", "p@ss"), guard, true, false, 0);
    }

    private static String code() {
        return "ds_" + UUID.randomUUID().toString().substring(0, 8);
    }

    @Test
    void secretsStoredEncrypted() {
        long id = repo.insert(def(code(), GuardOverrides.none()));
        String raw = jdbc.sql("SELECT secret_config FROM hub_datasource WHERE id = ?").param(id).query(String.class).single();
        assertFalse(raw.contains("p@ss"));
        assertEquals("p@ss", repo.findById(id).orElseThrow().secrets().get("password"));
        assertEquals(1, repo.findById(id).orElseThrow().version());
    }

    @Test
    void c3UpdateWithStaleVersionChangesNothing() {
        long id = repo.insert(def(code(), GuardOverrides.none()));
        DatasourceDef d = repo.findById(id).orElseThrow();
        assertTrue(repo.update(new DatasourceDef(id, d.code(), "第一次", d.type(), d.env(), d.remark(), d.config(),
                d.secrets(), d.guard(), true, false, d.version())));
        // 仍用旧版本号：不更新
        assertFalse(repo.update(new DatasourceDef(id, d.code(), "第二次", d.type(), d.env(), d.remark(), d.config(),
                d.secrets(), d.guard(), true, false, d.version())));
        assertEquals("第一次", repo.findById(id).orElseThrow().name());
        assertEquals(2, repo.findById(id).orElseThrow().version());
    }

    @Test
    void updateBumpsVersion() {
        long id = repo.insert(def(code(), GuardOverrides.none()));
        DatasourceDef d = repo.findById(id).orElseThrow();
        repo.update(new DatasourceDef(id, d.code(), "新名", d.type(), d.env(), d.remark(), d.config(), d.secrets(),
                d.guard(), true, false, d.version()));
        assertEquals(2, repo.findById(id).orElseThrow().version());
        assertEquals("新名", repo.findById(id).orElseThrow().name());
        assertFalse(repo.setEnabled(id, false, d.version()));
        assertTrue(repo.findById(id).orElseThrow().enabled());
        assertTrue(repo.setEnabled(id, false, 2));
        DatasourceDef after = repo.findById(id).orElseThrow();
        assertEquals(3, after.version());
        assertFalse(after.enabled());
    }

    @Test
    void brokenSecretsDoNotBreakListing() {
        String c = code();
        long id = repo.insert(def(c, GuardOverrides.none()));
        byte[] k = new byte[32];
        k[0] = 9;
        DatasourceRepository other = new DatasourceRepository(jdbc, mapper,
                new SecretCipher(MasterKey.fromEnv(Base64.getEncoder().encodeToString(k))));
        List<DatasourceDef> all = assertDoesNotThrow(other::findAll);
        DatasourceDef row = all.stream().filter(x -> x.id() == id).findFirst().orElseThrow();
        assertTrue(row.secretsBroken());
        assertTrue(row.secrets().isEmpty());
        assertTrue(other.findById(id).orElseThrow().secretsBroken());
    }

    @Test
    void guardOverridesRoundTrip() {
        GuardOverrides g = new GuardOverrides(50, 500, 3, PrecheckMode.WARN, 1000L, true,
                List.of(new MaskRule("(?i).*card.*", MaskStrategy.FULL)));
        long id = repo.insert(def(code(), g));
        assertEquals(g, repo.findById(id).orElseThrow().guard());
    }

    @Test
    void nullGuardBecomesNone() {
        long id = repo.insert(def(code(), null));
        assertNotNull(repo.findById(id).orElseThrow().guard());
    }

    @Test
    void existsByCode() {
        String c = code();
        assertFalse(repo.existsByCode(c));
        repo.insert(def(c, GuardOverrides.none()));
        assertTrue(repo.existsByCode(c));
    }
}
