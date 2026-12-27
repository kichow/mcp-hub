package com.mcphub.redis;

/**
 * 执行前估算一条命令会从 Redis 读入多少字节的方式，配合读取上限 hub.guard.redis-max-read-bytes。
 */
public enum ReadSize {
    // 回复很小（整数、状态、元素个数等），不估算
    NONE,
    // GET：句柄只用 GETRANGE 读开头一段，读入量与值的大小无关
    BOUNDED,
    // GETRANGE：按下标范围和 STRLEN 算出字节数
    STRING_RANGE,
    // MGET：各 key 的 STRLEN 之和，非字符串的 key 按 0
    STRINGS,
    // HGET、HMGET：各字段的 HSTRLEN 之和
    HASH_FIELDS,
    // 整个集合读回：按 MEMORY USAGE
    WHOLE,
    // 读回集合的一部分：按 MEMORY USAGE 乘以读回元素占总数的比例
    PART
}
