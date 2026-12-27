package com.mcphub.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 构造工具入参 JSON Schema 的小工具。
 */
public final class Schemas {

    private Schemas() {
    }

    /**
     * 构造 object 类型的 Schema。
     *
     * @param props    属性名到属性 Schema 的映射
     * @param required 必填属性名
     * @return Schema
     */
    public static Map<String, Object> object(Map<String, Object> props, String... required) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "object");
        m.put("properties", props);
        // 没有必填项时不输出 required，避免空数组不合规
        if (required.length > 0) {
            m.put("required", List.of(required));
        }
        return m;
    }

    /**
     * 字符串类型的属性。
     *
     * @param desc 属性说明
     * @return Schema
     */
    public static Map<String, Object> str(String desc) {
        return Map.of("type", "string", "description", desc);
    }

    /**
     * 整数类型的属性。
     *
     * @param desc 属性说明
     * @return Schema
     */
    public static Map<String, Object> integer(String desc) {
        return Map.of("type", "integer", "description", desc);
    }

    /**
     * 元素为字符串或数字的数组属性。
     *
     * @param desc 属性说明
     * @return Schema
     */
    public static Map<String, Object> strOrNumArray(String desc) {
        return Map.of("type", "array", "description", desc,
                "items", Map.of("type", List.of("string", "number")));
    }

    /**
     * 元素类型不限的数组属性。
     *
     * @param desc 属性说明
     * @return Schema
     */
    public static Map<String, Object> anyArray(String desc) {
        return Map.of("type", "array", "description", desc);
    }
}
