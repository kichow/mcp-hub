package com.mcphub.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class ValueShaperTest {

    @Test
    void longStringTruncated() {
        String s = "a".repeat(2500);
        assertEquals("a".repeat(2000) + "…(共 2500 字符)", ValueShaper.shape(s, 2000));
    }

    @Test
    void shortStringUntouched() {
        assertEquals("abc", ValueShaper.shape("abc", 2000));
    }

    @Test
    void a10TruncatesByCodePointWithoutSplittingEmoji() {
        // 一个 emoji 占两个 UTF-16 单元：按码点计数和截断，不会切出半个
        String emoji = "😀";
        assertEquals(emoji.repeat(3), ValueShaper.shape(emoji.repeat(3), 3));
        assertEquals(emoji.repeat(3) + "…(共 5 字符)", ValueShaper.shape(emoji.repeat(5), 3));
        assertEquals("ab" + emoji + "…(共 4 字符)", ValueShaper.shape("ab" + emoji + "c", 3));
    }

    @Test
    void a10TruncateHelpers() {
        assertEquals("abc", ValueShaper.truncate("abc", 3));
        assertEquals("ab…(共 3 字符)", ValueShaper.truncate("abc", 2));
        assertEquals(true, ValueShaper.exceeds("😀😀😀", 2));
        assertEquals(false, ValueShaper.exceeds("😀😀", 2));
        // 总长度拿不到时只说明超过多少
        assertEquals("ab…(共 10 字符)", ValueShaper.truncated("ab", 10, true));
        assertEquals("ab…(超过 10 字符)", ValueShaper.truncated("ab", 10, false));
    }

    @Test
    void binaryReplaced() {
        assertEquals("<二进制 16 字节>", ValueShaper.shape(new byte[16], 2000));
        assertEquals("<二进制 16 字节>", ValueShaper.binary(16));
    }

    @Test
    void bigLongAsString() {
        assertEquals("9007199254740993", ValueShaper.shape(9007199254740993L, 2000));
        assertEquals(42L, ValueShaper.shape(42L, 2000));
    }

    @Test
    void bigIntegerKeepsExactBoundariesAndDoesNotWrapToLong() {
        assertEquals(9007199254740992L, ValueShaper.shape(BigInteger.valueOf(9007199254740992L), 2000));
        assertEquals(-9007199254740992L, ValueShaper.shape(BigInteger.valueOf(-9007199254740992L), 2000));
        assertEquals("9007199254740993", ValueShaper.shape(BigInteger.valueOf(9007199254740993L), 2000));
        assertEquals("-9007199254740993", ValueShaper.shape(BigInteger.valueOf(-9007199254740993L), 2000));
        assertEquals("18446744073709551616", ValueShaper.shape(BigInteger.ONE.shiftLeft(64), 2000));
        assertEquals("-18446744073709551616", ValueShaper.shape(BigInteger.ONE.shiftLeft(64).negate(), 2000));
    }

    @Test
    void bigDecimalAsPlainString() {
        assertEquals("12.50", ValueShaper.shape(new BigDecimal("12.50"), 2000));
    }

    @Test
    void temporalAsIso() {
        assertEquals("2026-12-09T01:02:03", ValueShaper.shape(LocalDateTime.of(2026, 12, 9, 1, 2, 3), 2000));
    }

    @Test
    void sqlTimestampAsIso() {
        var ts = java.sql.Timestamp.valueOf(LocalDateTime.of(2026, 12, 9, 1, 2, 3));
        assertEquals("2026-12-09T01:02:03", ValueShaper.shape(ts, 2000));
    }
}
