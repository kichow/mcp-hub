package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.crypto.MasterKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

class AdminAuthIT extends AdminApiTestBase {

    @Autowired
    MasterKey masterKey;

    @Autowired
    AdminSession session;

    private long adminId() {
        return admins.findByUsername(adminName).orElseThrow().id();
    }

    @Test
    void apiRequiresLogin() {
        Resp r = http(HttpMethod.GET, "/admin/api/datasources", null, null);
        assertEquals(401, r.status());
        assertEquals("UNAUTHORIZED", json(r).get("error").asString());
        assertFalse(json(r).get("message").asString().isBlank());
    }

    @Test
    void everyEndpointRequiresLogin() {
        List<String[]> endpoints = List.of(
                new String[]{"GET", "/me"}, new String[]{"POST", "/me/password"}, new String[]{"GET", "/connectors"},
                new String[]{"GET", "/datasources"}, new String[]{"GET", "/datasources/1"},
                new String[]{"POST", "/datasources"}, new String[]{"PUT", "/datasources/1"},
                new String[]{"POST", "/datasources/1/enable?version=1"},
                new String[]{"POST", "/datasources/1/disable?version=1"},
                new String[]{"POST", "/datasources/test"}, new String[]{"GET", "/tokens"},
                new String[]{"POST", "/tokens"}, new String[]{"PUT", "/tokens/1"},
                new String[]{"POST", "/tokens/1/enable"}, new String[]{"POST", "/tokens/1/disable"},
                new String[]{"PUT", "/tokens/1/admin"}, new String[]{"GET", "/permissions"},
                new String[]{"PUT", "/permissions"}, new String[]{"GET", "/me/permissions"},
                new String[]{"GET", "/datasources/1/schemas"},
                new String[]{"GET", "/audit"}, new String[]{"GET", "/audit/1"},
                new String[]{"GET", "/audit/summary"}, new String[]{"GET", "/tools"},
                new String[]{"GET", "/admins"}, new String[]{"POST", "/admins/1/approve"},
                new String[]{"POST", "/admins/1/reject"}, new String[]{"POST", "/admins/1/enable"},
                new String[]{"POST", "/admins/1/disable"}, new String[]{"PUT", "/admins/1/role"});
        for (String[] e : endpoints) {
            Resp r = http(HttpMethod.valueOf(e[0]), "/admin/api" + e[1], null, "{}");
            assertEquals(401, r.status(), e[0] + " " + e[1]);
        }
        // 变形路径同样被拦住
        assertEquals(401, http(HttpMethod.GET, "/admin/api/datasources/", null, null).status());
        assertEquals(401, http(HttpMethod.GET, "/ADMIN/API/datasources", null, null).status());
    }

    @Test
    void loginSetsHttpOnlyStrictCookie() {
        Resp r = http(HttpMethod.POST, "/admin/api/login", null, Map.of("username", adminName, "password", PASSWORD));
        assertEquals(200, r.status());
        String cookie = r.headers().getFirst(HttpHeaders.SET_COOKIE);
        assertTrue(cookie.startsWith("hub_admin="), cookie);
        assertTrue(cookie.contains("HttpOnly"), cookie);
        assertTrue(cookie.contains("SameSite=Strict"), cookie);
        assertTrue(cookie.contains("Path=/admin"), cookie);
        assertFalse(cookie.contains("Secure"), cookie);
        assertEquals(adminName, json(r).get("username").asString());
    }

    @Test
    void secureFlagWhenHttps() {
        Resp r = http(HttpMethod.POST, "/admin/api/login", null, Map.of("username", adminName, "password", PASSWORD),
                "X-Forwarded-Proto", "https");
        assertTrue(r.headers().getFirst(HttpHeaders.SET_COOKIE).contains("Secure"));
    }

    @Test
    void wrongPassword401() {
        Resp wrong = http(HttpMethod.POST, "/admin/api/login", null, Map.of("username", adminName, "password", "nope"));
        Resp unknown = http(HttpMethod.POST, "/admin/api/login", null, Map.of("username", "no-such-admin", "password", PASSWORD));
        assertEquals(401, wrong.status());
        assertEquals(401, unknown.status());
        assertEquals(wrong.body(), unknown.body());
        assertNull(wrong.headers().getFirst(HttpHeaders.SET_COOKIE));
    }

    @Test
    void blankLoginFieldsAre400() {
        assertEquals(400, http(HttpMethod.POST, "/admin/api/login", null, Map.of("username", "", "password", "x")).status());
        assertEquals(400, http(HttpMethod.POST, "/admin/api/login", null, "{}").status());
        assertEquals(400, http(HttpMethod.POST, "/admin/api/login", null, "not json").status());
    }

    @Test
    void disabledAdminCannotLogin() {
        jdbc.sql("UPDATE hub_admin SET status = 'DISABLED' WHERE username = ?").param(adminName).update();
        Resp r = http(HttpMethod.POST, "/admin/api/login", null, Map.of("username", adminName, "password", PASSWORD));
        assertEquals(401, r.status());
    }

    @Test
    void meReturnsCurrentAdmin() {
        Resp r = get("/me");
        assertEquals(200, r.status());
        assertEquals(adminName, json(r).get("username").asString());
        assertEquals(adminId(), json(r).get("id").asLong());
    }

    @Test
    void logoutClearsCookie() {
        Resp r = post("/logout", null);
        assertEquals(204, r.status());
        String cookie = r.headers().getFirst(HttpHeaders.SET_COOKIE);
        assertTrue(cookie.startsWith("hub_admin=;"), cookie);
        assertTrue(cookie.contains("Max-Age=0"), cookie);
        assertTrue(cookie.contains("Path=/admin"), cookie);
    }

    @Test
    void tamperedCookieRejected() {
        String value = adminCookie.substring("hub_admin=".length());
        assertTrue(session.verify(value).isPresent());
        // 改动任一位置的字符：会话层与 HTTP 层都拒绝
        for (int i = 0; i < value.length(); i++) {
            char replacement = value.charAt(i) == 'A' ? 'B' : 'A';
            String tampered = value.substring(0, i) + replacement + value.substring(i + 1);
            assertTrue(session.verify(tampered).isEmpty(), "位置 " + i);
        }
        String tampered = value.substring(0, value.length() - 1) + (value.endsWith("A") ? "B" : "A");
        assertEquals(401, http(HttpMethod.GET, "/admin/api/me", "hub_admin=" + tampered, null).status());
    }

    @Test
    void forgedAdminIdRejected() {
        String[] parts = adminCookie.substring("hub_admin=".length()).split("\\.");
        String forged = (Long.parseLong(parts[0]) + 1) + "." + parts[1] + "." + parts[2] + "." + parts[3];
        assertTrue(session.verify(forged).isEmpty());
    }

    @Test
    void malformedCookiesRejectedWithoutException() {
        List<String> bad = List.of("", " ", ".", "..", "...", "abc", "1.2", "1.2.3.4", "x.y.z", "1.y.sig", "-1.-1.sig",
                "99999999999999999999999.1.sig", "1.99999999999999999999999.sig", "1.2.%%%%", "1.2.", ".2.sig", "1..sig");
        for (String v : bad) {
            assertDoesNotThrow(() -> session.verify(v), v);
            assertTrue(session.verify(v).isEmpty(), v);
        }
        assertTrue(session.verify(null).isEmpty());
        assertEquals(401, http(HttpMethod.GET, "/admin/api/me", "hub_admin=1.2.3.4.5", null).status());
        assertEquals(401, http(HttpMethod.GET, "/admin/api/me", "hub_admin=", null).status());
    }

    @Test
    void expiredCookieRejected() {
        Instant t0 = Instant.parse("2026-12-09T00:00:00Z");
        MutableClock clock = new MutableClock(t0);
        AdminSession s = new AdminSession(masterKey, clock);
        String value = s.issue(7, 3);
        clock.advance(Duration.ofHours(11));
        assertEquals(Optional.of(new AdminSession.Claims(7, 3, t0.plus(AdminSession.TTL))), s.verify(value));
        clock.advance(Duration.ofHours(2));
        assertTrue(s.verify(value).isEmpty());
    }

    @Test
    void expiredCookieRejectedOverHttp() {
        // 13 小时前签发的、签名有效但已过期的 Cookie
        AdminSession old = new AdminSession(masterKey,
                Clock.fixed(Instant.now().minus(Duration.ofHours(13)), ZoneOffset.UTC));
        String value = old.issue(adminId(), 0);
        assertEquals(401, http(HttpMethod.GET, "/admin/api/me", "hub_admin=" + value, null).status());
    }

    @Test
    void cookieWorksOnAnotherInstance() {
        // 同一主密钥新建一个实例，相当于另一个节点
        AdminSession other = new AdminSession(masterKey, Clock.systemUTC());
        String value = other.issue(adminId(), 0);
        AdminSession.Claims claims = session.verify(value).orElseThrow();
        assertEquals(adminId(), claims.adminId());
        assertEquals(0, claims.epoch());
        assertEquals(200, http(HttpMethod.GET, "/admin/api/me", "hub_admin=" + value, null).status());
        // 不同主密钥签发的 Cookie 不被接受
        MasterKey another = MasterKey.fromEnv(Base64.getEncoder().encodeToString(new byte[32]));
        String foreign = new AdminSession(another, Clock.systemUTC()).issue(adminId(), 0);
        assertEquals(401, http(HttpMethod.GET, "/admin/api/me", "hub_admin=" + foreign, null).status());
    }

    @Test
    void disabledAdminRejected() {
        assertEquals(200, get("/me").status());
        jdbc.sql("UPDATE hub_admin SET status = 'DISABLED' WHERE username = ?").param(adminName).update();
        assertEquals(401, get("/me").status());
    }

    @Test
    void pendingAccountCookieIsRejected() {
        assertEquals(200, get("/me").status());
        jdbc.sql("UPDATE hub_admin SET status = 'PENDING' WHERE username = ?").param(adminName).update();
        assertEquals(401, get("/me").status());
    }

    @Test
    void accountWithoutPasswordCannotLogin() {
        Resp unknown = http(HttpMethod.POST, "/admin/api/login", null,
                Map.of("username", "no-such-" + adminName, "password", "whatever-pw"));
        jdbc.sql("UPDATE hub_admin SET password_hash = NULL WHERE username = ?").param(adminName).update();
        Resp r = http(HttpMethod.POST, "/admin/api/login", null, Map.of("username", adminName, "password", "whatever-pw"));
        assertEquals(401, r.status());
        assertEquals(unknown.body(), r.body());
    }

    @Test
    void deletedAdminRejected() {
        jdbc.sql("DELETE FROM hub_admin WHERE username = ?").param(adminName).update();
        assertEquals(401, get("/me").status());
    }

    /** 可手动拨快的时钟。 */
    private static final class MutableClock extends Clock {

        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
