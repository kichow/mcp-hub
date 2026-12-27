package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

class AdminCsrfIT extends AdminApiTestBase {

    private Resp rawPost(String path, String... headers) {
        return raw(HttpMethod.POST, path, adminCookie, null, headers);
    }

    @Test
    void postWithoutHeaderIs403() {
        long id = insertDatasource(uniq("csrf"), "mysql", com.mcphub.core.Env.DEV,
                Map.of("host", "h", "port", "3306", "username", "u"), Map.of("password", "p"));
        Resp r = rawPost("/admin/api/datasources/" + id + "/disable?version=1");
        assertEquals(403, r.status());
        assertEquals("FORBIDDEN", json(r).get("error").asString());
        assertTrue(json(r).get("message").asString().contains("X-Hub-Admin"));
        assertEquals(200, get("/datasources/" + id).status());
        assertTrue(json(get("/datasources/" + id)).get("enabled").asBoolean());
    }

    @Test
    void loginWithoutHeaderIs403() {
        Resp r = raw(HttpMethod.POST, "/admin/api/login", null,
                Map.of("username", adminName, "password", PASSWORD));
        assertEquals(403, r.status());
        assertNull(r.headers().getFirst(HttpHeaders.SET_COOKIE));
    }

    @Test
    void getWithoutHeaderAllowed() {
        assertEquals(200, raw(HttpMethod.GET, "/admin/api/me", adminCookie, null).status());
    }

    @Test
    void wrongHeaderValueIs403() {
        assertEquals(403, rawPost("/admin/api/logout", "X-Hub-Admin", "yes").status());
    }

    @Test
    void normalizedPathTricksStillChecked() {
        assertEquals(403, rawPost("/admin/api/login/../datasources/1/disable?version=1").status());
        assertEquals(403, rawPost("/admin/api/login;x=1").status());
        assertEquals(403, rawPost("/ADMIN/API/LOGIN/").status());
        assertEquals(403, rawPost("/admin//api/logout").status());
    }

    @Test
    void foreignOriginIs403() {
        Resp r = rawPost("/admin/api/logout", "X-Hub-Admin", "1", "Origin", "https://evil.example");
        assertEquals(403, r.status());
        assertEquals("来源不被允许", json(r).get("message").asString());
    }

    @Test
    void sameOriginAllowed() {
        Resp r = rawPost("/admin/api/logout", "X-Hub-Admin", "1", "Origin", "http://localhost:" + port);
        assertEquals(204, r.status());
    }

    @Test
    void sameHostDifferentPortIs403() {
        assertEquals(403, rawPost("/admin/api/logout", "X-Hub-Admin", "1",
                "Origin", "http://localhost:" + (port + 1)).status());
    }

    @Test
    void forwardedHostIsUsedWhenPresent() {
        Resp ok = rawPost("/admin/api/logout", "X-Hub-Admin", "1",
                "Origin", "http://hub.example", "X-Forwarded-Host", "Hub.Example, other");
        assertEquals(204, ok.status());
        Resp bad = rawPost("/admin/api/logout", "X-Hub-Admin", "1",
                "Origin", "http://localhost:" + port, "X-Forwarded-Host", "hub.example");
        assertEquals(403, bad.status());
    }

    @Test
    void defaultPortOriginMatches() {
        assertEquals(204, rawPost("/admin/api/logout", "X-Hub-Admin", "1",
                "Origin", "https://hub.example:443", "X-Forwarded-Host", "hub.example").status());
    }

    @Test
    void nullOriginIs403() {
        assertEquals(403, rawPost("/admin/api/logout", "X-Hub-Admin", "1", "Origin", "null").status());
    }
}
