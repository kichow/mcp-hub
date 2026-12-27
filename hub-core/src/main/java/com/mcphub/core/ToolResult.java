package com.mcphub.core;

import java.util.List;

/**
 * 工具执行结果。
 *
 * @param content       返回内容
 * @param rowCount      返回行数，不适用时为 null
 * @param warnings      警告信息
 * @param statementKind 执行的语句类型（大写关键字），只有 SQL 工具有值，记进审计
 * @param affectedRows  写操作的影响行数，只有写工具有值，记进审计
 */
public record ToolResult(Object content, Integer rowCount, List<String> warnings, String statementKind,
                         Long affectedRows) {

    /**
     * 不带语句类型和影响行数的结果，非 SQL 工具用。
     *
     * @param content  返回内容
     * @param rowCount 返回行数，不适用时为 null
     * @param warnings 警告信息
     */
    public ToolResult(Object content, Integer rowCount, List<String> warnings) {
        this(content, rowCount, warnings, null, null);
    }
}
