package com.mcphub.core;

import java.math.BigDecimal;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 在同一个 now 下解释相对时间，同时兼容常见长度的 Unix 时间戳。 */
public final class QueryTime {
    private static final Pattern RELATIVE = Pattern.compile("now-([1-9][0-9]{0,7})([smhdw])");

    private QueryTime() {}

    /** 毫秒精度的闭区间起点，取不早于原始时刻的首个整毫秒。溢出时与 toEpochMilli 一样抛出算术异常。 */
    public static long ceilEpochMilli(Instant start) {
        long millis = start.toEpochMilli();
        return start.getNano() % 1_000_000 == 0 ? millis : Math.incrementExact(millis);
    }

    /** 按监控服务支持的有符号 64 位纳秒范围精确转换小数秒，拒绝溢出和舍入。 */
    public static Instant epochSeconds(BigDecimal seconds) {
        return Instant.ofEpochSecond(0, seconds.scaleByPowerOfTen(9).longValueExact());
    }

    /** 仅用于接受 Unix 小数秒的工具。JSON 浮点数的文本可能采用科学计数法。 */
    public static Instant parseWithFractionalSeconds(Object raw, String key, Instant now, Instant fallback) {
        if (raw instanceof Double || raw instanceof Float || raw instanceof BigDecimal
                || raw instanceof String s && s.matches("[0-9]{1,10}\\.[0-9]{1,9}")) {
            try {
                return epochSeconds(new BigDecimal(raw.toString()));
            } catch (NumberFormatException | ArithmeticException e) {
                throw new ToolUserException(key + " 的 Unix 秒数超出范围或精度超过纳秒");
            }
        }
        return parse(raw, key, now, fallback);
    }

    public static Instant parse(Object raw, String key, Instant now, Instant fallback) {
        if (raw == null) {
            return fallback;
        }
        if (!(raw instanceof String || raw instanceof Number)) {
            throw new ToolUserException(key + " 的时间格式不正确");
        }
        String s = raw.toString().strip();
        if (s.equals("now")) {
            return now;
        }
        try {
            Matcher relative = RELATIVE.matcher(s);
            if (relative.matches()) {
                long seconds = switch (relative.group(2)) {
                    case "w" -> 604800;
                    case "d" -> 86400;
                    case "h" -> 3600;
                    case "m" -> 60;
                    default -> 1;
                };
                return now.minusSeconds(seconds * Long.parseLong(relative.group(1)));
            }
            if (s.matches("[0-9]{1,19}")) {
                long n = Long.parseLong(s);
                return switch (s.length()) {
                    case 19 -> Instant.ofEpochSecond(0, n);
                    case 16 -> Instant.ofEpochSecond(n / 1_000_000, n % 1_000_000 * 1000);
                    case 13 -> Instant.ofEpochMilli(n);
                    case 11, 12, 14, 15, 17, 18 -> throw new NumberFormatException();
                    default -> Instant.ofEpochSecond(n);
                };
            }
            if (s.length() <= 40) {
                return Instant.parse(s);
            }
        } catch (DateTimeException | NumberFormatException ignored) {
            // 统一返回格式提示，不拼接输入。
        }
        throw new ToolUserException(key + " 应为带时区的 ISO 8601、Unix 时间戳、now 或 now-15m 等相对时间");
    }
}
