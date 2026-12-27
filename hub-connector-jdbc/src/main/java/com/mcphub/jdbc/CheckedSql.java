package com.mcphub.jdbc;

import java.util.Map;
import java.util.Set;

/**
 * 通过护栏检查的语句，后续只执行这里的 SQL，不执行使用者传入的原文。
 *
 * @param sql               从语法树重新生成的 SQL，不含注释
 * @param kind              语句类型
 * @param limit             最终生效的行数限制，只有 SELECT 有值
 * @param limitChange       对行数限制做的改动
 * @param sampleScan        是否看起来是看样例数据的查询（单表、无过滤排序分组聚合等）；表可能是视图，由方言按执行计划确认
 * @param limitInSql        生效的行数限制是否已写在 SQL 里；不在 SQL 里（SHOW 等，或方言不改写的集合运算）时执行要用 setMaxRows 限制
 * @param writeTargetSchema 写语句的目标表所在的库（去掉引号；未写库名时为默认库），读语句为 null
 * @param aliasSources      驱动不能返回原始列名时，从查询中收集的别名与直接来源列
 */
public record CheckedSql(String sql, StatementKind kind, Integer limit, LimitChange limitChange, boolean sampleScan,
                         boolean limitInSql, String writeTargetSchema, Map<String, Set<String>> aliasSources) {

    public CheckedSql(String sql, StatementKind kind, Integer limit, LimitChange limitChange, boolean sampleScan,
                      boolean limitInSql, String writeTargetSchema) {
        this(sql, kind, limit, limitChange, sampleScan, limitInSql, writeTargetSchema, Map.of());
    }

    /**
     * 创建读语句的检查结果，没有写入目标。
     *
     * @param sql         从语法树重新生成的 SQL
     * @param kind        语句类型
     * @param limit       最终生效的行数限制
     * @param limitChange 对行数限制做的改动
     * @param sampleScan  是否看样例数据的查询
     * @param limitInSql  行数限制是否已写在 SQL 里
     */
    public CheckedSql(String sql, StatementKind kind, Integer limit, LimitChange limitChange, boolean sampleScan,
                      boolean limitInSql) {
        this(sql, kind, limit, limitChange, sampleScan, limitInSql, null);
    }
}
