package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JsonNode;

/**
 * 修改密码。当前密码校验计入登录限流，成功后该管理员全部会话失效并写操作日志。
 */
class AdminPasswordIT extends AdminApiTestBase {

    private static final String NEW_PASSWORD = "New-admin-pw-12!";

    private static String ip() {
        return "10.78." + (int) (Math.random() * 250) + "." + (int) (Math.random() * 250);
    }

    private Resp change(String cookie, String current, String next, String ip) {
        return http(HttpMethod.POST, "/admin/api/me/password", cookie,
                Map.of("currentPassword", current, "newPassword", next), "X-Forwarded-For", ip);
    }

    private Resp login(String user, String password, String ip) {
        return http(HttpMethod.POST, "/admin/api/login", null, Map.of("username", user, "password", password),
                "X-Forwarded-For", ip);
    }

    private long adminId() {
        return admins.findByUsername(adminName).orElseThrow().id();
    }

    @Autowired
    AdminSession session;

    @Test
    void accountWithoutPasswordCannotChangePassword() {
        String name = "nopw-" + java.util.UUID.randomUUID().toString().substring(0, 12);
        jdbc.sql("INSERT INTO hub_admin (username, password_hash, role, status) VALUES (?, NULL, 'MEMBER', 'ACTIVE')")
                .param(name).update();
        createdAdmins.add(name);
        long id = admins.findByUsername(name).orElseThrow().id();
        String cookie = "hub_admin=" + session.issue(id, 0);
        String ip = ip();
        Resp r = change(cookie, "whatever-pw-1!", NEW_PASSWORD, ip);
        assertEquals(409, r.status(), r.body());
        assertEquals("当前账号没有密码，不能修改密码", json(r).get("message").asString());
        // 不占用限流次数
        assertEquals(0L, jdbc.sql("SELECT COUNT(*) FROM hub_login_failure WHERE subject = ? OR subject LIKE ?")
                .params(ip, name + "%").query(Long.class).single());
        // 会话不受影响
        assertEquals(200, http(HttpMethod.GET, "/admin/api/me", cookie, null).status());
    }

    @Test
    void changesPasswordAndInvalidatesAllSessions() {
        String second = loginCookie(adminName, PASSWORD);
        Resp r = change(adminCookie, PASSWORD, NEW_PASSWORD, ip());
        assertEquals(204, r.status(), r.body());
        // 本次响应清除 Cookie
        String setCookie = r.headers().getFirst(HttpHeaders.SET_COOKIE);
        assertTrue(setCookie != null && setCookie.startsWith("hub_admin=;") && setCookie.contains("Max-Age=0"),
                String.valueOf(setCookie));
        // 两个浏览器的 Cookie 都立即失效
        assertEquals(401, http(HttpMethod.GET, "/admin/api/me", adminCookie, null).status());
        assertEquals(401, http(HttpMethod.GET, "/admin/api/me", second, null).status());
        // 新密码能登录，旧密码不能
        assertEquals(401, login(adminName, PASSWORD, ip()).status());
        assertEquals(200, login(adminName, NEW_PASSWORD, ip()).status());
    }

    @Test
    void wrongCurrentPasswordCountsTowardsThrottle() {
        String ip = ip();
        for (int i = 0; i < 5; i++) {
            Resp r = change(adminCookie, "wrong-current-" + i, NEW_PASSWORD, ip);
            assertEquals(400, r.status(), r.body());
            JsonNode j = json(r);
            assertEquals("BAD_PASSWORD", j.get("error").asString());
            assertEquals("当前密码不正确", j.get("message").asString());
            assertEquals(4 - i, j.get("remainingAttempts").asInt());
        }
        // 第 6 次即使当前密码正确也被限流
        Resp locked = change(adminCookie, PASSWORD, NEW_PASSWORD, ip);
        assertEquals(429, locked.status(), locked.body());
        assertEquals("TOO_MANY_ATTEMPTS", json(locked).get("error").asString());
        assertTrue(json(locked).get("retryAfterSeconds").asLong() > 0, locked.body());
        // 与登录共用同一套计数：这个 IP 上登录也被锁
        assertEquals(429, login(adminName, PASSWORD, ip).status());
        // 密码没有被改，会话也没有失效
        assertEquals(200, get("/me").status());
        assertEquals(200, login(adminName, PASSWORD, ip()).status());
    }

    @Test
    void rejectsShortAndOver72Bytes() {
        for (String weak : List.of("Short-pw-11", "密".repeat(25))) {
            Resp r = change(adminCookie, PASSWORD, weak, ip());
            assertEquals(400, r.status(), r.body());
            JsonNode j = json(r);
            assertEquals("WEAK_PASSWORD", j.get("error").asString());
            // 提示写明规则
            assertTrue(j.get("message").asString().contains("12"), r.body());
            assertTrue(j.get("message").asString().contains("72"), r.body());
        }
        assertEquals(200, get("/me").status());
        // 边界：24 个汉字恰好 72 字节，可以使用
        assertEquals(204, change(adminCookie, PASSWORD, "密".repeat(24), ip()).status());
        assertEquals(200, login(adminName, "密".repeat(24), ip()).status());
    }

    @Test
    void rejectsExamplePrefixAndBlank() {
        // 与启动校验同一套规则：change-me 开头（不区分大小写）、全是空白都不行
        for (String weak : List.of("change-me-please-123", " ".repeat(12), "CHANGE-ME-please-123",
                "Change-Me-Please-123")) {
            Resp r = change(adminCookie, PASSWORD, weak, ip());
            assertEquals(400, r.status(), "[" + weak + "] " + r.body());
            JsonNode j = json(r);
            assertEquals("WEAK_PASSWORD", j.get("error").asString());
            String message = j.get("message").asString();
            // 提示把全部规则写出来
            for (String rule : List.of("12", "72", "change-me", "空白")) {
                assertTrue(message.contains(rule), message);
            }
        }
        assertEquals(200, get("/me").status());
        assertEquals(200, login(adminName, PASSWORD, ip()).status());
    }

    @Test
    void concurrentWrongCurrentCannotExceedThreshold() throws Exception {
        // 同一 IP 同时发 30 个错误的当前密码：真正校验了当前密码（400）的不超过「登录名 + IP」阈值 5
        String ip = ip();
        int n = 30;
        CyclicBarrier barrier = new CyclicBarrier(n);
        List<Future<Resp>> results = new ArrayList<>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < n; i++) {
                int k = i;
                results.add(pool.submit(() -> {
                    barrier.await();
                    return change(adminCookie, "wrong-current-" + k, NEW_PASSWORD, ip);
                }));
            }
            int checked = 0;
            for (Future<Resp> f : results) {
                Resp r = f.get();
                assertTrue(r.status() == 400 || r.status() == 429, r.status() + " " + r.body());
                if (r.status() == 400) {
                    assertEquals("BAD_PASSWORD", json(r).get("error").asString());
                    checked++;
                }
            }
            assertTrue(checked <= 5, "校验了 " + checked + " 次");
        }
        // 密码没变，会话仍有效
        assertEquals(200, get("/me").status());
        assertEquals(200, login(adminName, PASSWORD, ip()).status());
    }

    @Test
    void rejectsSamePassword() {
        // 基类的默认密码不足 12 位，这里另建一个密码合规的管理员
        String user = newAdmin(NEW_PASSWORD);
        String cookie = loginCookie(user, NEW_PASSWORD);
        Resp r = change(cookie, NEW_PASSWORD, NEW_PASSWORD, ip());
        assertEquals(400, r.status(), r.body());
        assertEquals("SAME_PASSWORD", json(r).get("error").asString());
        assertFalse(json(r).get("message").asString().isBlank());
        // 会话不受影响
        assertEquals(200, http(HttpMethod.GET, "/admin/api/me", cookie, null).status());
    }

    @Test
    void requiresCsrfHeader() {
        Resp r = raw(HttpMethod.POST, "/admin/api/me/password", adminCookie,
                Map.of("currentPassword", PASSWORD, "newPassword", NEW_PASSWORD));
        assertEquals(403, r.status(), r.body());
        // 未登录是 401
        assertEquals(401, change(null, PASSWORD, NEW_PASSWORD, ip()).status());
        // 密码没变
        assertEquals(200, login(adminName, PASSWORD, ip()).status());
    }

    @Test
    void writesAdminLog() {
        long id = adminId();
        assertEquals(204, change(adminCookie, PASSWORD, NEW_PASSWORD, ip()).status());
        List<Map<String, Object>> rows = jdbc.sql("SELECT admin_username, target_type, target_id, detail "
                        + "FROM hub_admin_log WHERE admin_id = ? AND action = 'ADMIN_PASSWORD_CHANGE'")
                .param(id).query().listOfRows();
        assertEquals(1, rows.size());
        Map<String, Object> row = rows.get(0);
        assertEquals(adminName, row.get("admin_username"));
        assertEquals("ADMIN", row.get("target_type"));
        assertEquals(id, ((Number) row.get("target_id")).longValue());
        // 操作日志不含密码
        String detail = String.valueOf(row.get("detail"));
        assertFalse(detail.contains(PASSWORD) || detail.contains(NEW_PASSWORD), detail);
        jdbc.sql("DELETE FROM hub_admin_log WHERE admin_id = ?").param(id).update();
    }
}
