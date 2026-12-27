package com.mcphub.jdbc;

/**
 * 表结构描述。
 *
 * @param schema  表所在的库
 * @param table   表名
 * @param comment 表注释
 * @param columns 字段信息
 * @param indexes 索引信息
 */
public record TableDescription(String schema, String table, String comment, QueryResult columns,
                               QueryResult indexes) {
}
