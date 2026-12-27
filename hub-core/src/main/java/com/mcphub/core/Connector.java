package com.mcphub.core;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * 数据源连接器：描述一类数据源（如 MySQL、Redis）并负责打开连接。
 */
public interface Connector {

    /**
     * 连接器类型标识，小写字母开头，仅含小写字母、数字和连字符。
     *
     * @return 类型标识
     */
    String type();

    /**
     * 管理端展示的连接器名称。
     *
     * @return 展示名称
     */
    String displayName();

    /**
     * 该连接器对应的工具分组，工具通过它匹配数据源。
     *
     * @return 工具分组，如 sql、redis
     */
    String toolGroup();

    /**
     * 配置表单的字段描述。
     *
     * @return 字段列表，key 不重复
     */
    List<FieldSpec> configFields();

    /**
     * 连接器级提示，管理端在数据源表单的连接配置上方显示，list_datasources 也一并返回。
     *
     * @return 提示文字，没有时为 null
     */
    default String notice() {
        return null;
    }

    /**
     * 对该连接器生效的护栏覆盖项，键名与 {@link GuardOverrides} 的字段名一致；管理端只显示这些项。
     * 默认是 SQL 数据源用到的全部覆盖项。
     *
     * @return 生效的覆盖项键名，按管理端显示顺序
     */
    default Set<String> guardOverrideKeys() {
        return ALL_GUARD_OVERRIDE_KEYS;
    }

    /** 全部护栏覆盖项的键名，按管理端显示顺序。 */
    Set<String> ALL_GUARD_OVERRIDE_KEYS = Collections.unmodifiableSequencedSet(new LinkedHashSet<>(List.of(
            "defaultRows", "maxRows", "timeoutSeconds", "precheck", "fullScanThreshold", "maxAffectedRows", "masking",
            "extraMaskRules")));

    /** 监控和调度查询只允许配置行数、超时和追加脱敏规则，不提供脱敏开关。 */
    Set<String> MONITORING_GUARD_OVERRIDE_KEYS = Collections.unmodifiableSequencedSet(new LinkedHashSet<>(List.of(
            "defaultRows", "maxRows", "timeoutSeconds", "extraMaskRules")));

    /**
     * 保存前校验字段之间的组合是否合理（单个字段的格式由管理端按 {@link FieldSpec} 校验）。默认不校验。
     *
     * @param config 整理后的非密文配置
     * @throws IllegalArgumentException 配置不合理，消息直接提示给管理员
     */
    default void validateConfig(java.util.Map<String, String> config) {
    }

    /**
     * 校验普通配置和最终生效的密文组合。此时编辑请求里留空的密文已按连接地址规则合并。
     * 错误提示会直接展示给管理员，不能包含密文内容。
     */
    default void validateSecrets(java.util.Map<String, String> config, java.util.Map<String, String> secrets) {
    }

    /**
     * 是否支持写操作（sql_execute）。不支持时，权限配置不能给它的数据源允许写类语句。默认不支持。
     *
     * @return 支持时为 true
     */
    default boolean supportsWrite() {
        return false;
    }

    /** SQL 连接器的库名在授权、候选列表和查询时是否区分大小写。 */
    default boolean schemaCaseSensitive() {
        return false;
    }

    /**
     * 按数据源配置算出它允许访问的库，与打开连接后护栏使用的库范围一致。默认不限。
     *
     * @param config 数据源的非密文配置
     * @return 允许访问的库，为空表示不限
     */
    default Set<String> allowedSchemas(java.util.Map<String, String> config) {
        return Set.of();
    }

    /**
     * 数据源的系统库名单（小写），用于校验权限配置。默认没有。
     *
     * @return 系统库名单，为空表示连接器没有系统库的概念
     */
    default Set<String> systemSchemas() {
        return Set.of();
    }

    /**
     * 按数据源配置判断是否开启了「允许查询系统库」，与打开连接后护栏的判断一致。默认不开启。
     *
     * @param config 数据源的非密文配置
     * @return 开启时为 true
     */
    default boolean systemSchemasReadable(java.util.Map<String, String> config) {
        return false;
    }

    /**
     * 按人限定访问范围时，前缀作用于 Redis key、Nacos dataId、Kafka/RocketMQ topic 或 XXL-JOB appName。
     * 按人设的前缀存在权限的「可查的库」里。默认不支持，为 null。
     *
     * @return 前缀作用的对象，不支持时为 null
     */
    default String prefixTarget() {
        return null;
    }

    /**
     * 按数据源配置算出它允许访问的名字前缀，与打开连接后护栏使用的范围一致；按人设的前缀必须落在其中。默认不限。
     *
     * @param config 数据源的非密文配置
     * @return 允许访问的 key 前缀，原样区分大小写；为空表示不限
     */
    default Set<String> allowedKeyPrefixes(java.util.Map<String, String> config) {
        return Set.of();
    }

    /** 管理端可以预先校验的前缀格式。不能用通用规则描述的连接器仍可直接实现 invalidPrefixReason。 */
    default PrefixRule prefixRule() {
        return null;
    }

    /**
     * 按人设的名字前缀写法是否合法，不合法时给出原因。
     *
     * @param prefix 去掉两端空白的前缀
     * @return 不合法的原因，合法时为 null
     */
    default String invalidPrefixReason(String prefix) {
        PrefixRule rule = prefixRule();
        return rule == null || rule.accepts(prefix) ? null : rule.message();
    }

    /**
     * 一个 key 前缀是否落在另一个前缀里（以它开头），按连接器比较 key 的方式判断。默认按文本比较。
     *
     * @param prefix 要判断的前缀
     * @param outer  外层前缀
     * @return prefix 以 outer 开头时为 true
     */
    default boolean keyPrefixWithin(String prefix, String outer) {
        return prefix.startsWith(outer);
    }

    /** 只在一次范围计算内复用。二进制前缀可在这里复用已解码的字节，不能跨请求缓存。 */
    default BiPredicate<String, String> keyPrefixMatcher() {
        return this::keyPrefixWithin;
    }

    /**
     * 按数据源定义和护栏策略打开连接句柄。
     *
     * @param def    数据源定义
     * @param policy 解析后的护栏策略
     * @return 连接句柄
     */
    ConnectorHandle open(DatasourceDef def, GuardPolicy policy);
}
