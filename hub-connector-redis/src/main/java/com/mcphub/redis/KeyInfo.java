package com.mcphub.redis;

/**
 * 一个 key 的概况。
 *
 * @param key        key 名
 * @param exists     是否存在
 * @param type       类型，不存在时为 null
 * @param ttlMillis  剩余毫秒数，-1 表示永不过期，不存在时为 null
 * @param memoryBytes 占用内存字节数，取不到时为 null
 * @param size       元素个数，字符串为字节长度，未知类型为 null
 * @param preview    内容预览，已按单字段长度截断
 */
public record KeyInfo(String key, boolean exists, String type, Long ttlMillis, Long memoryBytes, Long size,
                      Object preview) {
}
