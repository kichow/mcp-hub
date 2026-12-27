package com.mcphub.clickhouse;

import com.mcphub.core.ValueShaper;
import com.mcphub.jdbc.SqlDialect.TruncatedText;
import java.io.Writer;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.RandomAccess;
import java.util.Set;
import java.util.UUID;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.io.NumberOutput;
import tools.jackson.databind.json.JsonMapper;

/** 逐项把 Array、Tuple、Map 写成 JSON 文本，只保留单个字段允许返回的开头。 */
final class ClickHouseValues {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    // 同一种类型里，不相等的键一定有不同的文本表示。
    private static final Set<Class<?>> UNIQUE_KEY_TYPES = Set.of(String.class, Boolean.class, Character.class,
            Byte.class, Short.class, Integer.class, Long.class, Float.class, Double.class, BigInteger.class,
            BigDecimal.class, UUID.class);

    private final JsonGenerator json;
    private char[] digits;

    private ClickHouseValues(JsonGenerator json) {
        this.json = json;
    }

    static Object normalize(Object value, int maxChars) throws SQLException {
        // 顶层 byte[] 仍是二进制列；数组里的 byte[] 则和其他基本类型数组一样逐个输出。
        if (!(value instanceof java.sql.Array || value instanceof Object[] || value instanceof List<?>
                || value instanceof Map<?, ?>)) {
            return value;
        }
        var output = new JsonHead(maxChars);
        try (var json = JSON.createGenerator(output)) {
            new ClickHouseValues(json).write(value);
        }
        return output.value();
    }

    private void write(Object value) throws SQLException {
        if (value instanceof Integer n) {
            json.writeNumber(n);
        } else if (value instanceof Long n) {
            writeLong(n);
        } else if (value instanceof BigInteger n) {
            writeBigInteger(n);
        } else if (value instanceof java.sql.Array array) {
            try {
                write(array.getArray());
            } finally {
                array.free();
            }
        } else if (value instanceof Object[] array) {
            json.writeStartArray();
            for (Object element : array) {
                write(element);
            }
            json.writeEndArray();
        } else if (value instanceof List<?> list) {
            json.writeStartArray();
            if (list instanceof RandomAccess) {
                for (int i = 0; i < list.size(); i++) {
                    write(list.get(i));
                }
            } else {
                for (Object element : list) {
                    write(element);
                }
            }
            json.writeEndArray();
        } else if (value instanceof Map<?, ?> map) {
            json.writeStartObject();
            for (var entry : uniqueKeys(map).entrySet()) {
                json.writeName(String.valueOf(entry.getKey()));
                write(entry.getValue());
            }
            json.writeEndObject();
        } else if (value != null && value.getClass().isArray()) {
            writePrimitiveArray(value);
        } else {
            Object shaped = ValueShaper.shape(value, Integer.MAX_VALUE);
            if (shaped == null || shaped instanceof Number || shaped instanceof Boolean) {
                json.writePOJO(shaped);
            } else {
                json.writeString(shaped.toString());
            }
        }
    }

    // Int64 最小值（含负号）和 UInt64 最大值都占 20 个字符，同一字段内按需复用。
    private char[] digits() {
        if (digits == null) {
            digits = new char[20];
        }
        return digits;
    }

    private void writeLong(long n) {
        if (ValueShaper.isSafeInteger(n)) {
            json.writeNumber(n);
        } else {
            char[] buffer = digits();
            json.writeString(buffer, 0, NumberOutput.outputLong(n, buffer, 0));
        }
    }

    private void writeBigInteger(BigInteger n) {
        if (ValueShaper.fitsLong(n)) {
            writeLong(n.longValue());
        } else if (n.signum() > 0 && n.bitLength() == Long.SIZE) {
            // UInt64 的最高位为 1。分出十进制末位后，其余部分可交给 Jackson 按有符号 long 写入。
            long bits = n.longValue();
            char[] buffer = digits();
            int length = NumberOutput.outputLong(Long.divideUnsigned(bits, 10), buffer, 0);
            buffer[length] = (char) ('0' + Long.remainderUnsigned(bits, 10));
            json.writeString(buffer, 0, length + 1);
        } else {
            json.writeString(n.toString());
        }
    }

    // 保持嵌套数组原来的逐元素表示。Jackson 默认会把 byte[] 编为 Base64、char[] 合为字符串。
    private void writePrimitiveArray(Object value) {
        if (value instanceof long[] longs) {
            json.writeStartArray();
            for (long n : longs) {
                writeLong(n);
            }
            json.writeEndArray();
        } else if (value instanceof byte[] bytes) {
            json.writeStartArray();
            for (byte b : bytes) {
                json.writeNumber(b);
            }
            json.writeEndArray();
        } else if (value instanceof char[] chars) {
            json.writeStartArray();
            for (int i = 0; i < chars.length; i++) {
                json.writeString(chars, i, 1);
            }
            json.writeEndArray();
        } else {
            // 其他基本类型数组由 Jackson 直接遍历，避免反射逐项装箱。
            json.writePOJO(value);
        }
    }

    // 同类型的常见键可直接输出。其他键转成字符串后可能同名，保留首次出现的位置和最后一次的值。
    private static Map<?, ?> uniqueKeys(Map<?, ?> map) throws SQLException {
        if (map.size() < 2 || hasUniqueKeyText(map)) {
            return map;
        }
        Map<String, Object> entries = new LinkedHashMap<>();
        for (var entry : map.entrySet()) {
            Object replaced = entries.put(String.valueOf(entry.getKey()), entry.getValue());
            if (replaced != null) {
                // 被覆盖的值也可能嵌套 JDBC 数组，照常读取并释放，但不计入返回的文本。
                try (var discarded = JSON.createGenerator(Writer.nullWriter())) {
                    new ClickHouseValues(discarded).write(replaced);
                }
            }
        }
        return entries;
    }

    private static boolean hasUniqueKeyText(Map<?, ?> map) {
        // 驱动的 LinkedHashMap 按 equals 去重。包装后的身份映射和自定义比较器不能作此假设。
        if (!(map instanceof HashMap<?, ?>)) {
            return false;
        }
        Class<?> type = null;
        for (Object key : map.keySet()) {
            if (key == null || (type != null && key.getClass() != type)) {
                return false;
            }
            type = key.getClass();
        }
        return UNIQUE_KEY_TYPES.contains(type);
    }

    /** 对转义后的 JSON 按码点计长。代理对可能跨两次 write，截断处也要保留完整的代理对。 */
    private static final class JsonHead extends Writer {
        private final int maxChars;
        private final StringBuilder head = new StringBuilder();
        private long total;
        private boolean previousHigh;

        JsonHead(int maxChars) {
            this.maxChars = maxChars;
        }

        @Override
        public void write(char[] chars, int offset, int length) {
            for (int i = offset; i < offset + length; i++) {
                char c = chars[i];
                if (!(previousHigh && Character.isLowSurrogate(c))) {
                    total++;
                }
                if (total <= maxChars) {
                    head.append(c);
                }
                previousHigh = Character.isHighSurrogate(c);
            }
        }

        Object value() {
            return total > maxChars ? new TruncatedText(head.toString(), total) : head.toString();
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }
}
