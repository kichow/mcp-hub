package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.GuardRejectedException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 值的脱敏：按平台默认规则，hash 字段名、stream 字段名、JSON 属性名命中时脱敏。
 */
class RedisMaskingIT {

    private static RedisHandle masked;
    private static RedisHandle plain;

    // 超过 GET 只读开头一段的长度（默认 2000 字符 × 4 字节），截断处正好落在一个手机号里
    private static final String LONG_JSON;

    static {
        StringBuilder b = new StringBuilder("{\"note\":\"");
        b.append("x".repeat(8000 - 20));
        b.append("\",\"phone\":\"13812345678\",\"tail\":\"").append("y".repeat(100)).append("\"}");
        LONG_JSON = b.toString();
    }

    @BeforeAll
    static void setUp() {
        TestRedis.cli("HSET", "mask:user", "phone", "13812345678", "email", "a@b.com", "user_token", "t-1",
                "name", "张三", "profile", "{\"idCard\":\"110101199001011234\",\"tags\":[\"x\"]}");
        TestRedis.cli("SET", "mask:json", "{\"mobile\":\"13900001111\",\"name\":\"李四\",\"contacts\":[{\"phone\":\"13700002222\"}]}");
        TestRedis.cli("SET", "mask:long", LONG_JSON);
        TestRedis.cli("SET", "mask:text", "13812345678 不是 JSON");
        TestRedis.cli("DEL", "mask:list", "mask:stream");
        TestRedis.cli("RPUSH", "mask:list", "{\"tel\":\"0571-88886666\"}", "plain");
        TestRedis.cli("XADD", "mask:stream", "*", "mobile", "13900001111", "event", "login");
        var def = TestRedis.def();
        masked = (RedisHandle) new RedisConnector().open(def, RedisMaskingTest.policy(null));
        plain = (RedisHandle) new RedisConnector().open(def, RedisMaskingTest.policy(false));
    }

    @AfterAll
    static void tearDown() {
        masked.close();
        plain.close();
    }

    @Test
    void hashValuesMaskedByFieldName() {
        List<?> all = (List<?>) masked.execute("HGETALL", List.of("mask:user"));
        Map<Object, Object> m = new java.util.HashMap<>();
        for (int i = 0; i + 1 < all.size(); i += 2) {
            m.put(all.get(i), all.get(i + 1));
        }
        assertEquals("138****5678", m.get("phone"));
        assertEquals("***@b.com", m.get("email"));
        assertEquals("******", m.get("user_token"));
        assertEquals("张三", m.get("name"));
        assertEquals("{\"idCard\":\"1****************4\",\"tags\":[\"x\"]}", m.get("profile"));
        assertEquals("138****5678", masked.execute("HGET", List.of("mask:user", "phone")));
        assertEquals(List.of("***@b.com", "张三"), masked.execute("HMGET", List.of("mask:user", "email", "name")));
        // HVALS 没有字段名，按 HGETALL 取后脱敏，只返回值
        List<?> vals = (List<?>) masked.execute("HVALS", List.of("mask:user"));
        assertTrue(vals.contains("138****5678") && !vals.contains("13812345678"), vals.toString());
        assertEquals(5, vals.size());
        List<?> page = (List<?>) ((List<?>) masked.execute("HSCAN", List.of("mask:user", "0", "COUNT", "100"))).get(1);
        assertTrue(page.contains("138****5678") && !page.contains("13812345678"), page.toString());
    }

    @Test
    void jsonValuesMaskedByPropertyName() {
        assertEquals("{\"mobile\":\"139****1111\",\"name\":\"李四\",\"contacts\":[{\"phone\":\"137****2222\"}]}",
                masked.execute("GET", List.of("mask:json")));
        assertEquals(List.of("{\"tel\":\"057****6666\"}", "plain"), masked.execute("LRANGE", List.of("mask:list", "0", "-1")));
        List<?> entry = (List<?>) ((List<?>) masked.execute("XRANGE", List.of("mask:stream", "-", "+"))).getFirst();
        assertEquals(List.of("mobile", "139****1111", "event", "login"), entry.get(1));
        // 没有名字的普通字符串不处理
        assertEquals("13812345678 不是 JSON", masked.execute("GET", List.of("mask:text")));
    }

    @Test
    void longJsonCutAtTheIncompleteItem() {
        String head = (String) masked.execute("GET", List.of("mask:long"));
        // 只读了开头一段，半截的手机号不会出现
        assertFalse(head.contains("1381"), head.substring(Math.max(0, head.length() - 80)));
        assertTrue(head.startsWith("{\"note\":\"xxx"));
        // 截在不敏感的长字符串里也保留已读到的部分，并说明总长度
        assertTrue(head.length() > 1000 && head.contains("…(共 "), head.substring(Math.max(0, head.length() - 80)));
        // 关闭脱敏时照旧
        assertTrue(((String) plain.execute("GET", List.of("mask:long"))).contains("…(共 "));
    }

    @Test
    void jsonSlicesOnlyFromTheStart() {
        var e = assertThrows(GuardRejectedException.class,
                () -> masked.execute("GETRANGE", List.of("mask:json", "5", "40")));
        assertTrue(e.getMessage().contains("只能从开头读"), e.getMessage());
        // 从开头读的一段照常脱敏，截断处不完整的一项丢掉
        String part = (String) masked.execute("GETRANGE", List.of("mask:json", "0", "20"));
        assertFalse(part.contains("1390"), part);
        // 不是 JSON 的值可以任意分段读
        assertEquals("1234", masked.execute("GETRANGE", List.of("mask:text", "3", "6")));
        assertDoesNotThrow(() -> plain.execute("GETRANGE", List.of("mask:json", "5", "40")));
    }

    @Test
    void keyInfoPreviewMasked() {
        assertEquals("{\"mobile\":\"139****1111\",\"name\":\"李四\",\"contacts\":[{\"phone\":\"137****2222\"}]}",
                masked.keyInfo("mask:json").preview());
        assertTrue(String.valueOf(masked.keyInfo("mask:user").preview()).contains("138****5678"));
    }

    @Test
    void slowlogArgumentsMasked() {
        // 让每条命令都进慢日志，写一条带手机号的命令，再还原阈值
        TestRedis.cli("CONFIG", "SET", "slowlog-log-slower-than", "0");
        try {
            TestRedis.cli("HSET", "mask:slow", "phone", "13812345678");
            String log = String.valueOf(masked.execute("SLOWLOG", List.of("GET", "128")));
            assertTrue(log.contains("mask:slow"), log);
            assertFalse(log.contains("13812345678"), log);
        } finally {
            TestRedis.cli("CONFIG", "SET", "slowlog-log-slower-than", "10000");
        }
    }

    @Test
    void disabledMaskingReturnsRawValues() {
        assertEquals("13812345678", plain.execute("HGET", List.of("mask:user", "phone")));
        assertTrue(((String) plain.execute("GET", List.of("mask:json"))).contains("13900001111"));
    }
}
