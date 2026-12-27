package com.mcphub.jdbc;

import com.mcphub.core.MaskStrategy;
import com.mcphub.core.Masker;
import com.mcphub.core.ValueShaper;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.Reader;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.temporal.TemporalAccessor;

/** 一列复用同一个读取器。字段上限和脱敏策略在首行前确定，剩余的 JSON 字节按行传入。 */
record ColumnReader(int index, ColumnRead mode, SqlDialect dialect, int maxChars, MaskStrategy mask) {

    // 文本超过单字段上限后最多数到这里，再长只说明已超过这个数
    static final long COUNT_LIMIT = 100_000_000L;
    private static final int READ_BUFFER = 8192;

    record Cell(Object value, boolean cut) {
        // 独立标记，按引用识别，与正常 SQL NULL 区分。
        static final Cell TOO_LARGE = new Cell(null, false);
    }

    Cell read(ResultSet rs, long available) throws SQLException {
        return switch (mode) {
            case STRING -> text(rs.getString(index), available);
            case UNSIGNED_BITS -> scalar(bits(rs.getBytes(index)), available);
            case CHARACTER_STREAM -> stream(rs.getCharacterStream(index), available);
            case BINARY_LENGTH -> binaryCell(binaryLength(rs.getBinaryStream(index)));
            case OBJECT -> {
                Object value = rs.getObject(index);
                yield object(dialect == null ? value : dialect.normalizeValue(value, maxChars), available);
            }
        };
    }

    private Cell object(Object value, long available) throws SQLException {
        return switch (value) {
            case null -> new Cell(null, false);
            case SqlDialect.TruncatedText text -> truncated(text.head(), text.totalChars(), true);
            case Clob clob -> {
                // Clob.length() 可能按 UTF-16 单元计数，直接读字符流才能得出码点数和真实号码尾号。
                try {
                    yield stream(clob.getCharacterStream(), available);
                } finally {
                    clob.free();
                }
            }
            case Blob blob -> binaryCell(describeAndFreeBlob(blob));
            case byte[] b -> binaryCell(ValueShaper.binary(b.length));
            case Number n when mask == MaskStrategy.PHONE -> numericPhone(n, available);
            case Number _, Boolean _, java.util.Date _, TemporalAccessor _ ->
                    scalar(ValueShaper.shape(value, maxChars), available);
            // 包括字符串和无法直接序列化的驱动私有类型（如达梦的 INTERVAL）。
            default -> text(value.toString(), available);
        };
    }

    // 未脱敏的数值保留原有 JSON 类型。脱敏按其文本形式判断长度，避免数值列绕过证件号遮盖。
    private Cell scalar(Object value, long available) {
        return mask == null || value == null ? new Cell(value, false) : text(value.toString(), available);
    }

    // 号码只取可确认的整数位。浮点指数、DECIMAL 的补零都不是号码的一部分。
    private Cell numericPhone(Number number, long available) {
        if (number instanceof BigDecimal decimal) {
            var integer = decimal.stripTrailingZeros();
            if (integer.scale() <= 0) {
                return text(integer.toPlainString(), available);
            }
        } else if (number instanceof Float || number instanceof Double) {
            // 超出连续整数范围后，相邻原值可能舍入到同一浮点数，不能再推断尾号。
            double value = number.doubleValue();
            int precision = number instanceof Float ? Float.PRECISION : Double.PRECISION;
            if (Math.abs(value) < (1L << precision) && value == Math.rint(value)) {
                return text(Long.toString((long) value), available);
            }
        } else {
            return text(number.toString(), available);
        }
        return new Cell(Masker.apply(MaskStrategy.FULL, ""), false);
    }

    private Cell binaryCell(String description) {
        // 字节数不是原值中的数字，不能用于生成号码尾号。
        return new Cell(mask == null ? description : Masker.apply(MaskStrategy.FULL, description), false);
    }

    private Cell truncated(String head, long total, boolean exact) {
        // 带长度说明的展示文本不能再作为脱敏输入。拿不到完整原值时整项遮盖。
        return new Cell(mask == null ? ValueShaper.truncated(head, total, exact)
                : Masker.apply(MaskStrategy.FULL, head), true);
    }

    // 号码超长后仍可从原文提取尾号。其余策略超长时都整项遮盖。
    private boolean hideWhenTruncated() {
        return mask != MaskStrategy.PHONE;
    }

    // 证件号脱敏后每个码点至少占一个字节，另有一对引号。
    private boolean maskExceedsBudget(long codePoints, long available) {
        return mask == MaskStrategy.ID_CARD && codePoints + 2L > available;
    }

    private Cell text(String s, long available) {
        if (s == null) {
            return new Cell(null, false);
        }
        // 原文或截断后的前缀一定放不下时，避免再复制整段文本。
        if (mask == null && Math.min(s.length(), maxChars) + 2L > available) {
            return Cell.TOO_LARGE;
        }
        if (!ValueShaper.exceeds(s, maxChars)) {
            if (s.length() + 2L > available && maskExceedsBudget(s.codePointCount(0, s.length()), available)) {
                return Cell.TOO_LARGE;
            }
            return new Cell(Masker.apply(mask, s), false);
        }
        if (mask != null) {
            return new Cell(Masker.apply(hideWhenTruncated() ? MaskStrategy.FULL : mask, s), true);
        }
        return new Cell(ValueShaper.truncate(s, maxChars), true);
    }

    // 二进制位串按无符号整数返回，超过 2^53 时由 ValueShaper 转成字符串
    private static Object bits(byte[] bytes) {
        return bytes == null ? null : ValueShaper.shape(new BigInteger(1, bytes), Integer.MAX_VALUE);
    }

    // 二进制大对象：只取长度，读完就释放
    private static String describeAndFreeBlob(Blob blob) throws SQLException {
        try {
            return ValueShaper.binary(blob.length());
        } finally {
            blob.free();
        }
    }

    // 二进制流：只数字节数，不复制内容
    private static String binaryLength(InputStream in) throws SQLException {
        // 空值保持不变
        if (in == null) {
            return null;
        }
        try (in) {
            return ValueShaper.binary(in.transferTo(OutputStream.nullOutputStream()));
        } catch (IOException e) {
            throw new SQLException("读取二进制字段失败", e);
        }
    }

    // 字符流：只把开头 maxChars 个码点留在内存里，其余只计数，数到 COUNT_LIMIT 为止
    private Cell stream(Reader reader, long available) throws SQLException {
        // 空值保持不变
        if (reader == null) {
            return new Cell(null, false);
        }
        StringBuilder head = new StringBuilder();
        Masker.StreamMask masked = mask == null ? null : Masker.stream(mask);
        long codePoints = 0;
        boolean highSurrogate = false;
        char[] buf = new char[READ_BUFFER];
        // 不限长度（元数据结果）时要读完整段，否则数到 COUNT_LIMIT 为止
        long stopAfter = Math.max(COUNT_LIMIT, maxChars);
        try (reader) {
            int n;
            while (codePoints <= stopAfter && (n = reader.read(buf)) >= 0) {
                for (int i = 0; i < n; i++) {
                    char c = buf[i];
                    // 只有紧接高位代理的低位代理才不单独计数，代理对可能跨两次 read。
                    if (!(highSurrogate && Character.isLowSurrogate(c))) {
                        codePoints++;
                    }
                    highSurrogate = Character.isHighSurrogate(c);
                    if (masked != null) {
                        if (codePoints > maxChars && hideWhenTruncated()) {
                            return truncated("", codePoints, false);
                        }
                        // 证件号的展示长度随原文增长。元数据没有字符截断，放不下时可直接停止。
                        if (maxChars == Integer.MAX_VALUE && maskExceedsBudget(codePoints, available)) {
                            return Cell.TOO_LARGE;
                        }
                        masked.accept(c);
                    } else if (codePoints <= maxChars) {
                        // 每个 UTF-16 单元至少占一个 JSON 字节，另有一对引号。元数据大字段也不能无限缓存。
                        if (head.length() + 3L > available) {
                            return Cell.TOO_LARGE;
                        }
                        head.append(c);
                    }
                }
            }
        } catch (IOException e) {
            throw new SQLException("读取文本字段失败", e);
        }
        if (masked != null && codePoints <= stopAfter) {
            if (maskExceedsBudget(codePoints, available)) {
                return Cell.TOO_LARGE;
            }
            return new Cell(masked.masked(), codePoints > maxChars);
        }
        // 数到上限还没读完时只说明超过了多少，号码也不能用已读部分推测尾号。
        return codePoints <= maxChars ? new Cell(head.toString(), false)
                : truncated(head.toString(), Math.min(codePoints, stopAfter), codePoints <= stopAfter);
    }
}
