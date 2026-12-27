package com.mcphub.jdbc;

import java.util.List;

/**
 * 一条写语句的执行结果。
 *
 * @param kind         执行的语句类型：INSERT、UPDATE 或 DELETE
 * @param affectedRows 影响的行数
 * @param warnings     随结果返回的提示，如警告模式下的执行计划预检提示
 */
public record WriteResult(StatementKind kind, long affectedRows, List<String> warnings) {

    /**
     * 创建执行结果，提示列表做不可变拷贝。
     */
    public WriteResult {
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }
}
