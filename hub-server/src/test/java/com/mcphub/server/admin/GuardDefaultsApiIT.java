package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JsonNode;

class GuardDefaultsApiIT extends AdminApiTestBase {

    @Test
    void returnsPlatformDefaults() {
        Resp r = get("/guard/defaults");
        assertEquals(200, r.status(), r.body());
        JsonNode body = json(r);
        // 与 application.yml 的 hub.guard 默认值一致
        assertEquals(200, body.get("defaultRows").asInt());
        assertEquals(1000, body.get("maxRows").asInt());
        assertEquals(10, body.get("sqlTimeoutSeconds").asInt());
        assertEquals(5, body.get("redisTimeoutSeconds").asInt());
        assertEquals(100000L, body.get("fullScanThreshold").asLong());
        assertEquals(1000, body.get("maxElements").asInt());
        assertEquals(2000, body.get("maxValueChars").asInt());
        assertEquals(262144, body.get("maxResultBytes").asInt());
        assertEquals(1000, body.get("maxAffectedRows").asInt());
        assertEquals(List.of("defaultRows", "maxRows", "sqlTimeoutSeconds", "redisTimeoutSeconds",
                "fullScanThreshold", "maxElements", "maxValueChars", "maxResultBytes", "maxAffectedRows"),
                List.copyOf(body.propertyNames()));
    }

    @Test
    void requiresLogin() {
        Resp r = raw(HttpMethod.GET, "/admin/api/guard/defaults", null, null);
        assertEquals(401, r.status(), r.body());
    }
}
