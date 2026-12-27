package com.mcphub.jdbc;

/**
 * 护栏对查询行数限制做的改动，用于在返回里提示使用者。
 */
public enum LimitChange {
    // 原样保留
    NONE,
    // 原语句没有 LIMIT，补上了默认行数
    ADDED,
    // 原语句的 LIMIT 超过上限，压到了上限
    CAPPED
}
