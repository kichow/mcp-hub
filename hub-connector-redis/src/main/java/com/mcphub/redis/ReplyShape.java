package com.mcphub.redis;

/**
 * Redis 命令的回复形态，决定用哪种 Lettuce 输出类型解析。
 */
public enum ReplyShape {
    // 单个字符串，可能为空
    BULK,
    // 整数，可能为空
    INTEGER,
    // 简单字符串，如 TYPE 的结果
    STATUS,
    // 数组，元素可嵌套
    ARRAY
}
