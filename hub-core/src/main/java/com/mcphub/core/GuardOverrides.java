package com.mcphub.core;

import java.util.List;

/**
 * 单个数据源对护栏默认值的覆盖项，字段为 null 表示沿用默认值。
 *
 * @param defaultRows      默认返回行数
 * @param maxRows          行数上限
 * @param timeoutSeconds   超时秒数（同时覆盖 SQL 与 Redis 的默认超时）
 * @param precheck         预检方式
 * @param fullScanThreshold 全表扫描阈值（行）
 * @param masking          是否脱敏
 * @param extraMaskRules   追加在默认规则之后的脱敏规则
 * @param maxAffectedRows  一条写语句最多影响的行数
 */
public record GuardOverrides(Integer defaultRows, Integer maxRows, Integer timeoutSeconds, PrecheckMode precheck,
                             Long fullScanThreshold, Boolean masking, List<MaskRule> extraMaskRules,
                             Integer maxAffectedRows) {

    /**
     * 不覆盖最大影响行数时使用。
     *
     * @param defaultRows       默认返回行数
     * @param maxRows           行数上限
     * @param timeoutSeconds    超时秒数
     * @param precheck          预检方式
     * @param fullScanThreshold 全表扫描阈值（行）
     * @param masking           是否脱敏
     * @param extraMaskRules    追加在默认规则之后的脱敏规则
     */
    public GuardOverrides(Integer defaultRows, Integer maxRows, Integer timeoutSeconds, PrecheckMode precheck,
                          Long fullScanThreshold, Boolean masking, List<MaskRule> extraMaskRules) {
        this(defaultRows, maxRows, timeoutSeconds, precheck, fullScanThreshold, masking, extraMaskRules, null);
    }

    /**
     * 返回不覆盖任何项的实例。
     *
     * @return 全部字段为 null 的覆盖项
     */
    public static GuardOverrides none() {
        // 全部沿用默认值
        return new GuardOverrides(null, null, null, null, null, null, null, null);
    }
}
