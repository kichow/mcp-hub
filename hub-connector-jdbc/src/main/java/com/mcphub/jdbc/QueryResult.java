package com.mcphub.jdbc;

import java.util.List;

/**
 * 一次查询的返回内容。
 *
 * @param columns         列信息
 * @param rows            行数据，值已整理为适合 JSON 返回的形态并按规则脱敏
 * @param truncated       结果是否被截断，即可能还有更多行
 * @param truncatedReason 截断原因，未截断时为 null
 * @param warnings        警告信息
 */
public record QueryResult(List<Column> columns, List<List<Object>> rows, boolean truncated, String truncatedReason,
                          List<String> warnings) {
}
