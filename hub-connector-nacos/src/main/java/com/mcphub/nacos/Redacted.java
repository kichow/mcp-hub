package com.mcphub.nacos;

/**
 * 脱敏结果。
 *
 * @param content 脱敏后的配置内容
 * @param count   替换了几处
 */
public record Redacted(String content, int count) {
}
