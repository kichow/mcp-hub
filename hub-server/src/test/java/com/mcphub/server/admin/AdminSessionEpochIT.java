package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

/**
 * C5：登录态带上管理员的 session_epoch，退出登录（以及改密码、停用）后旧 Cookie 失效。
 */
class AdminSessionEpochIT extends AdminApiTestBase {

    @Test
    void c5LogoutInvalidatesAllCookiesOfAdmin() {
        String second = loginCookie(adminName, PASSWORD);
        assertEquals(200, http(HttpMethod.GET, "/admin/api/me", second, null).status());
        assertEquals(204, post("/logout", null).status());
        // 退出后旧 Cookie 即使被留存也不能再用，同一管理员的其他登录态一并失效
        assertEquals(401, get("/me").status());
        assertEquals(401, http(HttpMethod.GET, "/admin/api/me", second, null).status());
        // 重新登录后正常
        assertEquals(200, http(HttpMethod.GET, "/admin/api/me", loginCookie(adminName, PASSWORD), null).status());
    }

    @Test
    void c5EpochChangeInvalidatesCookie() {
        assertEquals(200, get("/me").status());
        // 改密码、停用等操作会把 session_epoch 加一
        jdbc.sql("UPDATE hub_admin SET session_epoch = session_epoch + 1 WHERE username = ?").param(adminName).update();
        assertEquals(401, get("/me").status());
    }


    @Test
    void c5LogoutWithInvalidCookieStillClears() {
        // Cookie 已失效（或伪造）时退出登录照样返回 204 并下发清除 Cookie 的响应头
        for (String cookie : new String[] {"hub_admin=1.0.1.bad", null}) {
            Resp r = http(HttpMethod.POST, "/admin/api/logout", cookie, null);
            assertEquals(204, r.status(), r.body());
            String setCookie = r.headers().getFirst(org.springframework.http.HttpHeaders.SET_COOKIE);
            assertTrue(setCookie != null && setCookie.startsWith("hub_admin=;") && setCookie.contains("Max-Age=0"),
                    String.valueOf(setCookie));
        }
        // 缺少防跨站请求头仍是 403
        assertEquals(403, raw(HttpMethod.POST, "/admin/api/logout", null, null).status());
    }
}
