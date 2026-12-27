package com.mcphub.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;
import org.junit.jupiter.api.Test;

class JdbcAddressTest {

    @Test
    void a19ExtraParamsTrimmedOfSeparators() {
        // 两个方言共用：去掉两端空白和多写的 ?、&，中间的内容原样保留
        assertEquals("a=1&b=2", JdbcAddress.extraParams(Map.of("jdbcParams", " ?&a=1&b=2&& ")));
        assertEquals("a=1", JdbcAddress.extraParams(Map.of("jdbcParams", "a=1")));
        assertNull(JdbcAddress.extraParams(Map.of("jdbcParams", "  ")));
        assertNull(JdbcAddress.extraParams(Map.of("jdbcParams", "?&")));
        assertNull(JdbcAddress.extraParams(Map.of()));
    }
}
