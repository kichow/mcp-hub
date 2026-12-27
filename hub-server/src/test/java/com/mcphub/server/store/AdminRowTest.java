package com.mcphub.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class AdminRowTest {

    private static AdminRow row(long id, String username, String feishuName) {
        return new AdminRow(id, username, null, AdminRole.MEMBER, AdminStatus.ACTIVE, 0, "on_x", feishuName, null, null);
    }

    @Test
    void operatorNameAddsIdToFeishuName() {
        assertEquals("张三 #5", row(5, "feishu-0123456789", "张三").operatorName());
        // 界面上的显示名不变
        assertEquals("张三", row(5, "feishu-0123456789", "张三").displayName());
    }

    @Test
    void operatorNameFallsBackToUsername() {
        assertEquals("admin", row(1, "admin", null).operatorName());
        assertEquals("admin", row(1, "admin", "  ").operatorName());
    }

    @Test
    void longFeishuNameIsCutToFitLogColumn() {
        // 飞书姓名最长 64 个字符，加上「 #id」后不能超过操作日志列的 64 个字符，也不能切开代理对
        String name = "名".repeat(60) + "😀".repeat(4);
        String op = row(123456, "u", name).operatorName();
        assertTrue(op.endsWith(" #123456"), op);
        assertEquals(64, op.codePointCount(0, op.length()));
        assertEquals("名".repeat(56) + " #123456", op);
        String emoji = "😀".repeat(64);
        String op2 = row(7, "u", emoji).operatorName();
        assertEquals("😀".repeat(61) + " #7", op2);
    }
}
