package com.mcphub.core;

import java.util.Set;
import java.util.stream.Collectors;

/** 数据库授权、库名发现和 SQL 护栏使用同一套放行规则。 */
public final class SchemaNames {
    private SchemaNames() {}

    public static String key(String name, boolean caseSensitive) {
        return caseSensitive ? name : asciiLower(name);
    }

    public static Set<String> keys(Set<String> names, boolean caseSensitive) {
        return caseSensitive ? names : names.stream().map(SchemaNames::asciiLower).collect(Collectors.toSet());
    }

    /** 只折叠 ASCII 大写字母。Unicode 小写转换还会把开尔文符号 K 等字符并入 ASCII 名字。 */
    public static String asciiLower(String name) {
        char[] chars = null;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c >= 'A' && c <= 'Z') {
                if (chars == null) {
                    chars = name.toCharArray();
                }
                chars[i] = (char) (c + ('a' - 'A'));
            }
        }
        return chars == null ? name : new String(chars);
    }
}
