package com.mcphub.redis;

/**
 * 命令执行前需要做的大小检查，防止一次取回过大的集合。
 */
public enum SizeCheck {
    // 不需要检查
    NONE,
    // 哈希全量读取，按 HLEN 判断
    HASH,
    // 集合全量读取，按 SCARD 判断
    SET,
    // 列表按下标范围读取，按范围和 LLEN 计算实际个数
    LIST_RANGE,
    // 有序集合按下标范围读取，按范围和 ZCARD 计算实际个数
    ZSET_RANGE,
    // 有序集合按分值或字典序读取，有 LIMIT 看 count，否则看 ZCARD
    ZSET_BY_SCORE,
    // 流按范围读取，有 COUNT 看 count，否则看 XLEN
    STREAM_RANGE,
    // 多 key 或多字段读取，按参数个数判断
    KEY_COUNT,
    // SCAN 类命令，COUNT 超过上限时改写为上限
    SCAN_COUNT,
    // XINFO GROUPS 返回流的全部消费组，按 XINFO STREAM 里的 groups 判断
    STREAM_GROUPS,
    // XINFO CONSUMERS 返回消费组的全部消费者，按 XINFO GROUPS 里该组的 consumers 判断
    GROUP_CONSUMERS
}
