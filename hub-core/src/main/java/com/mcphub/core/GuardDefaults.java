package com.mcphub.core;

import java.util.List;

/**
 * 平台级护栏默认值，绑定到 hub.guard.*。
 *
 * @param defaultRows         默认返回行数
 * @param maxRows             行数上限
 * @param sqlTimeoutSeconds   SQL 超时秒数
 * @param redisTimeoutSeconds Redis 超时秒数
 * @param fullScanThreshold   全表扫描阈值（行）
 * @param maxElements         Redis 一次取全量的元素上限
 * @param maxValueChars       单字段最长字符数
 * @param maxResultBytes      单次返回总量（UTF-8 字节估算）
 * @param maskRules           默认脱敏规则
 * @param redisMaxReadBytes   Redis 一条命令预计从服务端读入的字节上限，0 表示不限；未配置（null）时取默认 8 MB
 * @param maxAffectedRows     一条写语句最多影响的行数；未配置（null）时取默认 1000
 */
public record GuardDefaults(int defaultRows, int maxRows, int sqlTimeoutSeconds, int redisTimeoutSeconds,
                            long fullScanThreshold, int maxElements, int maxValueChars, int maxResultBytes,
                            List<MaskRule> maskRules, Long redisMaxReadBytes, Integer maxAffectedRows) {

    /**
     * 配置缺少 redis-max-read-bytes 时取默认值，不能变成不限；缺少 max-affected-rows 时同样取默认值。
     */
    public GuardDefaults {
        if (redisMaxReadBytes == null) {
            redisMaxReadBytes = GuardPolicy.DEFAULT_REDIS_MAX_READ_BYTES;
        }
        if (maxAffectedRows == null) {
            maxAffectedRows = GuardPolicy.DEFAULT_MAX_AFFECTED_ROWS;
        }
    }
}
