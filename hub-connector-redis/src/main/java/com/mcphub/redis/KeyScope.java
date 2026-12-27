package com.mcphub.redis;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * 一次调用能访问的 key 范围：key 要同时落在数据源允许的前缀和调用方可查的前缀里，哪一层为空就表示那一层不限。
 * 前缀与 key 参数按同一规则解码（\xNN 还原成字节），按原始字节比较，区分大小写。
 *
 * @param datasource 数据源允许访问的 key 前缀
 * @param caller     调用方可查的 key 前缀
 */
record KeyScope(List<byte[]> datasource, List<byte[]> caller) {

    /** 不限范围。 */
    static final KeyScope ALL = new KeyScope(List.of(), List.of());

    /**
     * 按两层前缀的文本创建范围。
     *
     * @param datasource 数据源允许访问的 key 前缀
     * @param caller     调用方可查的 key 前缀
     * @return 范围
     */
    static KeyScope of(Collection<String> datasource, Collection<String> caller) {
        return new KeyScope(decode(datasource), decode(caller));
    }

    private static List<byte[]> decode(Collection<String> prefixes) {
        return prefixes == null ? List.of() : prefixes.stream().map(RedisBytes::decodeKey).toList();
    }

    /**
     * 是否有限制。
     *
     * @return 任一层设了前缀时为 true
     */
    boolean restricted() {
        return !datasource.isEmpty() || !caller.isEmpty();
    }

    /**
     * key 是否在范围内。
     *
     * @param key key 的原始字节
     * @return 在范围内时为 true
     */
    boolean allows(byte[] key) {
        return matches(datasource, key) && matches(caller, key);
    }

    // 不限，或者以其中某个前缀开头
    private static boolean matches(List<byte[]> prefixes, byte[] key) {
        if (prefixes.isEmpty()) {
            return true;
        }
        for (byte[] p : prefixes) {
            if (startsWith(key, p)) {
                return true;
            }
        }
        return false;
    }

    static boolean startsWith(byte[] key, byte[] prefix) {
        return key.length >= prefix.length && Arrays.equals(key, 0, prefix.length, prefix, 0, prefix.length);
    }
}
