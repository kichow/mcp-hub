package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.store.AdminRepository;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * C1、C8：初始管理员密码在创建前校验，示例密码、过短、超过 bcrypt 72 字节都启动失败并指明 HUB_ADMIN_PASSWORD。
 */
class AdminBootstrapPasswordTest {

    private final AtomicInteger inserts = new AtomicInteger();

    private AdminBootstrap bootstrap(String password, long existing) {
        AdminRepository repo = new AdminRepository(null) {
            @Override
            public long countWithPassword() {
                return existing;
            }

            @Override
            public long insert(String username, String passwordHash) {
                inserts.incrementAndGet();
                return 1;
            }
        };
        return new AdminBootstrap(repo, "root", password);
    }

    private void assertRejected(String password, String hint) {
        var e = assertThrows(IllegalStateException.class, () -> bootstrap(password, 0).run(null));
        assertTrue(e.getMessage().contains("HUB_ADMIN_PASSWORD"), e.getMessage());
        assertTrue(e.getMessage().contains(hint), e.getMessage());
        assertEquals(0, inserts.get());
    }

    @Test
    void c1RejectsExamplePassword() {
        assertRejected("change-me-admin-password", "示例");
        assertRejected("Change-Me-whatever-123", "示例");
    }

    @Test
    void c1RejectsShortPassword() {
        assertRejected("Short-pw-11", "12");
    }

    @Test
    void c8RejectsPasswordOver72Bytes() {
        // 25 个汉字 = 75 字节，字符数不到 72 也要拒绝
        assertRejected("密".repeat(25), "72");
        assertRejected("a".repeat(73), "72");
    }

    @Test
    void acceptsStrongPassword() {
        assertDoesNotThrow(() -> bootstrap("a".repeat(72), 0).run(null));
        assertDoesNotThrow(() -> bootstrap("Strong-pass-123", 0).run(null));
        assertEquals(2, inserts.get());
    }

    @Test
    void ignoredWhenAdminsExist() {
        // 管理员表非空时初始密码不再使用，也不校验
        assertDoesNotThrow(() -> bootstrap("change-me-admin-password", 1).run(null));
        assertEquals(0, inserts.get());
    }
}
