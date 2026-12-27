package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

/**
 * 未配置飞书：配置接口返回未启用，发起返回 404，回调跳到「暂时连不上飞书」。
 */
class FeishuDisabledIT extends AdminApiTestBase {

    @Test
    void configSaysDisabled() {
        Resp r = raw(HttpMethod.GET, "/admin/api/auth/feishu/config", null, null);
        assertEquals(200, r.status(), r.body());
        assertEquals("{\"enabled\":false}", r.body());
    }

    @Test
    void startIs404() {
        assertEquals(404, raw(HttpMethod.GET, "/admin/api/auth/feishu/start?purpose=login", null, null).status());
        assertEquals(404, http(HttpMethod.GET, "/admin/api/auth/feishu/start?purpose=bind", adminCookie, null).status());
    }

    @Test
    void callbackRedirectsToUnavailable() {
        Resp r = raw(HttpMethod.GET, "/admin/api/auth/feishu/callback?code=abc&state=xyz", null, null,
                "X-Forwarded-For", "10.99." + (int) (Math.random() * 250) + "." + (int) (Math.random() * 250));
        assertEquals(302, r.status(), r.body());
        String location = r.headers().getFirst(HttpHeaders.LOCATION);
        assertTrue(location != null && location.endsWith("/admin/#/login?feishu_error=feishu_unavailable"),
                String.valueOf(location));
    }
}
