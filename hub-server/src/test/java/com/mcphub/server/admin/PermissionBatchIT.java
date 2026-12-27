package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.admin.PermissionController.PermissionItem;
import com.mcphub.server.admin.PermissionController.PermissionSet;
import com.mcphub.server.store.AdminRepository;
import com.mcphub.server.support.MySqlTestBase;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

// 用同一数据库会话的计数器检查往返次数，避免用机器负载敏感的耗时做断言。
@Transactional
class PermissionBatchIT extends MySqlTestBase {

    @Autowired
    PermissionController controller;

    @Autowired
    AdminRepository admins;

    @Test
    void writeExpansionsCheckEveryBatchWithoutPerRowQueries() {
        String prefix = "writes-" + UUID.randomUUID();
        long id = admins.insert(prefix, "fixture");
        var admin = admins.findById(id).orElseThrow();
        var ids = createSources(prefix, "mysql", "{\"allowedSchemas\":\"app,log\"}");
        var initial = ids.stream().map(ds -> new PermissionItem(ds, List.of("INSERT"), List.of(), List.of("app"),
                false, false, 1L)).toList();
        long selects = counter("Com_select");
        controller.replace("ADMIN", id, new PermissionSet(1L, initial), admin);
        long reads = counter("Com_select") - selects;
        assertTrue(reads < 15, "查询次数 " + reads);
        var saved = controller.get("ADMIN", id);
        assertEquals(205, saved.items().size());
        jdbc.sql("UPDATE hub_datasource SET version = 2 WHERE id = ?").param(ids.getLast()).update();
        var expanded = ids.stream().map(ds -> new PermissionItem(ds, List.of("INSERT"), List.of(), List.of("app", "log"),
                false, false, 1L)).toList();
        var failure = assertThrows(ApiException.class,
                () -> controller.replace("ADMIN", id, new PermissionSet(saved.version(), expanded), admin));
        assertEquals("VERSION_CONFLICT", failure.detailCode());
        assertEquals(saved.items(), controller.get("ADMIN", id).items());
    }

    @Test
    void largeReplacementBatchesReadsAndWritesAndRejectsDuplicatesAcrossBatches() {
        String prefix = "batch-" + UUID.randomUUID();
        long id = admins.insert(prefix, "fixture");
        var admin = admins.findById(id).orElseThrow();
        var items = createSources(prefix, "redis", "{\"allowedKeyPrefixes\":\"cart:\"}").stream()
                .map(ds -> new PermissionItem(ds, List.of(), List.of("cart:item:"), List.of(), false))
                .toList();
        long version = controller.get("ADMIN", id).version();
        long selects = counter("Com_select");
        long inserts = counter("Com_insert");
        controller.replace("ADMIN", id, new PermissionSet(version, new ArrayList<>(items)), admin);
        long reads = counter("Com_select") - selects;
        long writes = counter("Com_insert") - inserts;
        PermissionSet saved = controller.get("ADMIN", id);
        assertEquals(version + 1, saved.version());
        assertEquals(205, saved.items().size());
        assertTrue(saved.items().stream().allMatch(p -> p.readSchemas().equals(List.of("cart:item:"))));
        assertTrue(reads < 15, "查询次数 " + reads);
        assertTrue(writes < 10, "插入次数 " + writes);

        var duplicate = new ArrayList<>(items);
        duplicate.add(items.getFirst());
        var failure = assertThrows(ApiException.class,
                () -> controller.replace("ADMIN", id, new PermissionSet(saved.version(), duplicate), admin));
        assertTrue(failure.getMessage().contains("重复"));
        assertEquals(saved, controller.get("ADMIN", id));
    }

    private List<Long> createSources(String prefix, String type, String config) {
        jdbc.sql("""
                INSERT INTO hub_datasource (code, name, type, env, config)
                WITH RECURSIVE seq(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM seq WHERE n < 205)
                SELECT CONCAT(?, n), 'fixture', ?, 'test', ? FROM seq
                """).params(prefix, type, config).update();
        return jdbc.sql("SELECT id FROM hub_datasource WHERE code LIKE ? ORDER BY id DESC")
                .param(prefix + "%").query(Long.class).list();
    }

    private long counter(String name) {
        return jdbc.sql("SHOW SESSION STATUS LIKE ?").param(name).query((rs, n) -> rs.getLong(2)).single();
    }
}
