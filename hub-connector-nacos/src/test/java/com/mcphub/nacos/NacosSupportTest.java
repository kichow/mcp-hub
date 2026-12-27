package com.mcphub.nacos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.mcphub.core.ToolUserException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * B17：2.x、3.x 共用的静态工具方法放在包内工具类里，3.x 不再依赖 2.x 的实现类。
 */
class NacosSupportTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void b17LikePattern() {
        assertEquals("*app*", NacosSupport.likePattern("app"));
        assertEquals("app*", NacosSupport.likePattern("app*"));
    }

    @Test
    void b17StrAndInstance() {
        var n = JSON.readTree("{\"a\":\"x\",\"b\":null,\"ip\":\"10.0.0.1\",\"port\":80,\"serviceName\":\"G@@s\","
                + "\"metadata\":{\"k\":\"v\",\"n\":1}}");
        assertEquals("x", NacosSupport.str(n, "a"));
        assertNull(NacosSupport.str(n, "b"));
        assertNull(NacosSupport.str(n, "missing"));
        var i = NacosSupport.instance(n, "s", "G");
        assertEquals("10.0.0.1", i.ip());
        assertEquals(Map.of("k", "v", "n", "1"), i.metadata());
        assertThrows(IllegalStateException.class, () -> NacosSupport.instance(n, "s", "OTHER"));
    }

    @Test
    void b17NotFoundOr() {
        var missing = new NacosHttp.StatusException(404, "service not found");
        assertInstanceOf(ToolUserException.class, NacosSupport.notFoundOr(missing, "s", "G"));
        var other = new NacosHttp.StatusException(500, "boom");
        assertSame(other, NacosSupport.notFoundOr(other, "s", "G"));
    }
}
