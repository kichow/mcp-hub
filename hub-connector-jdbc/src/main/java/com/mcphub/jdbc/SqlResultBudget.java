package com.mcphub.jdbc;

import static com.mcphub.core.ResultPage.jsonBytes;

import com.mcphub.core.ToolUserException;
import java.util.ArrayList;
import java.util.List;

/** 按 MCP 的 result 对象计量，查询过程中只额外编码当前行和新出现的警告。 */
final class SqlResultBudget {
    private final List<Column> columns;
    private final List<List<Object>> rows = new ArrayList<>();
    private final List<String> warnings;
    private final String byteReason;
    private final int byteReasonCost;
    private long remaining;
    private int keepRows;
    private int keepWarnings;

    SqlResultBudget(int maxBytes, List<Column> columns, List<String> warnings) {
        this.columns = List.copyOf(columns);
        this.warnings = new ArrayList<>(warnings);
        byteReason = byteReason(maxBytes);
        byteReasonCost = reasonCost(byteReason);
        remaining = (long) maxBytes - jsonBytes(new QueryResult(columns, rows, false, null, warnings));
        if (remaining < 0) {
            throw noRoom();
        }
    }

    long remaining() {
        return remaining;
    }

    int size() {
        return rows.size();
    }

    void warn(String warning) {
        remaining -= (long) jsonBytes(warning) + (warnings.isEmpty() ? 0 : 1);
        warnings.add(warning);
    }

    boolean add(List<Object> row, String limitReason) {
        remaining -= (long) jsonBytes(row) + (rows.isEmpty() ? 0 : 1);
        if (remaining < reasonCost(limitReason)) {
            return false;
        }
        rows.add(row);
        // 末行刚好放得下时不必提前截断。真的超限时回到能放下说明的最长前缀，连同对应的警告。
        if (remaining >= byteReasonCost) {
            keepRows = rows.size();
            keepWarnings = warnings.size();
        }
        return true;
    }

    QueryResult finish(String limitReason) {
        return new QueryResult(columns, rows, limitReason != null, limitReason, List.copyOf(warnings));
    }

    QueryResult truncated() {
        if (keepRows == 0) {
            throw noRoom();
        }
        rows.subList(keepRows, rows.size()).clear();
        warnings.subList(keepWarnings, warnings.size()).clear();
        return finish(byteReason);
    }

    static QueryResult withHint(QueryResult empty, String hint, int maxBytes) {
        var result = new QueryResult(empty.columns(), empty.rows(), false, null, List.of(hint));
        if (jsonBytes(result) > maxBytes) {
            throw noRoom();
        }
        return result;
    }

    // 表结构的两个结果集共用上限。尽量保留字段信息，索引至少保留首条及降级查询的警告。
    static TableDescription description(String schema, String table, String comment, QueryResult columns,
                                        QueryResult indexes, int maxBytes) {
        var header = new TableDescription(schema, table, comment, null, null);
        long available = (long) maxBytes - jsonBytes(header) + 2L * jsonBytes(null);
        int indexBytes = jsonBytes(indexes);
        int columnBytes = jsonBytes(columns);
        if ((long) columnBytes + indexBytes > available) {
            String reason = byteReason(maxBytes);
            // 很短的索引列表可能比带截断说明的首条还小。
            int reserved = indexes.rows().size() < 2 ? indexBytes
                    : Math.min(indexBytes, jsonBytes(prefix(indexes, 1, reason)));
            columns = fit(columns, columnBytes, available - reserved, reason);
            indexes = fit(indexes, indexBytes, available - jsonBytes(columns), reason);
        }
        return new TableDescription(schema, table, comment, columns, indexes);
    }

    // 元数据不按单字段截断，删行不会改变警告列表。只对移除的行计量，避免逐行重编码整个结果。
    private static QueryResult fit(QueryResult result, int bytes, long available, String reason) {
        if (bytes <= available) {
            return result;
        }
        long size = (long) bytes + reasonCost(reason) - reasonCost(result.truncatedReason());
        for (int keep = result.rows().size() - 1; keep > 0; keep--) {
            size -= (long) jsonBytes(result.rows().get(keep)) + 1;
            if (size <= available) {
                return prefix(result, keep, reason);
            }
        }
        throw noRoom();
    }

    private static QueryResult prefix(QueryResult result, int keep, String reason) {
        return new QueryResult(result.columns(), List.copyOf(result.rows().subList(0, keep)), true, reason,
                result.warnings());
    }

    // 未截断的空结果已计入 false 和 null，截断后分别替换成 true 和原因字符串。
    private static int reasonCost(String reason) {
        return reason == null ? 0 : jsonBytes(reason) - "null".length() + "true".length() - "false".length();
    }

    private static String byteReason(int maxBytes) {
        String size = maxBytes % 1024 == 0 ? maxBytes / 1024 + "KB" : maxBytes + " 字节";
        return "返回内容超过 " + size + " 上限，已截断";
    }

    private static ToolUserException noRoom() {
        return new ToolUserException("首行或结果元数据超过返回字节上限，请减少字段、缩短内容或调高上限");
    }
}
