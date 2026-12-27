package com.mcphub.jdbc;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MaskStrategy;
import com.mcphub.core.Masker;
import com.mcphub.jdbc.ColumnReader.Cell;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 把结果集整理成返回给客户端的形态：值整形、按列名脱敏、限制总量并说明是否被截断。
 * <p>
 * 每列的读取方式和脱敏策略在读第一行前按列算好。长文本只读开头需要的字符，二进制只数长度，大对象读完当前行就释放；
 * 单个字段的长度上限只对 SELECT 生效，SHOW、DESCRIBE、EXPLAIN 和元数据查询的字段只受总量上限约束。
 */
final class ResultShaper {

    private final GuardPolicy policy;
    // 方言决定每列的读取方式；为 null 时一律用 getObject
    private final SqlDialect dialect;
    // 脱敏关闭时为 null
    private final Masker masker;

    /**
     * 按护栏策略创建整理器，每列一律用 getObject 读取。
     *
     * @param policy 护栏策略，决定字段长度、总量上限和脱敏规则
     */
    ResultShaper(GuardPolicy policy) {
        this(policy, null);
    }

    /**
     * 按护栏策略和方言创建整理器。
     *
     * @param policy  护栏策略，决定字段长度、总量上限和脱敏规则
     * @param dialect 方言，决定每列的读取方式；为 null 时一律用 getObject
     */
    ResultShaper(GuardPolicy policy, SqlDialect dialect) {
        this.policy = policy;
        this.dialect = dialect;
        // 只有开启脱敏时才编译规则
        this.masker = policy.masking() ? new Masker(policy.maskRules()) : null;
    }

    /**
     * 整理的结果。
     *
     * @param result       查询结果
     * @param stoppedEarly 是否因超过总量上限提前停止读取，即结果集里可能还有没读的行
     */
    record Shaped(QueryResult result, boolean stoppedEarly) {
    }

    /**
     * 读取结果集并整理。
     *
     * @param rs       结果集，由调用方负责关闭
     * @param checked  护栏检查后的 SQL，用于判断行数限制是否被改写
     * @param warnings 需要一并返回的警告
     * @return 整理后的查询结果
     * @throws SQLException 读取结果集失败
     */
    QueryResult shape(ResultSet rs, CheckedSql checked, List<String> warnings) throws SQLException {
        return read(rs, checked, warnings).result();
    }

    /**
     * 读取结果集并整理，同时说明是否提前停止了读取。
     *
     * @param rs       结果集，由调用方负责关闭
     * @param checked  护栏检查后的 SQL，用于判断行数限制是否被改写
     * @param warnings 需要一并返回的警告
     * @return 整理结果
     * @throws SQLException 读取结果集失败
     */
    Shaped read(ResultSet rs, CheckedSql checked, List<String> warnings) throws SQLException {
        ResultSetMetaData md = rs.getMetaData();
        int count = md.getColumnCount();
        List<Column> columns = new ArrayList<>(count);
        // 每列的读取方式和脱敏策略只算一次，优先匹配原始列名。
        ColumnReader[] readers = new ColumnReader[count];
        int maxChars = checked.kind() == StatementKind.SELECT ? policy.maxValueChars() : Integer.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            String typeName = md.getColumnTypeName(i + 1);
            columns.add(new Column(md.getColumnLabel(i + 1), typeName));
            ColumnRead mode = dialect == null ? ColumnRead.OBJECT : dialect.columnRead(md.getColumnType(i + 1), typeName);
            MaskStrategy mask = masker == null ? null : maskFor(md.getColumnName(i + 1), columns.get(i).name(), checked);
            readers[i] = new ColumnReader(i + 1, mode, dialect, maxChars, mask);
        }
        SqlResultBudget budget = new SqlResultBudget(policy.maxResultBytes(), columns, warnings);
        // 已经提示过截断的列
        boolean[] warned = new boolean[count];
        while (rs.next()) {
            List<Object> row = new ArrayList<>(count);
            // 行的方括号、列间逗号和行间逗号
            long minBytes = 2L + Math.max(0, count - 1) + (budget.size() == 0 ? 0 : 1);
            for (int i = 0; i < count; i++) {
                long available = budget.remaining() - minBytes;
                if (available < 1) {
                    return new Shaped(budget.truncated(), true);
                }
                Cell cell = readers[i].read(rs, available);
                if (cell == Cell.TOO_LARGE) {
                    return new Shaped(budget.truncated(), true);
                }
                // 字段被截断时提示，同一列只提示一次
                if (cell.cut() && !warned[i]) {
                    warned[i] = true;
                    budget.warn("列 " + columns.get(i).name() + " 的值超过 " + maxChars
                            + " 字符，已截断；需要完整内容时请用 SUBSTRING 等函数分段查询");
                }
                // 先用无需编码的下界限制超宽行占用，整行读完后按 Jackson 实际输出计量。
                minBytes += cell.value() instanceof String s ? s.length() + 2L : 1;
                row.add(cell.value());
            }
            if (minBytes > budget.remaining() || !budget.add(row, limitReason(checked, budget.size() + 1))) {
                return new Shaped(budget.truncated(), true);
            }
        }
        return new Shaped(budget.finish(limitReason(checked, budget.size())), false);
    }

    // 有些驱动的 getColumnName 也只返回别名。来源规则和别名规则冲突时整列遮盖。
    private MaskStrategy maskFor(String name, String label, CheckedSql checked) {
        MaskStrategy result = masker.strategyFor(name);
        if (label == null || checked.aliasSources().isEmpty()) {
            return result;
        }
        for (String source : checked.aliasSources().getOrDefault(label, Set.of())) {
            MaskStrategy strategy = masker.strategyFor(source);
            if (strategy != null && result != null && result != strategy) {
                return MaskStrategy.FULL;
            }
            if (strategy != null) {
                result = strategy;
            }
        }
        return result;
    }

    // 行数正好顶到限制时，说明可能还有更多行；没有顶到则返回 null
    private String limitReason(CheckedSql checked, int rowCount) {
        // 语句没有行数限制（SHOW、EXPLAIN 等）时，用护栏的行数上限兜底
        if (checked.limit() == null) {
            return rowCount >= policy.maxRows() ? "结果达到 " + policy.maxRows() + " 行上限，可能还有更多" : null;
        }
        // 没有顶到限制，说明已取完
        if (rowCount < checked.limit()) {
            return null;
        }
        return switch (checked.limitChange()) {
            // 未写 LIMIT，由护栏补上了默认行数
            case ADDED -> "未写 LIMIT，已自动限制为 " + checked.limit() + " 行，可能还有更多";
            // 写了过大的 LIMIT，被压到上限
            case CAPPED -> "LIMIT 超过上限，已压到 " + checked.limit() + " 行";
            // 使用者自己写的 LIMIT，返回的就是想要的行数
            case NONE -> null;
        };
    }
}
