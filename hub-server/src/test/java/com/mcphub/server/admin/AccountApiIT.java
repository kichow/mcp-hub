package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JsonNode;

/**
 * 「管理员」接口：角色限制、审批流转、停用和改角色使旧登录态失效、自保护规则。
 */
class AccountApiIT extends AdminApiTestBase {

    @Autowired
    AdminSession session;

    /** 直接插入一个账号并登记清理，返回主键。 */
    long insertAccount(String role, String status, boolean withPassword) {
        String name = "acc-" + UUID.randomUUID().toString().substring(0, 12);
        jdbc.sql("INSERT INTO hub_admin (username, password_hash, role, status, feishu_union_id, feishu_name) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")
                .params(name, withPassword ? "$2a$10$abcdefghijklmnopqrstuuabcdefghijklmnopqrstuvwxyz01234" : null,
                        role, status, "on_" + name, "飞书" + name).update();
        createdAdmins.add(name);
        return jdbc.sql("SELECT id FROM hub_admin WHERE username = ?").param(name).query(Long.class).single();
    }

    /** 给没有密码、不能登录的账号签发登录 Cookie。 */
    String cookieOf(long id) {
        long epoch = jdbc.sql("SELECT session_epoch FROM hub_admin WHERE id = ?").param(id).query(Long.class).single();
        return "hub_admin=" + session.issue(id, epoch);
    }

    String statusOf(long id) {
        return jdbc.sql("SELECT status FROM hub_admin WHERE id = ?").param(id).query(String.class).single();
    }

    String roleOf(long id) {
        return jdbc.sql("SELECT role FROM hub_admin WHERE id = ?").param(id).query(String.class).single();
    }

    long adminId() {
        return admins.findByUsername(adminName).orElseThrow().id();
    }

    Resp act(String path, String cookie) {
        return http(HttpMethod.POST, "/admin/api/admins/" + path, cookie, null);
    }

    Resp putRole(long id, String cookie, String role) {
        return http(HttpMethod.PUT, "/admin/api/admins/" + id + "/role", cookie, Map.of("role", role));
    }

    String lastLogAction() {
        return jdbc.sql("SELECT action FROM hub_admin_log ORDER BY id DESC LIMIT 1").query(String.class).single();
    }

    @Test
    void memberGets403OnAdminsApi() {
        long member = insertAccount("MEMBER", "ACTIVE", false);
        String cookie = cookieOf(member);
        Resp list = http(HttpMethod.GET, "/admin/api/admins", cookie, null);
        assertEquals(403, list.status());
        assertEquals("{\"error\":\"FORBIDDEN\",\"message\":\"需要管理员权限\"}", list.body());
        Resp approve = act(member + "/approve", cookie);
        assertEquals(403, approve.status());
        assertEquals("{\"error\":\"FORBIDDEN\",\"message\":\"需要管理员权限\"}", approve.body());
    }

    @Test
    void listPutsPendingFirst() {
        insertAccount("MEMBER", "PENDING", false);
        Resp r = http(HttpMethod.GET, "/admin/api/admins", adminCookie, null);
        assertEquals(200, r.status(), r.body());
        JsonNode list = r.json(mapper);
        assertEquals("PENDING", list.get(0).get("status").asString());
        assertFalse(r.body().contains("passwordHash"));
        assertFalse(r.body().contains("feishuUnionId"));
        assertTrue(list.get(0).has("displayName"));
        assertTrue(list.get(0).has("feishuBound"));
    }

    @Test
    void approvePendingMakesActiveMember() {
        long id = insertAccount("MEMBER", "PENDING", false);
        assertEquals(204, act(id + "/approve", adminCookie).status());
        assertEquals("ACTIVE", statusOf(id));
        assertEquals("MEMBER", roleOf(id));
        var log = jdbc.sql("SELECT action, admin_username, target_type, target_id FROM hub_admin_log "
                + "ORDER BY id DESC LIMIT 1").query().singleRow();
        assertEquals("ADMIN_APPROVE", log.get("action"));
        assertEquals(adminName, log.get("admin_username"));
        assertEquals("ADMIN", log.get("target_type"));
        assertEquals(id, ((Number) log.get("target_id")).longValue());
    }

    @Test
    void approveRejectedAllowed() {
        long id = insertAccount("MEMBER", "REJECTED", false);
        assertEquals(204, act(id + "/approve", adminCookie).status());
        assertEquals("ACTIVE", statusOf(id));
    }

    @Test
    void rejectOnlyPending() {
        long pending = insertAccount("MEMBER", "PENDING", false);
        assertEquals(204, act(pending + "/reject", adminCookie).status());
        assertEquals("REJECTED", statusOf(pending));
        assertEquals("ADMIN_REJECT", lastLogAction());
        long active = insertAccount("MEMBER", "ACTIVE", false);
        Resp r = act(active + "/reject", adminCookie);
        assertEquals(409, r.status());
        assertEquals("ACTIVE", statusOf(active));
    }

    @Test
    void unknownIdIs404() {
        assertEquals(404, act("999999999/approve", adminCookie).status());
    }

    @Test
    void disableInvalidatesSessions() {
        long member = insertAccount("MEMBER", "ACTIVE", false);
        String cookie = cookieOf(member);
        assertEquals(200, http(HttpMethod.GET, "/admin/api/me", cookie, null).status());
        assertEquals(204, act(member + "/disable", adminCookie).status());
        assertEquals("ADMIN_DISABLE", lastLogAction());
        assertEquals(401, http(HttpMethod.GET, "/admin/api/me", cookie, null).status());
        assertEquals(204, act(member + "/enable", adminCookie).status());
        assertEquals("ADMIN_ENABLE", lastLogAction());
        // 启用后旧 Cookie 仍然无效
        assertEquals(401, http(HttpMethod.GET, "/admin/api/me", cookie, null).status());
    }

    @Test
    void changeRoleInvalidatesSessions() {
        long member = insertAccount("MEMBER", "ACTIVE", false);
        String cookie = cookieOf(member);
        assertEquals(204, putRole(member, adminCookie, "ADMIN").status());
        assertEquals("ADMIN", roleOf(member));
        var log = jdbc.sql("SELECT action, detail FROM hub_admin_log ORDER BY id DESC LIMIT 1").query().singleRow();
        assertEquals("ADMIN_ROLE_CHANGE", log.get("action"));
        JsonNode detail = mapper.readTree(String.valueOf(log.get("detail")));
        assertEquals("MEMBER", detail.get("from").asString());
        assertEquals("ADMIN", detail.get("to").asString());
        assertEquals(401, http(HttpMethod.GET, "/admin/api/me", cookie, null).status());
        assertEquals(400, putRole(member, adminCookie, "ROOT").status());
    }

    @Test
    void cannotActOnSelf() {
        long self = adminId();
        for (Resp r : List.of(act(self + "/disable", adminCookie), putRole(self, adminCookie, "MEMBER"))) {
            assertEquals(409, r.status());
            assertEquals("不能修改自己的账号", r.json(mapper).get("message").asString());
        }
    }

    @Test
    void cannotRemoveLastPasswordAdmin() {
        long other = insertAccount("ADMIN", "ACTIVE", false);
        String otherCookie = cookieOf(other);
        long target = adminId();
        // 让目标成为唯一的 ACTIVE 密码管理员，结束后恢复其他账号
        List<Long> others = jdbc.sql("SELECT id FROM hub_admin WHERE role = 'ADMIN' AND status = 'ACTIVE' "
                + "AND password_hash IS NOT NULL AND id <> ?").param(target).query(Long.class).list();
        for (long id : others) {
            jdbc.sql("UPDATE hub_admin SET status = 'DISABLED' WHERE id = ?").param(id).update();
        }
        try {
            Resp disable = act(target + "/disable", otherCookie);
            assertEquals(409, disable.status());
            assertEquals("至少要保留一个能用密码登录的管理员", disable.json(mapper).get("message").asString());
            Resp role = putRole(target, otherCookie, "MEMBER");
            assertEquals(409, role.status());
            assertEquals("至少要保留一个能用密码登录的管理员", role.json(mapper).get("message").asString());
            assertEquals("ACTIVE", statusOf(target));
            assertEquals("ADMIN", roleOf(target));
        } finally {
            for (long id : others) {
                jdbc.sql("UPDATE hub_admin SET status = 'ACTIVE' WHERE id = ?").param(id).update();
            }
        }
    }

    @Test
    void canRemovePasswordAdminWhenAnotherRemains() {
        String second = newAdmin(PASSWORD);
        long secondId = admins.findByUsername(second).orElseThrow().id();
        assertEquals(204, act(secondId + "/disable", adminCookie).status());
        assertEquals("DISABLED", statusOf(secondId));
        String third = newAdmin(PASSWORD);
        long thirdId = admins.findByUsername(third).orElseThrow().id();
        assertEquals(204, putRole(thirdId, adminCookie, "MEMBER").status());
        assertEquals("MEMBER", roleOf(thirdId));
    }

    @Test
    void enableRequiresDisabled() {
        long active = insertAccount("MEMBER", "ACTIVE", false);
        assertEquals(409, act(active + "/enable", adminCookie).status());
        assertEquals("ACTIVE", statusOf(active));
    }

    @Test
    void changeRoleRequiresActive() {
        long pending = insertAccount("MEMBER", "PENDING", false);
        assertEquals(409, putRole(pending, adminCookie, "ADMIN").status());
        assertEquals("MEMBER", roleOf(pending));
    }

    @Test
    void changeToSameRoleIsNoOp() {
        long member = insertAccount("MEMBER", "ACTIVE", false);
        String cookie = cookieOf(member);
        long before = jdbc.sql("SELECT COUNT(*) FROM hub_admin_log WHERE target_id = ? AND action = 'ADMIN_ROLE_CHANGE'")
                .param(member).query(Long.class).single();
        assertEquals(204, putRole(member, adminCookie, "MEMBER").status());
        long after = jdbc.sql("SELECT COUNT(*) FROM hub_admin_log WHERE target_id = ? AND action = 'ADMIN_ROLE_CHANGE'")
                .param(member).query(Long.class).single();
        assertEquals(before, after);
        assertEquals(200, http(HttpMethod.GET, "/admin/api/me", cookie, null).status());
    }

    @Test
    void memberGets403OnRoleApi() {
        long member = insertAccount("MEMBER", "ACTIVE", false);
        assertEquals(403, putRole(member, cookieOf(member), "ADMIN").status());
        assertEquals("MEMBER", roleOf(member));
    }
}
