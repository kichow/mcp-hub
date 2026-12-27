package com.mcphub.core;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 读取工具参数的辅助方法，参数不合法时抛出 {@link ToolUserException}。
 */
public final class Args {

    private Args() {
    }

    /**
     * 读取必填字符串。
     *
     * @param args 参数
     * @param key  参数名
     * @return 非空白字符串
     */
    public static String requireString(Map<String, Object> args, String key) {
        Object v = args.get(key);
        // 缺失或全是空白都按缺少参数处理
        if (v == null || v.toString().isBlank()) {
            throw new ToolUserException("缺少参数 " + key);
        }
        return v.toString();
    }

    /**
     * 读取可选字符串。
     *
     * @param args 参数
     * @param key  参数名
     * @return 非空白时返回字符串，否则为空
     */
    public static Optional<String> optString(Map<String, Object> args, String key) {
        Object v = args.get(key);
        // 缺失或空白视为未提供
        if (v == null || v.toString().isBlank()) {
            return Optional.empty();
        }
        return Optional.of(v.toString());
    }

    /**
     * 读取数组参数并把元素转成字符串。
     *
     * @param args 参数
     * @param key  参数名
     * @return 字符串列表，未提供时为空列表
     */
    public static List<String> stringList(Map<String, Object> args, String key) {
        // 逐个元素转字符串，数字按十进制文本
        return list(args, key).stream().map(String::valueOf).toList();
    }

    /**
     * 读取数组参数。
     *
     * @param args 参数
     * @param key  参数名
     * @return 元素列表，未提供时为空列表
     */
    public static List<Object> list(Map<String, Object> args, String key) {
        Object v = args.get(key);
        // 未提供按空数组处理
        if (v == null) {
            return List.of();
        }
        // 提供了但不是数组属于调用错误
        if (!(v instanceof List<?> l)) {
            throw new ToolUserException("参数 " + key + " 必须是数组");
        }
        return new java.util.ArrayList<>(l);
    }
}
