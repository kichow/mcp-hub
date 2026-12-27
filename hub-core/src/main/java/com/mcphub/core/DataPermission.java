package com.mcphub.core;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 调用方在某个数据源上的有效数据权限。
 *
 * @param statements         允许的语句，大写关键字：读类 SELECT、SHOW、DESCRIBE、EXPLAIN，写类 INSERT、UPDATE、DELETE
 * @param readSchemas        SQL 的可查库，或 Redis key、Nacos dataId、Kafka/RocketMQ topic、XXL-JOB appName 的前缀。
 *                           前缀区分大小写，空集合表示不额外限制数据源允许的范围
 * @param writeSchemas       可改的库；为空时不能改任何库
 * @param allowUnconditional 是否允许不带 WHERE（或 WHERE 恒成立）的 UPDATE、DELETE
 * @param readSystemSchemas  是否可查系统库（MySQL 的 mysql、performance_schema、sys），数据源也开启了「允许查询系统库」才生效；
 *                           系统库不受可查的库限制，也始终不能改
 */
public record DataPermission(Set<String> statements, Set<String> readSchemas, Set<String> writeSchemas,
                             boolean allowUnconditional, boolean readSystemSchemas) {

    /** 读类语句关键字。 */
    public static final Set<String> READ_STATEMENTS = Set.of("SELECT", "SHOW", "DESCRIBE", "EXPLAIN");

    /** 写类语句关键字。 */
    public static final Set<String> WRITE_STATEMENTS = Set.of("INSERT", "UPDATE", "DELETE");

    /**
     * 创建权限，缺省的集合按空集合处理，语句关键字统一去空白、转大写。
     */
    public DataPermission {
        Set<String> upper = new LinkedHashSet<>();
        // 关键字去掉两端空白后转大写，空项忽略
        if (statements != null) {
            statements.stream().filter(s -> s != null && !s.isBlank())
                    .forEach(s -> upper.add(s.trim().toUpperCase(Locale.ROOT)));
        }
        statements = Set.copyOf(upper);
        readSchemas = readSchemas == null ? Set.of() : Set.copyOf(readSchemas);
        writeSchemas = writeSchemas == null ? Set.of() : Set.copyOf(writeSchemas);
    }

    /**
     * 创建不可查系统库的权限。
     *
     * @param statements         允许的语句
     * @param readSchemas        可查的库，为空表示数据源允许的全部库
     * @param writeSchemas       可改的库
     * @param allowUnconditional 是否允许不带 WHERE 的 UPDATE、DELETE
     */
    public DataPermission(Set<String> statements, Set<String> readSchemas, Set<String> writeSchemas,
                          boolean allowUnconditional) {
        this(statements, readSchemas, writeSchemas, allowUnconditional, false);
    }

    /**
     * 仅授予数据源访问权限，不额外限定名字前缀。
     * 语句集合为空，所以用在 SQL 数据源上时不放行任何语句。
     *
     * @return 只授权的权限
     */
    public static DataPermission grantedOnly() {
        return new DataPermission(Set.of(), Set.of(), Set.of(), false);
    }

    /**
     * 只读、不限库：允许 SELECT、SHOW、DESCRIBE、EXPLAIN，可查的库不额外限制（只看数据源允许的库），
     * 不能改任何库，不允许不带 WHERE 的写操作。只供测试构造只读调用方使用，生产代码一律用按人计算的有效权限。
     *
     * @return 只读权限
     */
    public static DataPermission readOnly() {
        return new DataPermission(READ_STATEMENTS, Set.of(), Set.of(), false);
    }

    /**
     * 判断是否允许某种语句。
     *
     * @param keyword 语句关键字，忽略大小写
     * @return 允许时为 true
     */
    public boolean allows(String keyword) {
        return keyword != null && statements.contains(keyword.trim().toUpperCase(Locale.ROOT));
    }
}
