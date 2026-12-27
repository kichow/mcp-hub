package com.mcphub.core;

/**
 * SQL 执行前预检（全表扫描等）的处理方式。
 */
public enum PrecheckMode {
    OFF,
    WARN,
    REJECT
}
