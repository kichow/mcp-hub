package com.mcphub.core;

import java.util.ArrayList;
import java.util.List;

/**
 * 针对某个数据源解析后的最终护栏策略。
 *
 * @param defaultRows       默认返回行数
 * @param maxRows           行数上限
 * @param timeoutSeconds    超时秒数
 * @param precheck          预检方式
 * @param fullScanThreshold 全表扫描阈值（行）
 * @param maxElements       Redis 一次取全量的元素上限
 * @param maxValueChars     单字段最长字符数
 * @param maxResultBytes    单次返回总量（UTF-8 字节估算）
 * @param masking           是否脱敏
 * @param maskRules         生效的脱敏规则（默认规则在前，追加规则在后）
 * @param redisMaxReadBytes Redis 一条命令预计从服务端读入的字节上限
 * @param maxAffectedRows   一条写语句最多影响的行数，超过时回滚
 */
public record GuardPolicy(int defaultRows, int maxRows, int timeoutSeconds, PrecheckMode precheck,
                          long fullScanThreshold, int maxElements, int maxValueChars, int maxResultBytes,
                          boolean masking, List<MaskRule> maskRules, long redisMaxReadBytes, int maxAffectedRows) {

    /** Redis 读取上限的默认值 8 MB，与 application.yml 的 hub.guard.redis-max-read-bytes 一致。 */
    public static final long DEFAULT_REDIS_MAX_READ_BYTES = 8L * 1024 * 1024;

    /** 最大影响行数的默认值，与 application.yml 的 hub.guard.max-affected-rows 一致。 */
    public static final int DEFAULT_MAX_AFFECTED_ROWS = 1000;

    /**
     * 不涉及写操作时使用，最大影响行数取默认值。
     *
     * @param defaultRows       默认返回行数
     * @param maxRows           行数上限
     * @param timeoutSeconds    超时秒数
     * @param precheck          预检方式
     * @param fullScanThreshold 全表扫描阈值（行）
     * @param maxElements       Redis 一次取全量的元素上限
     * @param maxValueChars     单字段最长字符数
     * @param maxResultBytes    单次返回总量（UTF-8 字节估算）
     * @param masking           是否脱敏
     * @param maskRules         生效的脱敏规则
     * @param redisMaxReadBytes Redis 一条命令预计从服务端读入的字节上限
     */
    public GuardPolicy(int defaultRows, int maxRows, int timeoutSeconds, PrecheckMode precheck,
                       long fullScanThreshold, int maxElements, int maxValueChars, int maxResultBytes,
                       boolean masking, List<MaskRule> maskRules, long redisMaxReadBytes) {
        this(defaultRows, maxRows, timeoutSeconds, precheck, fullScanThreshold, maxElements, maxValueChars,
                maxResultBytes, masking, maskRules, redisMaxReadBytes, DEFAULT_MAX_AFFECTED_ROWS);
    }

    /**
     * 不涉及 Redis 读取上限和写操作时使用，两个上限都取默认值。
     *
     * @param defaultRows       默认返回行数
     * @param maxRows           行数上限
     * @param timeoutSeconds    超时秒数
     * @param precheck          预检方式
     * @param fullScanThreshold 全表扫描阈值（行）
     * @param maxElements       Redis 一次取全量的元素上限
     * @param maxValueChars     单字段最长字符数
     * @param maxResultBytes    单次返回总量（UTF-8 字节估算）
     * @param masking           是否脱敏
     * @param maskRules         生效的脱敏规则
     */
    public GuardPolicy(int defaultRows, int maxRows, int timeoutSeconds, PrecheckMode precheck,
                       long fullScanThreshold, int maxElements, int maxValueChars, int maxResultBytes,
                       boolean masking, List<MaskRule> maskRules) {
        this(defaultRows, maxRows, timeoutSeconds, precheck, fullScanThreshold, maxElements, maxValueChars,
                maxResultBytes, masking, maskRules, DEFAULT_REDIS_MAX_READ_BYTES);
    }

    /**
     * 用平台默认值、数据源覆盖项和环境解析出最终策略。
     *
     * @param d         平台默认值
     * @param o         数据源覆盖项
     * @param env       数据源环境，决定预检默认值
     * @param toolGroup 工具分组，"sql" 用 SQL 超时，其他用 Redis 超时
     * @return 最终护栏策略
     */
    public static GuardPolicy resolve(GuardDefaults d, GuardOverrides o, Env env, String toolGroup) {
        // 覆盖项缺省时按"全部沿用默认值"处理
        GuardOverrides ov = o == null ? GuardOverrides.none() : o;
        // 行数上限：覆盖项优先
        int maxRows = ov.maxRows() != null ? ov.maxRows() : d.maxRows();
        // 默认行数：覆盖项优先，且不能超过行数上限
        int defaultRows = Math.min(ov.defaultRows() != null ? ov.defaultRows() : d.defaultRows(), maxRows);
        // 超时：覆盖项优先，否则按工具分组取 SQL 或 Redis 默认值
        int timeout = ov.timeoutSeconds() != null ? ov.timeoutSeconds()
                : "sql".equals(toolGroup) ? d.sqlTimeoutSeconds() : d.redisTimeoutSeconds();
        // 预检：覆盖项优先，未覆盖时生产环境拒绝，其他环境关闭
        PrecheckMode precheck = ov.precheck() != null ? ov.precheck()
                : env == Env.PROD ? PrecheckMode.REJECT : PrecheckMode.OFF;
        // 全表扫描阈值：覆盖项优先
        long threshold = ov.fullScanThreshold() != null ? ov.fullScanThreshold() : d.fullScanThreshold();
        // 最大影响行数：覆盖项优先
        int maxAffectedRows = ov.maxAffectedRows() != null ? ov.maxAffectedRows() : d.maxAffectedRows();
        // 脱敏默认开启，覆盖项可关闭
        boolean masking = ov.masking() == null || ov.masking();
        // 脱敏规则：默认规则在前，追加规则在后
        List<MaskRule> rules = new ArrayList<>(d.maskRules());
        if (ov.extraMaskRules() != null) {
            rules.addAll(ov.extraMaskRules());
        }
        return new GuardPolicy(defaultRows, maxRows, timeout, precheck, threshold, d.maxElements(),
                d.maxValueChars(), d.maxResultBytes(), masking, List.copyOf(rules), d.redisMaxReadBytes(),
                maxAffectedRows);
    }
}
