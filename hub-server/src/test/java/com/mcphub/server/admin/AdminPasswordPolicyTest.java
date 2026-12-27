package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * 启动校验和修改密码共用的密码规则。
 */
class AdminPasswordPolicyTest {

    @Test
    void rejectsEachRule() {
        assertTrue(AdminPasswordPolicy.violation("change-me-please-123").contains("change-me"));
        assertTrue(AdminPasswordPolicy.violation("CHANGE-ME-please-123").contains("change-me"));
        assertTrue(AdminPasswordPolicy.violation("Change-Me-Please-123").contains("change-me"));
        assertTrue(AdminPasswordPolicy.violation(" ".repeat(12)).contains("空白"));
        assertTrue(AdminPasswordPolicy.violation("\t 　".repeat(4)).contains("空白"));
        assertTrue(AdminPasswordPolicy.violation("Short-pw-11").contains("12"));
        assertTrue(AdminPasswordPolicy.violation("密".repeat(25)).contains("72"));
        assertTrue(AdminPasswordPolicy.violation("a".repeat(73)).contains("72"));
    }

    @Test
    void acceptsValidPasswords() {
        for (String ok : List.of("Strong-pass-123", "a".repeat(72), "密".repeat(24), "my change-me pw", " pad spaces ok ")) {
            assertNull(AdminPasswordPolicy.violation(ok), ok);
        }
    }

    @Test
    void rulesTextListsEveryRule() {
        assertNotNull(AdminPasswordPolicy.RULES);
        for (String rule : List.of("12", "72", "change-me", "空白")) {
            assertTrue(AdminPasswordPolicy.RULES.contains(rule), AdminPasswordPolicy.RULES);
        }
    }
}
