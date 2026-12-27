package com.mcphub.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.support.MySqlTestBase;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 改密码只在登录态版本仍是请求时的版本时生效。
 */
class AdminRepositoryIT extends MySqlTestBase {

    @Autowired
    AdminRepository admins;

    @Test
    void changePasswordRejectsStaleEpoch() {
        String name = "repo-" + UUID.randomUUID().toString().substring(0, 12);
        long id = admins.insert(name, "old-hash");
        try {
            // 期间已退出登录或在别处改过密码：版本已加一
            admins.bumpSessionEpoch(id);
            assertFalse(admins.changePassword(id, 0, "new-hash"));
            AdminRow row = admins.findById(id).orElseThrow();
            assertEquals("old-hash", row.passwordHash());
            assertEquals(1, row.sessionEpoch());
            // 用当前版本才能改，改后版本再加一
            assertTrue(admins.changePassword(id, 1, "new-hash"));
            row = admins.findById(id).orElseThrow();
            assertEquals("new-hash", row.passwordHash());
            assertEquals(2, row.sessionEpoch());
        } finally {
            jdbc.sql("DELETE FROM hub_admin WHERE id = ?").param(id).update();
        }
    }

    @Test
    void insertCreatesActiveAdmin() {
        String name = "repo-" + UUID.randomUUID().toString().substring(0, 12);
        long id = admins.insert(name, "hash");
        try {
            AdminRow row = admins.findByUsername(name).orElseThrow();
            assertEquals(AdminRole.ADMIN, row.role());
            assertEquals(AdminStatus.ACTIVE, row.status());
            assertTrue(row.active());
            assertTrue(row.hasPassword());
            assertFalse(row.feishuBound());
            assertEquals(name, row.displayName());
        } finally {
            jdbc.sql("DELETE FROM hub_admin WHERE id = ?").param(id).update();
        }
    }
}
