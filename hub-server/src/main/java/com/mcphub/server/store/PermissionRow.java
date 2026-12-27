package com.mcphub.server.store;

import java.util.Set;

/**
 * 一个主体在一个数据源上的权限行。
 *
 * @param subjectType        主体类型
 * @param subjectId          主体 ID：账号主键或令牌主键
 * @param datasourceId       数据源 ID
 * @param statements         允许的 SQL 语句，大写关键字，其他工具组为空
 * @param readSchemas        可查的库或名字前缀，为空表示数据源允许的全部范围
 * @param writeSchemas       可改的库
 * @param allowUnconditional 是否允许不带 WHERE 的 UPDATE、DELETE
 * @param readSystemSchemas  是否可查系统库，数据源也开启了「允许查询系统库」才生效
 */
public record PermissionRow(SubjectType subjectType, long subjectId, long datasourceId, Set<String> statements,
                            Set<String> readSchemas, Set<String> writeSchemas, boolean allowUnconditional,
                            boolean readSystemSchemas) {

    /**
     * 缺省的集合按空集合处理。
     */
    public PermissionRow {
        statements = statements == null ? Set.of() : Set.copyOf(statements);
        readSchemas = readSchemas == null ? Set.of() : Set.copyOf(readSchemas);
        writeSchemas = writeSchemas == null ? Set.of() : Set.copyOf(writeSchemas);
    }

    /**
     * 创建不可查系统库的权限行。
     */
    public PermissionRow(SubjectType subjectType, long subjectId, long datasourceId, Set<String> statements,
                         Set<String> readSchemas, Set<String> writeSchemas, boolean allowUnconditional) {
        this(subjectType, subjectId, datasourceId, statements, readSchemas, writeSchemas, allowUnconditional, false);
    }
}
