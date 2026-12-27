package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * B2：二进制 key 用可逆转义返回，入参按同一规则解码；value 是合法 UTF-8 才按文本返回。
 */
class RedisBytesTest {

    private static byte[] b(int... v) {
        byte[] out = new byte[v.length];
        for (int i = 0; i < v.length; i++) {
            out[i] = (byte) v[i];
        }
        return out;
    }

    @Test
    void b2EscapesNonPrintableBytesAndBackslash() {
        assertEquals("\\xAC\\xED\\x00\\x05t\\x00\\x03abc",
                RedisBytes.escapeKey(b(0xAC, 0xED, 0x00, 0x05, 't', 0x00, 0x03, 'a', 'b', 'c')));
        assertEquals("a\\\\b", RedisBytes.escapeKey("a\\b".getBytes(StandardCharsets.UTF_8)));
        // 合法 UTF-8 的可打印字符原样保留
        assertEquals("用户:1", RedisBytes.escapeKey("用户:1".getBytes(StandardCharsets.UTF_8)));
        assertEquals("tab\\x09", RedisBytes.escapeKey("tab\t".getBytes(StandardCharsets.UTF_8)));
        // 不完整的多字节序列逐字节转义
        assertEquals("\\xE7\\x94", RedisBytes.escapeKey(b(0xE7, 0x94)));
    }

    @Test
    void b2DecodesTheSameRules() {
        assertArrayEquals(b(0xAC, 0xED, 0x00, 0x05, 't', 0x00, 0x03, 'a', 'b', 'c'),
                RedisBytes.decodeKey("\\xAC\\xed\\x00\\x05t\\x00\\x03abc"));
        assertArrayEquals("a\\b".getBytes(StandardCharsets.UTF_8), RedisBytes.decodeKey("a\\\\b"));
        assertArrayEquals("用户".getBytes(StandardCharsets.UTF_8), RedisBytes.decodeKey("用户"));
        // 不构成转义的反斜杠按字面保留，方便手写
        assertArrayEquals("a\\q\\x".getBytes(StandardCharsets.UTF_8), RedisBytes.decodeKey("a\\q\\x"));
        assertArrayEquals("\\xZ1".getBytes(StandardCharsets.UTF_8), RedisBytes.decodeKey("\\xZ1"));
    }

    @Test
    void b2RoundTripsArbitraryBytes() {
        Random r = new Random(42);
        for (int n = 0; n < 2000; n++) {
            byte[] raw = new byte[r.nextInt(24)];
            r.nextBytes(raw);
            assertArrayEquals(raw, RedisBytes.decodeKey(RedisBytes.escapeKey(raw)));
        }
    }

    @Test
    void b2TextOnlyForValidUtf8() {
        assertEquals("中文", RedisBytes.text("中文".getBytes(StandardCharsets.UTF_8), false));
        assertNull(RedisBytes.text(b(0xAC, 0xED, 0x00, 0x05), false));
        // 读取被截断时，末尾不完整的字符丢掉，不算二进制
        byte[] cut = new byte[]{'a', (byte) 0xE4, (byte) 0xB8};
        assertEquals("a", RedisBytes.text(cut, true));
        assertNull(RedisBytes.text(cut, false));
    }
}
