package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JsonNode;

/**
 * /me 返回本次会话的登录时间和到期时间。
 */
class AdminMeIT extends AdminApiTestBase {

    @Test
    void meReturnsLoginAndExpiry() {
        Instant before = Instant.now();
        String cookie = loginCookie(adminName, PASSWORD);
        Resp r = http(HttpMethod.GET, "/admin/api/me", cookie, null);
        assertEquals(200, r.status(), r.body());
        JsonNode j = json(r);
        assertEquals(adminName, j.get("username").asString());
        assertEquals(admins.findByUsername(adminName).orElseThrow().id(), j.get("id").asLong());
        String loginText = j.get("loginAt").asString();
        String expiresText = j.get("sessionExpiresAt").asString();
        // ISO-8601 UTC
        assertTrue(loginText.endsWith("Z"), loginText);
        assertTrue(expiresText.endsWith("Z"), expiresText);
        Instant loginAt = Instant.parse(loginText);
        Instant expiresAt = Instant.parse(expiresText);
        assertEquals(Duration.ofHours(12), Duration.between(loginAt, expiresAt));
        assertTrue(Duration.between(before, loginAt).abs().compareTo(Duration.ofSeconds(5)) < 0,
                before + " vs " + loginAt);
    }

    @Test
    void meIncludesAccountFields() {
        String cookie = loginCookie(adminName, PASSWORD);
        JsonNode j = json(http(HttpMethod.GET, "/admin/api/me", cookie, null));
        assertEquals(adminName, j.get("displayName").asString());
        assertEquals("ADMIN", j.get("role").asString());
        assertTrue(j.get("hasPassword").asBoolean());
        assertFalse(j.get("feishuBound").asBoolean());
        assertTrue(j.has("avatar"));
        assertTrue(j.get("avatar").isNull());
    }
}
