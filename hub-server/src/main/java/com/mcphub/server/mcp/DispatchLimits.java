package com.mcphub.server.mcp;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * 工具参数的长度上限，绑定 hub.guard.*（与 GuardDefaults 同一前缀，各取各的键）。
 *
 * @param maxSqlChars sql 参数的最大字符数，0 表示不限
 */
@ConfigurationProperties("hub.guard")
@Validated
public record DispatchLimits(@DefaultValue("" + DispatchLimits.DEFAULT_MAX_SQL_CHARS) int maxSqlChars) {

    /** sql 参数默认上限：256 K 字符。 */
    public static final int DEFAULT_MAX_SQL_CHARS = 262_144;

    /** 其他字符串参数（含数组元素）的上限：键名、匹配模式、SQL 绑定参数都远用不到这么长。 */
    public static final int MAX_ARG_CHARS = 65_536;

    /**
     * 默认上限。
     *
     * @return 默认值
     */
    public static DispatchLimits defaults() {
        return new DispatchLimits(DEFAULT_MAX_SQL_CHARS);
    }
}
