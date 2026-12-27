package com.mcphub.jdbc;

/**
 * 执行计划里超过阈值的全表扫描。
 *
 * @param table         表名
 * @param estimatedRows 执行计划预估扫描行数
 */
public record FullScan(String table, long estimatedRows) {
}
