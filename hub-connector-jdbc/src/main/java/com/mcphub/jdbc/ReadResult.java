package com.mcphub.jdbc;

/**
 * 一条读语句的执行结果，带上护栏识别出的语句类型，供审计记录。
 *
 * @param kind   执行的语句类型：SELECT、SHOW、DESCRIBE 或 EXPLAIN
 * @param result 整理后的查询结果
 */
public record ReadResult(StatementKind kind, QueryResult result) {
}
