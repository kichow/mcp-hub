package com.mcphub.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import com.sun.management.ThreadMXBean;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Blob;
import java.sql.Clob;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import javax.sql.rowset.serial.SerialBlob;
import javax.sql.rowset.serial.SerialClob;
import javax.sql.rowset.serial.SerialException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class ResultShaperTest {

    private static final List<MaskRule> RULES = List.of(new MaskRule(".*(phone|mobile).*", MaskStrategy.PHONE));
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final CheckedSql SHOW = new CheckedSql("SHOW CREATE TABLE t", StatementKind.SHOW, null,
            LimitChange.NONE, false, false);

    private static GuardPolicy policy(boolean masking, int maxResultBytes) {
        return policy(masking, 2000, maxResultBytes);
    }

    private static GuardPolicy policy(boolean masking, int chars, int bytes) {
        return new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, chars, bytes, masking, RULES);
    }

    private static GuardPolicy maskPolicy(String column, MaskStrategy mask, int chars, int bytes) {
        return new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, chars, bytes, true,
                List.of(new MaskRule(column, mask)));
    }

    private static int bytes(QueryResult result) {
        return JSON.writeValueAsString(result).getBytes(StandardCharsets.UTF_8).length;
    }

    private static CheckedSql checked(LimitChange change, Integer limit) {
        return new CheckedSql("SELECT 1", StatementKind.SELECT, limit, change, false, true);
    }

    // 构造一个单列结果集：labels 与 names 分别是列别名和原始列名，每行的值由 rowValue 给出
    private static ResultSet resultSet(String label, String name, int rows, IntFunction<Object> rowValue)
            throws SQLException {
        return resultSet(label, name, Types.VARCHAR, "VARCHAR", rows, rowValue);
    }

    private static ResultSet resultSet(String label, String name, int jdbcType, String typeName, int rows,
                                       IntFunction<Object> rowValue) throws SQLException {
        ResultSetMetaData md = mock(ResultSetMetaData.class);
        when(md.getColumnCount()).thenReturn(1);
        when(md.getColumnLabel(1)).thenReturn(label);
        when(md.getColumnName(1)).thenReturn(name);
        when(md.getColumnTypeName(1)).thenReturn(typeName);
        when(md.getColumnType(1)).thenReturn(jdbcType);
        ResultSet rs = mock(ResultSet.class);
        when(rs.getMetaData()).thenReturn(md);
        AtomicInteger cursor = new AtomicInteger(-1);
        when(rs.next()).thenAnswer(inv -> cursor.incrementAndGet() < rows);
        when(rs.getObject(1)).thenAnswer(inv -> rowValue.apply(cursor.get()));
        when(rs.getString(1)).thenAnswer(inv -> (String) rowValue.apply(cursor.get()));
        when(rs.getBytes(1)).thenAnswer(inv -> (byte[]) rowValue.apply(cursor.get()));
        when(rs.getCharacterStream(1)).thenAnswer(inv -> (Reader) rowValue.apply(cursor.get()));
        when(rs.getBinaryStream(1)).thenAnswer(inv -> (java.io.InputStream) rowValue.apply(cursor.get()));
        return rs;
    }

    // 按类型名决定读法的方言，其余默认
    private static SqlDialect dialectReading(ColumnRead read) {
        SqlDialect dialect = mock(SqlDialect.class);
        when(dialect.columnRead(anyInt(), anyString())).thenReturn(read);
        return dialect;
    }

    @Test
    void masksByOriginalColumnNameEvenWithAlias() throws SQLException {
        ResultSet rs = resultSet("p", "phone", 1, i -> "13812345678");
        QueryResult r = new ResultShaper(policy(true, 256 * 1024)).shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals("p", r.columns().get(0).name());
        assertEquals("138****5678", r.rows().get(0).get(0));
    }

    @Test
    void maskingCanBeDisabled() throws SQLException {
        ResultSet rs = resultSet("p", "phone", 1, i -> "13812345678");
        QueryResult r = new ResultShaper(policy(false, 256 * 1024)).shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals("13812345678", r.rows().get(0).get(0));
    }

    @ParameterizedTest
    @ValueSource(ints = {9, 10})
    void phoneUsesOnlyDigitsFromTheOriginalValue(int maxChars) throws SQLException {
        Object[] values = {"13812345678", "0571-888866", "123-4-5-6-", new SerialClob("138-1234-5678".toCharArray())};
        ResultSet rs = resultSet("p", "phone", values.length, i -> values[i]);
        QueryResult r = new ResultShaper(policy(true, maxChars, 4096)).shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals(List.of(List.of("138****5678"), List.of("******66"), List.of("******"), List.of("138****5678")),
                r.rows());
        assertEquals(1, r.warnings().size());
    }

    @Test
    void phoneMasksAvoidRoundedAndFractionalDigits() throws SQLException {
        var values = List.of(13_812_345_678f, 13812345.5d, new BigDecimal("13812345678.50"),
                Double.NaN, Double.POSITIVE_INFINITY, 0x1.0p53, 0x1.0p24f);
        var rs = resultSet("p", "phone", Types.DOUBLE, "DOUBLE", values.size(), values::get);
        var result = new ResultShaper(policy(true, 4096)).shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals(java.util.Collections.nCopies(values.size(), List.of("******")), result.rows());
    }

    @ParameterizedTest
    @ValueSource(ints = {9, 2000})
    void numericPhoneMasksIgnoreExponentAndDecimalPadding(int maxChars) throws SQLException {
        var values = List.of(13_812_345_678d, new BigDecimal("13812345678.00"), new BigDecimal("1.38123456E+10"),
                12_345_678f);
        var rs = resultSet("p", "phone", Types.DOUBLE, "DOUBLE", values.size(), values::get);
        var result = new ResultShaper(policy(true, maxChars, 4096)).shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals(List.of(List.of("138****5678"), List.of("138****5678"), List.of("138****5600"),
                List.of("******78")), result.rows());
        assertEquals(maxChars == 9 ? 1 : 0, result.warnings().size());
    }

    @Test
    void streamedPhoneKeepsTheRealSuffixBeyondTheFirstBuffer() throws SQLException {
        var reader = new StringReader("1381234" + "-".repeat(10000) + "5678");
        ResultSet rs = resultSet("p", "phone", 1, i -> reader);
        QueryResult result = new ResultShaper(policy(true, 9, 4096), dialectReading(ColumnRead.CHARACTER_STREAM))
                .shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals("138****5678", result.rows().getFirst().getFirst());
        assertThrows(IOException.class, reader::read);
    }

    @Test
    void binarySizeIsNotARealPhoneNumber() throws SQLException {
        Blob blob = mock(Blob.class);
        when(blob.length()).thenReturn(12_345_678L);
        var rs = resultSet("p", "phone", 1, i -> blob);
        var result = new ResultShaper(policy(true, 4096)).shape(rs, checked(LimitChange.NONE, 1), List.of());
        assertEquals("******", result.rows().getFirst().getFirst());
        verify(blob).free();
    }

    @Test
    void stopsAtMaxResultBytes() throws SQLException {
        String kb = "x".repeat(1024);
        ResultSet rs = resultSet("v", "v", 1000, i -> kb);
        ResultShaper.Shaped s = new ResultShaper(policy(true, 256 * 1024)).read(rs, checked(LimitChange.NONE, 1000),
                List.of());
        QueryResult r = s.result();
        assertTrue(r.rows().size() < 1000);
        assertTrue(r.truncated());
        assertTrue(r.truncatedReason().contains("256KB"));
        // A7：提前停止读取，结果集里还有没读的行，由句柄决定怎么收尾
        assertTrue(s.stoppedEarly());
        assertTrue(bytes(r) <= 256 * 1024);
    }

    @Test
    void exactByteBoundaryIncludesEscapedColumnValueAndPrecheckWarning() throws SQLException {
        String label = "列\"😀\n";
        String value = "\t中\n\"\\\u0000😀".repeat(20);
        List<String> warnings = List.of("警告\n\"😀");
        var expected = new QueryResult(List.of(new Column(label, "VARCHAR")), List.of(List.of(value)), false,
                null, warnings);
        int limit = bytes(expected);
        var sql = checked(LimitChange.NONE, 1);
        assertEquals(expected, new ResultShaper(policy(false, limit)).shape(
                resultSet(label, label, 1, i -> value), sql, warnings));
        var tooSmall = new ResultShaper(policy(false, limit - 1));
        var error = assertThrows(ToolUserException.class, () -> tooSmall.shape(
                resultSet(label, label, 1, i -> value), sql, warnings));
        assertTrue(error.getMessage().contains("字节上限"));
    }

    @Test
    void rejectsAnOversizedHeaderBeforeReadingAnyRows() throws SQLException {
        ResultSet rs = resultSet("v", "v", 0, i -> null);
        when(rs.next()).thenThrow(new AssertionError("列和预检警告已经超限"));
        assertThrows(ToolUserException.class, () -> new ResultShaper(policy(false, 256))
                .shape(rs, checked(LimitChange.NONE, 10), List.of("警".repeat(100))));
    }

    @Test
    void keepsTheLongestPrefixThatFitsWithTheByteLimitMessage() throws SQLException {
        int limit = 1024;
        int overhead = bytes(new QueryResult(List.of(new Column("v", "VARCHAR")), List.of(List.of("")), true,
                "返回内容超过 1KB 上限，已截断", List.of()));
        String first = "x".repeat(limit - overhead);
        Object[] data = {first, true, null, 42, "y".repeat(1024)};
        ResultSet rs = resultSet("v", "v", data.length, i -> data[i]);
        var shaped = new ResultShaper(policy(false, limit)).read(rs, checked(LimitChange.NONE, 10), List.of());
        assertTrue(shaped.stoppedEarly());
        assertTrue(shaped.result().truncated());
        assertEquals(List.of(List.of(first)), shaped.result().rows());
        assertEquals(limit, bytes(shaped.result()));
    }

    @Test
    void fieldWarningsOnlyBelongToRowsThatSurvivedTheBudget() throws SQLException {
        ResultSet rs = resultSet("v", "v", 3, i -> switch (i) {
            case 0 -> "ok";
            case 1 -> "much too long";
            default -> throw new AssertionError("超限后仍在读取");
        });
        var shaped = new ResultShaper(policy(false, 5, 240)).read(rs, checked(LimitChange.NONE, 10), List.of("w"));
        assertTrue(shaped.stoppedEarly());
        assertEquals(List.of(List.of("ok")), shaped.result().rows());
        assertEquals(List.of("w"), shaped.result().warnings());
        assertTrue(bytes(shaped.result()) <= 240);
    }

    @Test
    void rowLimitMessageAlsoNeedsToFit() throws SQLException {
        String value = "q".repeat(240);
        var sql = checked(LimitChange.ADDED, 2);
        var expected = new QueryResult(List.of(new Column("v", "VARCHAR")), List.of(List.of(value), List.of(value)),
                true, "未写 LIMIT，已自动限制为 2 行，可能还有更多", List.of());
        int limit = bytes(expected);
        assertEquals(expected, new ResultShaper(policy(false, limit)).shape(
                resultSet("v", "v", 2, i -> value), sql, List.of()));
        var limited = new ResultShaper(policy(false, limit - 1)).shape(
                resultSet("v", "v", 2, i -> value), sql, List.of());
        assertTrue(limited.truncated());
        assertEquals(List.of(List.of(value)), limited.rows());
        assertTrue(bytes(limited) < limit);
    }

    @Test
    void reportsAutoLimit() throws SQLException {
        ResultSet rs = resultSet("v", "v", 200, i -> "a");
        QueryResult r = new ResultShaper(policy(true, 256 * 1024)).shape(rs, checked(LimitChange.ADDED, 200), List.of());
        assertTrue(r.truncated());
        assertEquals("未写 LIMIT，已自动限制为 200 行，可能还有更多", r.truncatedReason());
    }

    @Test
    void reportsCappedLimit() throws SQLException {
        ResultSet rs = resultSet("v", "v", 1000, i -> "a");
        QueryResult r = new ResultShaper(policy(true, 256 * 1024)).shape(rs, checked(LimitChange.CAPPED, 1000), List.of());
        assertTrue(r.truncated());
        assertEquals("LIMIT 超过上限，已压到 1000 行", r.truncatedReason());
    }

    @Test
    void notTruncatedWhenFewerRows() throws SQLException {
        ResultSet rs = resultSet("v", "v", 3, i -> "a");
        ResultShaper.Shaped s = new ResultShaper(policy(true, 256 * 1024)).read(rs, checked(LimitChange.ADDED, 200),
                List.of());
        QueryResult r = s.result();
        assertFalse(r.truncated());
        assertNull(r.truncatedReason());
        assertEquals(3, r.rows().size());
        assertFalse(s.stoppedEarly());
    }

    @Test
    void userWrittenLimitIsNotReportedAsTruncated() throws SQLException {
        ResultSet rs = resultSet("v", "v", 10, i -> "a");
        QueryResult r = new ResultShaper(policy(true, 256 * 1024)).shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertFalse(r.truncated());
    }

    @Test
    void statementWithoutLimitIsCappedByMaxRows() throws SQLException {
        ResultSet rs = resultSet("v", "v", 1000, i -> "a");
        CheckedSql show = new CheckedSql("SHOW TABLES", StatementKind.SHOW, null, LimitChange.NONE, false, false);
        QueryResult r = new ResultShaper(policy(true, 256 * 1024)).shape(rs, show, List.of("w"));
        assertTrue(r.truncated());
        assertEquals(List.of("w"), r.warnings());
    }

    // 没有 getter 的驱动私有类型，Jackson 默认无法序列化
    private static final class DriverInterval {
        private final int days = 3;

        @Override
        public String toString() {
            return "INTERVAL '" + days + "' DAY";
        }
    }

    @Test
    void a5ClobBlobAndDriverTypesAreSerializable() throws Exception {
        SerialClob clob = new SerialClob("a".repeat(2500).toCharArray());
        SerialClob shortClob = new SerialClob("hello".toCharArray());
        SerialBlob blob = new SerialBlob(new byte[300]);
        Object[] values = {clob, shortClob, blob, new DriverInterval()};
        ResultSet rs = resultSet("v", "v", Types.OTHER, "OTHER", values.length, i -> values[i]);
        QueryResult r = new ResultShaper(policy(false, 256 * 1024)).shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals("a".repeat(2000) + "…(共 2500 字符)", r.rows().get(0).get(0));
        assertEquals("hello", r.rows().get(1).get(0));
        assertEquals("<二进制 300 字节>", r.rows().get(2).get(0));
        assertEquals("INTERVAL '3' DAY", r.rows().get(3).get(0));
        // 整个结果能序列化成 JSON
        String json = new JsonMapper().writeValueAsString(r);
        assertTrue(json.contains("INTERVAL '3' DAY"), json);
        // 读完当前行就释放大对象
        assertThrows(SerialException.class, clob::length);
        assertThrows(SerialException.class, blob::length);
    }

    @ParameterizedTest
    @ValueSource(ints = {1999, 2000, 2001})
    void clobLengthAndPrefixCountCodePoints(int count) throws SQLException {
        SerialClob clob = new SerialClob("😀".repeat(count).toCharArray());
        QueryResult r = new ResultShaper(policy(false, 256 * 1024)).shape(
                resultSet("v", "v", 1, i -> clob), checked(LimitChange.NONE, 10), List.of());
        assertEquals("😀".repeat(Math.min(count, 2000)) + (count > 2000 ? "…(共 2001 字符)" : ""),
                r.rows().getFirst().getFirst());
        assertEquals(count > 2000 ? 1 : 0, r.warnings().size());
        assertThrows(SerialException.class, clob::length);
    }

    @Test
    void clobSurrogatePairCanCrossTheReadBufferAtTheCut() throws SQLException {
        String head = "中".repeat(8191) + "😀";
        var clob = new SerialClob((head + "文").toCharArray());
        QueryResult r = new ResultShaper(policy(false, 8192, 65536)).shape(
                resultSet("v", "v", 1, i -> clob), checked(LimitChange.NONE, 10), List.of());
        assertEquals(head + "…(共 8193 字符)", r.rows().getFirst().getFirst());
    }

    // 模拟超长字段，超过指定读取量后继续读就报错。
    private static final class RepeatingReader extends Reader {
        private final char value;
        private final long failAt;
        private long read;
        private boolean closed;

        private RepeatingReader(char value, long failAt) {
            this.value = value;
            this.failAt = failAt;
        }

        @Override
        public int read(char[] buf, int off, int len) throws IOException {
            if (read >= failAt) {
                throw new IOException("读取超过上限");
            }
            read += len;
            java.util.Arrays.fill(buf, off, off + len, value);
            return len;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    @Test
    void clobReadFailureClosesTheStreamAndFreesTheClob() throws SQLException {
        Clob clob = mock(Clob.class);
        var reader = new RepeatingReader('x', 0);
        when(clob.getCharacterStream()).thenReturn(reader);
        var rs = resultSet("v", "v", 1, i -> clob);
        SQLException error = assertThrows(SQLException.class, () -> new ResultShaper(policy(false, 4096))
                .shape(rs, checked(LimitChange.NONE, 1), List.of()));
        assertTrue(error.getCause() instanceof IOException);
        assertTrue(reader.closed);
        verify(clob).free();
    }

    @Test
    void oversizedMetadataStreamStopsWithoutMaterializingTheWholeField() throws SQLException {
        var reader = new RepeatingReader('x', 16 * 1024);
        var shaper = new ResultShaper(policy(false, 1024), dialectReading(ColumnRead.CHARACTER_STREAM));
        assertThrows(ToolUserException.class, () -> shaper.shape(
                resultSet("v", "v", 1, i -> reader), SHOW, List.of()));
        assertTrue(reader.closed);
    }

    @ParameterizedTest
    @EnumSource(MaskStrategy.class)
    void stringsAndCharacterStreamsApplyTheSameLimits(MaskStrategy mask) throws SQLException {
        var values = List.of("😀A", "😀文A😄", "u@x.org", "13812345678", "B" + "😀".repeat(8191) + "Z");
        var policy = maskPolicy("v", mask, 7, 1024);
        var sql = checked(LimitChange.NONE, 10);
        var strings = new ResultShaper(policy, dialectReading(ColumnRead.STRING)).shape(
                resultSet("v", "v", values.size(), values::get), sql, List.of());
        var streams = new ResultShaper(policy, dialectReading(ColumnRead.CHARACTER_STREAM)).shape(
                resultSet("v", "v", values.size(), i -> new StringReader(values.get(i))), sql, List.of());
        assertEquals(strings, streams);
        assertEquals(1, streams.warnings().size());
    }

    @Test
    void streamedIdCardsUseWholeCodePointsAcrossReaderBuffers() throws SQLException {
        var policy = maskPolicy("id_card", MaskStrategy.ID_CARD, 8193, 16384);
        var cards = List.of("😀A", "A😀", "😀AB", "😀" + "a".repeat(8189) + "😄");
        var rs = resultSet("id_card", "id_card", cards.size(), i -> new StringReader(cards.get(i)));
        var result = new ResultShaper(policy, dialectReading(ColumnRead.CHARACTER_STREAM))
                .shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals(List.of(List.of("******"), List.of("******"), List.of("😀*B"),
                List.of("😀" + "*".repeat(8189) + "😄")), result.rows());
    }

    @Test
    void maskedIdentifierLargerThanTheWholeMetadataBudgetStopsReadingEarly() throws SQLException {
        var policy = maskPolicy("id_card", MaskStrategy.ID_CARD, 2000, 1024);
        var reader = new RepeatingReader('x', 16 * 1024);
        var shaper = new ResultShaper(policy, dialectReading(ColumnRead.CHARACTER_STREAM));
        assertThrows(ToolUserException.class, () -> shaper.shape(
                resultSet("id_card", "id_card", 1, i -> reader), SHOW, List.of()));
        assertTrue(reader.closed);
    }

    @Test
    void hugeIdentifierDoesNotAllocateAMaskBeyondTheMetadataBudget() throws SQLException {
        var bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        assumeTrue(bean != null && bean.isThreadAllocatedMemorySupported() && bean.isThreadAllocatedMemoryEnabled()
                && !Thread.currentThread().isVirtual());
        var policy = maskPolicy("id_card", MaskStrategy.ID_CARD, 2000, 1024);
        var shaper = new ResultShaper(policy);
        String value = "x".repeat(2_000_000);
        var warmup = resultSet("id_card", "id_card", 1, i -> value);
        assertThrows(ToolUserException.class, () -> shaper.shape(warmup, SHOW, List.of()));
        var rs = resultSet("id_card", "id_card", 1, i -> value);
        long start = bean.getCurrentThreadAllocatedBytes();
        assertThrows(ToolUserException.class, () -> shaper.shape(rs, SHOW, List.of()));
        long bytes = bean.getCurrentThreadAllocatedBytes() - start;
        assertTrue(bytes < 512 * 1024, "超限字段分配了 " + bytes + " 字节");
    }

    @Test
    void streamedEmailKeepsOnlyTheDomainAndRejectsMalformedSuffixes() throws SQLException {
        var policy = maskPolicy("email", MaskStrategy.EMAIL, 2000, 1024);
        var emails = List.of("x".repeat(2_000_000) + "@example.com", "甲@例子.公司", "@bad", "u@a.b@a.c",
                "u@domain.com 电话", "Bob <u@example.com>", "u@" + "a.".repeat(125) + "org>");
        var rs = resultSet("email", "email", emails.size(), i -> new StringReader(emails.get(i)));
        var shaper = new ResultShaper(policy, dialectReading(ColumnRead.CHARACTER_STREAM));
        var result = shaper.shape(rs, SHOW, List.of());
        assertEquals(List.of("***@example.com", "***@例子.公司", "******", "******", "******", "***@example.com>",
                        "***@" + "a.".repeat(125) + "org>"),
                result.rows().stream().map(List::getFirst).toList());
        assertTrue(bytes(result) <= 1024);
    }

    @Test
    void fullyCoveredTruncatedValuesDoNotReadTheRestOfTheStream() throws SQLException {
        for (var strategy : List.of(MaskStrategy.EMAIL, MaskStrategy.ID_CARD, MaskStrategy.FULL)) {
            var policy = maskPolicy("v", strategy, 9, 1024);
            var reader = new RepeatingReader('x', 16 * 1024);
            var shaper = new ResultShaper(policy, dialectReading(ColumnRead.CHARACTER_STREAM));
            var result = shaper.shape(resultSet("v", "v", 1, i -> reader), checked(LimitChange.NONE, 1), List.of());
            assertEquals("******", result.rows().getFirst().getFirst());
            assertEquals(1, result.warnings().size());
            assertTrue(reader.closed);
        }
    }

    @Test
    void a2CharacterStreamReadsOnlyTheHead() throws SQLException {
        String emoji = "😀";
        Object[] values = {new StringReader("a".repeat(2500)), new StringReader(emoji.repeat(2001)),
                new StringReader("short")};
        ResultSet rs = resultSet("v", "v", Types.LONGVARCHAR, "LONGTEXT", values.length, i -> values[i]);
        QueryResult r = new ResultShaper(policy(false, 256 * 1024), dialectReading(ColumnRead.CHARACTER_STREAM))
                .shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals("a".repeat(2000) + "…(共 2500 字符)", r.rows().get(0).get(0));
        // 按码点计数，不切开 emoji
        assertEquals(emoji.repeat(2000) + "…(共 2001 字符)", r.rows().get(1).get(0));
        assertEquals("short", r.rows().get(2).get(0));
    }

    @Test
    void a2VeryLongStreamOnlySaysItExceedsTheCountLimit() throws SQLException {
        // 不断产出字符、不占内存的超长文本：数到上限就不再往下读
        var endless = new RepeatingReader('x', ColumnReader.COUNT_LIMIT + 1);
        ResultSet rs = resultSet("v", "v", Types.LONGVARCHAR, "LONGTEXT", 1, i -> endless);
        QueryResult r = new ResultShaper(policy(false, 256 * 1024), dialectReading(ColumnRead.CHARACTER_STREAM))
                .shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals("x".repeat(2000) + "…(超过 " + ColumnReader.COUNT_LIMIT + " 字符)", r.rows().get(0).get(0));
    }

    @Test
    void clobPhoneWithUnconfirmedTailIsFullyCovered() throws SQLException {
        Clob clob = mock(Clob.class);
        var endless = new RepeatingReader('1', ColumnReader.COUNT_LIMIT + 1);
        when(clob.getCharacterStream()).thenReturn(endless);
        var rs = resultSet("phone", "phone", 1, i -> clob);
        var result = new ResultShaper(policy(true, 9, 4096)).shape(rs, checked(LimitChange.NONE, 1), List.of());
        assertEquals("******", result.rows().getFirst().getFirst());
        assertTrue(endless.closed);
        verify(clob).free();
    }

    @Test
    void a2BinaryStreamOnlyCountsBytes() throws SQLException {
        ResultSet rs = resultSet("v", "v", Types.LONGVARBINARY, "LONGBLOB", 1,
                i -> new ByteArrayInputStream(new byte[5000]));
        QueryResult r = new ResultShaper(policy(false, 256 * 1024), dialectReading(ColumnRead.BINARY_LENGTH))
                .shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals("<二进制 5000 字节>", r.rows().get(0).get(0));
    }

    @Test
    void a4StringReadKeepsServerText() throws SQLException {
        ResultSet rs = resultSet("v", "v", Types.DATE, "DATE", 1, i -> "0000-00-00");
        QueryResult r = new ResultShaper(policy(false, 256 * 1024), dialectReading(ColumnRead.STRING))
                .shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals("0000-00-00", r.rows().get(0).get(0));
    }

    @Test
    void numericIdentifiersUseTheSameMaskingLimitsAsText() throws SQLException {
        var policy = maskPolicy("id_card", MaskStrategy.ID_CARD, 4, 1024);
        var values = List.of(1234L, 12345L, 123456789L, new BigDecimal("123.00"));
        var rs = resultSet("id", "id_card", Types.BIGINT, "BIGINT", values.size(), values::get);
        var result = new ResultShaper(policy).shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals(List.of(List.of("1**4"), List.of("******"), List.of("******"), List.of("******")), result.rows());
        assertEquals(1, result.warnings().size());

        var bits = resultSet("id", "id_card", Types.BIT, "BIT", 2,
                i -> i == 0 ? new byte[] {0x04, (byte) 0xd2} : new byte[] {0x30, 0x39});
        var fromBits = new ResultShaper(policy, dialectReading(ColumnRead.UNSIGNED_BITS))
                .shape(bits, checked(LimitChange.NONE, 10), List.of());
        assertEquals(List.of(List.of("1**4"), List.of("******")), fromBits.rows());
        assertEquals(1, fromBits.warnings().size());
    }

    @Test
    void a9BitsReadAsUnsignedNumber() throws SQLException {
        Object[] values = {new byte[] {5}, new byte[] {1}, new byte[] {-1, -1, -1, -1, -1, -1, -1, -1}, null};
        ResultSet rs = resultSet("v", "v", Types.BIT, "BIT", values.length, i -> values[i]);
        QueryResult r = new ResultShaper(policy(false, 256 * 1024), dialectReading(ColumnRead.UNSIGNED_BITS))
                .shape(rs, checked(LimitChange.NONE, 10), List.of());
        assertEquals(5L, r.rows().get(0).get(0));
        assertEquals(1L, r.rows().get(1).get(0));
        // 超过 2^53 的按字符串返回
        assertEquals("18446744073709551615", r.rows().get(2).get(0));
        assertNull(r.rows().get(3).get(0));
    }

    @Test
    void a11TruncatedColumnIsWarnedOnce() throws SQLException {
        ResultSet rs = resultSet("body", "body", 3, i -> i == 1 ? "short" : "a".repeat(2500));
        QueryResult r = new ResultShaper(policy(false, 256 * 1024)).shape(rs, checked(LimitChange.NONE, 10),
                List.of("w"));
        assertEquals(2, r.warnings().size(), r.warnings().toString());
        assertEquals("w", r.warnings().get(0));
        assertTrue(r.warnings().get(1).contains("body") && r.warnings().get(1).contains("2000"),
                r.warnings().get(1));
    }

    @Test
    void a11MetadataValuesOnlyLimitedByTotalSize() throws SQLException {
        String ddl = "CREATE TABLE t (" + "c int, ".repeat(600) + "d int)";
        ResultSet rs = resultSet("Create Table", "Create Table", 1, i -> ddl);
        QueryResult r = new ResultShaper(policy(false, 256 * 1024)).shape(rs, SHOW, List.of());
        assertEquals(ddl, r.rows().get(0).get(0));
        assertTrue(r.warnings().isEmpty());
    }

}
