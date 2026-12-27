package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.store.AdminRepository;
import com.mcphub.server.store.AdminRole;
import com.mcphub.server.support.MySqlTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = {"hub.admin.initial-user=root", "hub.admin.initial-password=S3cret!pw-long"})
class AdminBootstrapIT extends MySqlTestBase {

    @Autowired
    AdminBootstrap bootstrap;

    @Autowired
    AdminRepository admins;

    @Test
    void createsInitialAdminOnce() {
        // 容器被多个测试类共用，先清空管理员表，避免依赖执行顺序
        jdbc.sql("DELETE FROM hub_admin").update();
        assertDoesNotThrow(() -> bootstrap.run(null));
        assertEquals(1, admins.count());
        var row = admins.findByUsername("root").orElseThrow();
        assertTrue(new BCryptPasswordEncoder().matches("S3cret!pw-long", row.passwordHash()));
        assertTrue(row.active());
        assertDoesNotThrow(() -> bootstrap.run(null));
        assertEquals(1, admins.count());
    }

    @Test
    void createsInitialAdminWhenOnlyApplicantsExist() {
        jdbc.sql("DELETE FROM hub_admin").update();
        jdbc.sql("INSERT INTO hub_admin (username, password_hash, role, status, feishu_union_id) "
                + "VALUES ('applicant', NULL, 'MEMBER', 'PENDING', 'on_applicant')").update();
        assertDoesNotThrow(() -> bootstrap.run(null));
        var row = admins.findByUsername("root").orElseThrow();
        assertEquals(AdminRole.ADMIN, row.role());
        assertTrue(row.active());
    }
}
