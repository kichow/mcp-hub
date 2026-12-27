package com.mcphub.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.clickhouse.data.ClickHouseColumn;
import com.clickhouse.jdbc.types.Array;
import com.mcphub.clickhouse.ClickHouseDialect;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.rowset.RowSetMetaDataImpl;
import javax.sql.rowset.RowSetProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

/** 使用 JDBC 结果集走查询的实际整形路径，覆盖驱动预读完当前字段之后的处理。 */
class ClickHouseResultShaperTest {

    private static final CheckedSql SELECT = new CheckedSql("SELECT v", StatementKind.SELECT, 10, LimitChange.NONE,
            false, true);
    private static final ClickHouseDialect DIALECT = new ClickHouseDialect();

    private QueryResult shape(CheckedSql sql, Object value, int rows, int maxChars, int maxBytes) throws SQLException {
        var policy = new GuardPolicy(10, 100, 5, PrecheckMode.OFF, 1, 100, maxChars, maxBytes, true,
                List.of(new MaskRule("phone", MaskStrategy.PHONE)));
        var md = new RowSetMetaDataImpl();
        md.setColumnCount(1);
        md.setColumnName(1, "v");
        md.setColumnLabel(1, "v");
        md.setColumnType(1, Types.OTHER);
        md.setColumnTypeName(1, "Other");
        try (var rs = RowSetProvider.newFactory().createCachedRowSet()) {
            rs.setMetaData(md);
            rs.moveToInsertRow();
            for (int i = 0; i < rows; i++) {
                rs.updateObject(1, value);
                rs.insertRow();
            }
            rs.moveToCurrentRow();
            rs.beforeFirst();
            return new ResultShaper(policy, DIALECT).shape(rs, sql, List.of());
        }
    }

    @Test
    void millionElementArrayDoesNotAllocateAnElementCopyOrFullJson() throws SQLException {
        assertBounded(Collections.nCopies(1_000_000, 0), 2000, "[" + "0,".repeat(999) + "0…(共 2000001 字符)");
    }

    @Test
    void nestedIntegerArraysDoNotBoxEveryElement() throws SQLException {
        int n = 50_000;
        long[] longs = new long[n];
        Arrays.fill(longs, -123_456_789_012L);
        var values = List.of(new int[n], new byte[n], new short[n], longs);
        // 每个位置的 3 个 0 和一个超出 32 位的负数连分隔符共 20 个码点。
        assertBounded(values, 8, "[[0,0,0,…(共 1000009 字符)");
    }

    @Test
    void wideIntegerTuplesDoNotAllocatePerNumber() throws SQLException {
        var tuple = List.of(BigInteger.valueOf(123_456_789_012L), -123_456_789_012L);
        assertBounded(Collections.nCopies(100_000, tuple), 15, "[[123456789012,…(共 2900001 字符)");
    }

    @Test
    void signedAndUnsigned64BitLimitsDoNotAllocateOneStringPerNumber() throws SQLException {
        var tuple = List.of(Long.MIN_VALUE, BigInteger.valueOf(Long.MAX_VALUE),
                new BigInteger("18446744073709551615"), new long[] {Long.MAX_VALUE});
        String first = "[[\"-9223372036854775808\",\"9223372036854775807\","
                + "\"18446744073709551615\",[\"9223372036854775807\"]],";
        assertBounded(Collections.nCopies(50_000, tuple), first.length(), first + "…(共 4700001 字符)");
    }

    @Test
    void wideIntegerArraysKeepBothPrecisionBoundariesAndNeverWrap() throws SQLException {
        long bound = 1L << 53;
        var values = List.of(new long[] {-bound, bound, -bound - 1, bound + 1, Long.MIN_VALUE, Long.MAX_VALUE},
                new BigInteger[] {BigInteger.valueOf(-bound), BigInteger.valueOf(bound),
                        BigInteger.valueOf(-bound - 1), BigInteger.valueOf(bound + 1),
                        BigInteger.ONE.shiftLeft(64), BigInteger.ONE.shiftLeft(64).negate()});
        String limits = "-9007199254740992,9007199254740992,\"-9007199254740993\",\"9007199254740993\"";
        String expected = "[[" + limits + ",\"-9223372036854775808\",\"9223372036854775807\"],["
                + limits + ",\"18446744073709551616\",\"-18446744073709551616\"]]";
        assertEquals(expected, shape(SELECT, values, 1, 512, 512).rows().getFirst().getFirst());
    }

    @Test
    void unsignedArrayKeepsNineteenAndTwentyDigitsAcrossTheSignedLimit() throws SQLException {
        var values = new Array(ClickHouseColumn.of("v", "Array(UInt64)"), new BigInteger[] {
                BigInteger.valueOf(Long.MAX_VALUE), BigInteger.ONE.shiftLeft(63),
                BigInteger.TEN.pow(19).subtract(BigInteger.ONE), BigInteger.TEN.pow(19),
                BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)});
        String expected = "[\"9223372036854775807\",\"9223372036854775808\",\"9999999999999999999\","
                + "\"10000000000000000000\",\"18446744073709551615\"]";
        assertEquals(expected, shape(SELECT, values, 1, 512, 512).rows().getFirst().getFirst());
        assertThrows(SQLException.class, values::getArray);
    }

    @Test
    void nestedRandomAccessListsDoNotNeedAnIteratorForEveryTuple() throws SQLException {
        assertBounded(Collections.nCopies(100_000, List.of(0)), 5, "[[0],…(共 400001 字符)");
    }

    private void assertBounded(Object items, int maxChars, String expected) throws SQLException {
        var bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        assumeTrue(bean != null && bean.isThreadAllocatedMemorySupported() && bean.isThreadAllocatedMemoryEnabled()
                && !Thread.currentThread().isVirtual());
        // 用同一组类型预热，排除 JDBC 和各类 Jackson 序列化器首次加载的开销。
        shape(SELECT, items, 1, maxChars, 262144);
        long before = bean.getCurrentThreadAllocatedBytes();
        QueryResult result = shape(SELECT, items, 1, maxChars, 262144);
        long allocated = bean.getCurrentThreadAllocatedBytes() - before;
        assertEquals(expected, result.rows().getFirst().getFirst());
        assertEquals(1, result.warnings().size());
        assertFalse(result.truncated());
        assertTrue(allocated < 1024 * 1024, "单个数组整形分配了 " + allocated + " 字节");
    }

    @Test
    void stringKeysComparedByIdentityStillCoalesceByText() throws SQLException {
        var map = new IdentityHashMap<String, Integer>();
        map.put(new String("field"), 1);
        map.put(new String("field"), 1);
        for (var wrapper : List.of(map, Collections.unmodifiableMap(map), Collections.synchronizedMap(map))) {
            assertEquals("{\"field\":1}", shape(SELECT, wrapper, 1, 50, 512).rows().getFirst().getFirst());
        }
    }

    @Test
    void nestedPrimitivesAndPrivateDriverTypesRetainTheirJsonRepresentation() throws SQLException {
        Object interval = new Object() {
            @Override
            public String toString() {
                return "1 DAY";
            }
        };
        var values = List.of(new long[] {1L << 53, Long.MAX_VALUE}, new boolean[] {true, false},
                new short[] {-3, 4}, new double[] {1.25, Double.POSITIVE_INFINITY}, new float[] {Float.NaN},
                new char[] {'a', '中'}, interval);
        String expected = "[[9007199254740992,\"9223372036854775807\"],[true,false],[-3,4],"
                + "[1.25,\"Infinity\"],[\"NaN\"],[\"a\",\"中\"],\"1 DAY\"]";
        assertEquals(expected, shape(SELECT, values, 1, 512, 512).rows().getFirst().getFirst());
    }

    @ParameterizedTest
    @ValueSource(ints = {1997, 3997, 3999, 7999})
    void countsEscapedJsonAcrossBufferBoundariesAndAppliesByteBudget(int length) throws SQLException {
        String text = "x".repeat(length);
        var items = List.of(text + "🍀中\n\"");
        String expected = "[\"" + text + "🍀…(共 " + (length + 10) + " 字符)";
        var json = new JsonMapper();
        String warning = "列 v 的值超过 " + (length + 3) + " 字符，已截断；需要完整内容时请用 SUBSTRING 等函数分段查询";
        var single = new QueryResult(List.of(new Column("v", "Other")), List.of(List.of(expected)), false,
                null, List.of(warning));
        int bytes = json.writeValueAsBytes(single).length;
        assertEquals(single, shape(SELECT, items, 1, length + 3, bytes));
        assertThrows(ToolUserException.class, () -> shape(SELECT, items, 1, length + 3, bytes - 1));
        QueryResult result = shape(SELECT, items, 2, length + 3, bytes + 100);
        assertEquals(List.of(List.of(expected)), result.rows());
        assertTrue(result.truncated());
        assertEquals(1, result.warnings().size());
        assertTrue(result.warnings().getFirst().contains("列 v 的值超过 " + (length + 3)));
        assertTrue(json.writeValueAsBytes(result).length <= bytes + 100);
    }

    @Test
    void incompleteNormalizedPhoneIsFullyMaskedAndBudgetedAfterMasking() throws SQLException {
        var alias = new CheckedSql("SELECT phone AS v", StatementKind.SELECT, 10, LimitChange.NONE,
                false, true, null, Map.of("v", Set.of("phone")));
        QueryResult result = shape(alias, List.of("13812345678"), 2, 11, 512);
        assertEquals(List.of(List.of("******"), List.of("******")), result.rows());
        assertEquals(1, result.warnings().size());
        assertFalse(result.truncated());
        int bytes = new JsonMapper().writeValueAsBytes(result).length;
        assertEquals(result, shape(alias, List.of("13812345678"), 2, 11, bytes));
    }

    @Test
    void nestedValuesKeepScalarTypesMapOrderAndLastStringifiedKey() throws SQLException {
        var column = ClickHouseColumn.of("v", "Array(Int32)");
        var overwritten = new Array(column, new Object[] {7});
        var retained = new Array(column, new Object[] {1, 2});
        var values = new LinkedHashMap<Object, Object>();
        values.put(1, List.of(overwritten));
        values.put("array", retained);
        values.put("1", new Object[] {true, null, new int[] {3, 4}, new byte[] {-1, 2}});
        values.put(null, List.of(new BigDecimal("1.2300"), new BigInteger("18446744073709551615"),
                1L << 53, Long.MIN_VALUE, LocalDate.of(2026, 1, 2), Map.of("nested", List.of("中"))));
        String expected = "{\"1\":[true,null,[3,4],[-1,2]],\"array\":[1,2],\"null\":[\"1.2300\","
                + "\"18446744073709551615\",9007199254740992,\"-9223372036854775808\",\"2026-01-02\","
                + "{\"nested\":[\"中\"]}]}";
        var result = shape(SELECT, values, 1, expected.length(), 4096);
        assertEquals(List.of(List.of(expected)), result.rows());
        assertTrue(result.warnings().isEmpty());
        assertThrows(SQLException.class, retained::getArray);
        assertThrows(SQLException.class, overwritten::getArray);
    }

    @Test
    void freesNestedDriverArraysEvenAfterThePrefixOrOnReadFailure() throws SQLException {
        var column = ClickHouseColumn.of("v", "Array(Int32)");
        var inner = new Array(column, new Object[] {1, 2});
        var outer = new Array(column, new Object[] {0, inner});
        assertEquals("[0…(共 9 字符)", shape(SELECT, outer, 1, 2, 512).rows().getFirst().getFirst());
        assertThrows(SQLException.class, outer::getArray);
        assertThrows(SQLException.class, inner::getArray);

        var failing = new Array(column, new Object[0]) {
            @Override
            public Object getArray() throws SQLException {
                throw new SQLException("read failed");
            }
        };
        var error = assertThrows(SQLException.class, () -> shape(SELECT, failing, 1, 2, 512));
        assertEquals("read failed", error.getMessage());
        assertThrows(SQLException.class, failing::getBaseType);
    }

    @Test
    void metadataAndLegacyNormalizationKeepTheFullJsonAndBinaryColumnsStayBinary() throws SQLException {
        var show = new CheckedSql("SHOW TABLES", StatementKind.SHOW, null, LimitChange.NONE, false, false);
        var value = List.of("abc", "🍀");
        String expected = "[\"abc\",\"🍀\"]";
        assertEquals(expected, DIALECT.normalizeValue(value));
        var result = shape(show, value, 1, 2, 512);
        assertEquals(List.of(List.of(expected)), result.rows());
        assertTrue(result.warnings().isEmpty());
        assertEquals("<二进制 3 字节>", shape(SELECT, new byte[3], 1, 4, 512).rows().getFirst().getFirst());
    }
}
