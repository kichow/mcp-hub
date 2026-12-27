package com.mcphub.jdbc;

import com.mcphub.core.DataPermission;
import java.util.Objects;

/**
 * 一次 SQL 调用的访问方式：调用方的数据权限，以及来自哪个工具。
 *
 * @param permission 调用方在数据源上的有效权限
 * @param writeTool  来自写工具 sql_execute 时为 true，来自 sql_query 等只读工具时为 false
 */
public record SqlAccess(DataPermission permission, boolean writeTool) {

    /**
     * 创建访问方式，权限不能为空。
     */
    public SqlAccess {
        Objects.requireNonNull(permission, "permission");
    }
}
