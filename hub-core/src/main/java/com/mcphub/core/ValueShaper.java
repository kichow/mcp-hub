package com.mcphub.core;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.temporal.TemporalAccessor;

/**
 * 把数据库或 Redis 取出的值整理成适合 JSON 返回的形态。字符串长度一律按码点计数，截断时不会切开代理对（如 emoji）。
 */
public final class ValueShaper {

    // 在 [-2^53, 2^53] 内的所有整数都能用双精度浮点数精确表示。
    private static final long MAX_SAFE_INTEGER = 1L << 53;

    private ValueShaper() {
    }

    /** 是否在平台按 JSON 数字返回的整数范围内，含正负两个端点。 */
    public static boolean isSafeInteger(long n) {
        return n >= -MAX_SAFE_INTEGER && n <= MAX_SAFE_INTEGER;
    }

    /** 是否能无损转为有符号 long，避免超大整数只取低 64 位后被误判。 */
    public static boolean fitsLong(BigInteger n) {
        return n.bitLength() < Long.SIZE;
    }

    /**
     * 整理单个值。
     *
     * @param value    原值
     * @param maxChars 字符串最长字符数（码点）
     * @return 整理后的值
     */
    public static Object shape(Object value, int maxChars) {
        // 空值保持不变
        if (value == null) {
            return null;
        }
        // 二进制不返回内容，只说明长度
        if (value instanceof byte[] b) {
            return binary(b.length);
        }
        // 超长字符串截断并标注总长度
        if (value instanceof CharSequence cs) {
            return truncate(cs.toString(), maxChars);
        }
        // 超过 2^53 的整数转字符串，避免客户端丢失精度
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            long n = ((Number) value).longValue();
            return isSafeInteger(n) ? value : Long.toString(n);
        }
        // 大整数同样按 2^53 判断
        if (value instanceof BigInteger bi) {
            if (!fitsLong(bi)) {
                return bi.toString();
            }
            long n = bi.longValue();
            return isSafeInteger(n) ? n : Long.toString(n);
        }
        // 小数用普通字符串保留精度和末尾的 0
        if (value instanceof BigDecimal bd) {
            return bd.toPlainString();
        }
        // JDBC 时间类型先转 java.time
        if (value instanceof Timestamp ts) {
            return ts.toLocalDateTime().toString();
        }
        if (value instanceof java.sql.Date d) {
            return d.toLocalDate().toString();
        }
        if (value instanceof java.sql.Time t) {
            return t.toLocalTime().toString();
        }
        // java.time 类型用 ISO 字符串
        if (value instanceof TemporalAccessor ta) {
            return ta.toString();
        }
        // 其他类型保持原样
        return value;
    }

    /**
     * 判断字符串是否超过最长字符数（码点）。
     *
     * @param s        字符串
     * @param maxChars 最长字符数
     * @return 超过时为 true
     */
    public static boolean exceeds(CharSequence s, int maxChars) {
        // UTF-16 单元数不超过上限时，码点数一定不超过
        return s.length() > maxChars && Character.codePointCount(s, 0, s.length()) > maxChars;
    }

    /**
     * 超长时截断到最长字符数（码点）并标注总长度，否则原样返回。
     *
     * @param s        字符串
     * @param maxChars 最长字符数
     * @return 整理后的字符串
     */
    public static String truncate(String s, int maxChars) {
        // 没超过上限原样返回
        if (!exceeds(s, maxChars)) {
            return s;
        }
        return truncated(s.substring(0, s.offsetByCodePoints(0, maxChars)), s.codePointCount(0, s.length()), true);
    }

    /**
     * 给已截断的开头部分加上长度说明。
     *
     * @param head  截断后保留的开头部分
     * @param total 总字符数；exact 为 false 时是已确认超过的字符数
     * @param exact 总字符数是否确切
     * @return 带长度说明的字符串
     */
    public static String truncated(String head, long total, boolean exact) {
        // 拿不到确切总长度时只说明超过了多少
        return head + (exact ? "…(共 " : "…(超过 ") + total + " 字符)";
    }

    /**
     * 二进制值的说明，不返回内容。
     *
     * @param bytes 字节数
     * @return 说明文字
     */
    public static String binary(long bytes) {
        return "<二进制 " + bytes + " 字节>";
    }
}
