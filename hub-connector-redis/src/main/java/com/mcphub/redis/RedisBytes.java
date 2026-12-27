package com.mcphub.redis;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Redis 原始字节与返回文本之间的转换。key 用可逆的转义：不可打印的字节写成 \xNN，反斜杠写成 \\，
 * 合法 UTF-8 的可打印字符原样保留；入参按同一规则解码。value 只在是合法 UTF-8 时按文本返回。
 */
final class RedisBytes {

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private RedisBytes() {
    }

    /**
     * 把 key 的原始字节转成可逆的文本。
     *
     * @param b 原始字节
     * @return 转义后的文本
     */
    static String escapeKey(byte[] b) {
        StringBuilder out = new StringBuilder(b.length + 8);
        int i = 0;
        while (i < b.length) {
            int len = sequenceLength(b, i);
            if (len > 0) {
                int cp = codePoint(b, i, len);
                // 可打印字符原样输出，反斜杠要转义，控制字符按字节转义
                if (cp == '\\') {
                    out.append("\\\\");
                    i += len;
                    continue;
                }
                if (!Character.isISOControl(cp)) {
                    out.appendCodePoint(cp);
                    i += len;
                    continue;
                }
            }
            // 不是合法 UTF-8 或是控制字符：逐字节写成 \xNN
            int v = b[i] & 0xFF;
            out.append("\\x").append(HEX[v >> 4]).append(HEX[v & 0xF]);
            i++;
        }
        return out.toString();
    }

    /**
     * 按 {@link #escapeKey} 的规则把调用方传入的 key 解码成原始字节；不构成转义的反斜杠按字面保留。
     *
     * @param s 调用方传入的 key
     * @return 原始字节
     */
    static byte[] decodeKey(String s) {
        // 没有反斜杠时就是普通文本
        if (s.indexOf('\\') < 0) {
            return s.getBytes(StandardCharsets.UTF_8);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        StringBuilder plain = new StringBuilder();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char n = s.charAt(i + 1);
                if (n == '\\') {
                    flush(plain, out);
                    out.write('\\');
                    i += 2;
                    continue;
                }
                if (n == 'x' && i + 3 < s.length() && hex(s.charAt(i + 2)) >= 0 && hex(s.charAt(i + 3)) >= 0) {
                    flush(plain, out);
                    out.write(hex(s.charAt(i + 2)) << 4 | hex(s.charAt(i + 3)));
                    i += 4;
                    continue;
                }
            }
            plain.append(c);
            i++;
        }
        flush(plain, out);
        return out.toByteArray();
    }

    /**
     * value 是合法 UTF-8 时解码成文本，否则返回 null（由调用方按二进制处理）。
     *
     * @param b         原始字节
     * @param truncated 是否只读了开头一段；是的话末尾不完整的字符丢掉，不算二进制
     * @return 文本，不是合法 UTF-8 时为 null
     */
    static String text(byte[] b, boolean truncated) {
        int i = 0;
        while (i < b.length) {
            int len = sequenceLength(b, i);
            if (len < 0) {
                // 截断处的不完整字符：只有剩余字节本身是某个字符的合法开头才算
                if (truncated && len == -2) {
                    return new String(b, 0, i, StandardCharsets.UTF_8);
                }
                return null;
            }
            i += len;
        }
        return new String(b, StandardCharsets.UTF_8);
    }

    // 已攒下的普通字符按 UTF-8 写出
    private static void flush(StringBuilder plain, ByteArrayOutputStream out) {
        if (!plain.isEmpty()) {
            out.writeBytes(plain.toString().getBytes(StandardCharsets.UTF_8));
            plain.setLength(0);
        }
    }

    private static int hex(char c) {
        return c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
    }

    // 从 i 开始的一个合法 UTF-8 字符占几个字节；不合法返回 -1，到末尾还不完整但前缀合法返回 -2
    private static int sequenceLength(byte[] b, int i) {
        int c = b[i] & 0xFF;
        int len;
        int min;
        if (c < 0x80) {
            return 1;
        } else if (c >= 0xC2 && c <= 0xDF) {
            len = 2;
            min = 0x80;
        } else if (c >= 0xE0 && c <= 0xEF) {
            len = 3;
            min = 0x800;
        } else if (c >= 0xF0 && c <= 0xF4) {
            len = 4;
            min = 0x10000;
        } else {
            return -1;
        }
        int end = Math.min(b.length, i + len);
        for (int j = i + 1; j < end; j++) {
            if ((b[j] & 0xC0) != 0x80) {
                return -1;
            }
        }
        if (i + len > b.length) {
            return -2;
        }
        int cp = codePoint(b, i, len);
        // 过长编码、代理区和超出范围的码点都不合法
        if (cp < min || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
            return -1;
        }
        return len;
    }

    // 已确认结构合法的字符的码点
    private static int codePoint(byte[] b, int i, int len) {
        int c = b[i] & 0xFF;
        if (len == 1) {
            return c;
        }
        int cp = c & (0xFF >> (len + 1));
        for (int j = 1; j < len; j++) {
            cp = cp << 6 | (b[i + j] & 0x3F);
        }
        return cp;
    }
}
