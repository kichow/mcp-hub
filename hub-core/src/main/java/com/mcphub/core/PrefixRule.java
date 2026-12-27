package com.mcphub.core;

import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * 连接器和管理端共用的授权前缀规则。正则由连接器定义，使用 Java 与 JavaScript 都支持的语法。
 * allowed 匹配整段，excluded 忽略大小写查找片段，reservedNames 按原文比较。
 */
public record PrefixRule(Pattern allowed, Pattern excluded, Set<String> reservedNames, String message) {
    public PrefixRule {
        reservedNames = Collections.unmodifiableSet(new TreeSet<>(reservedNames));
    }

    public boolean accepts(String prefix) {
        return prefix != null && allowed.matcher(prefix).matches()
                && (excluded == null || !excluded.matcher(prefix).find()) && !reservedNames.contains(prefix);
    }
}
