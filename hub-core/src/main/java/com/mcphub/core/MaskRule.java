package com.mcphub.core;

/**
 * 脱敏规则：列名整名匹配正则时应用对应策略。
 *
 * @param columnPattern 列名正则，忽略大小写，整名匹配
 * @param strategy      脱敏策略
 */
public record MaskRule(String columnPattern, MaskStrategy strategy) {
}
