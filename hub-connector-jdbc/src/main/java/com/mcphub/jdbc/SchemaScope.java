package com.mcphub.jdbc;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 数据源的库范围。
 *
 * @param defaultSchema 连接的默认库，语句里未写库名的表按它计算
 * @param allowed               允许访问的库，为空表示不限（系统库不在名单里算）
 * @param systemSchemasReadable 数据源是否开启了「允许查询系统库」；开启后可查系统库的人才能查，不开启时系统库一律拒绝
 */
public record SchemaScope(String defaultSchema, Set<String> allowed, boolean systemSchemasReadable) {

    /** 数据源配置里「允许查询系统库」的键，值为 true 时开启。 */
    public static final String ALLOW_SYSTEM_SCHEMAS = "allowSystemSchemas";

    /**
     * 创建库范围，未传允许名单时按不限处理。
     */
    public SchemaScope {
        // 名单缺省等同于空集合，即不限
        allowed = allowed == null ? Set.of() : Set.copyOf(allowed);
    }

    /**
     * 创建不允许查询系统库的库范围。
     *
     * @param defaultSchema 连接的默认库
     * @param allowed       允许访问的库，为空表示不限
     */
    public SchemaScope(String defaultSchema, Set<String> allowed) {
        this(defaultSchema, allowed, false);
    }

    /**
     * 从数据源配置解析库范围；连接 URL 里的库名同样取自这里，保证两者一致。
     *
     * @param config 数据源的非敏感配置，读取 defaultSchema、逗号分隔的 allowedSchemas 和 allowSystemSchemas
     * @return 库范围；默认库为空白时 defaultSchema 为 null，名单去空白、去空项，allowSystemSchemas 为 true（忽略大小写）时开启
     */
    public static SchemaScope fromConfig(Map<String, String> config) {
        String def = config.get("defaultSchema");
        // 空白的默认库视为没有配置
        String defaultSchema = def == null || def.isBlank() ? null : def.trim();
        String list = config.get("allowedSchemas");
        Set<String> allowed = new LinkedHashSet<>();
        // 名单按逗号拆开，去掉空白和空项
        if (list != null) {
            Arrays.stream(list.split(",")).map(String::trim).filter(s -> !s.isEmpty()).forEach(allowed::add);
        }
        boolean system = "true".equalsIgnoreCase(String.valueOf(config.get(ALLOW_SYSTEM_SCHEMAS)).trim());
        return new SchemaScope(defaultSchema, allowed, system);
    }
}
