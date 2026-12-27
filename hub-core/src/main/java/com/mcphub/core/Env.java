package com.mcphub.core;

/**
 * 数据源所属环境。
 */
public enum Env {
    DEV,
    TEST,
    PRE,
    PROD;

    /**
     * 返回环境的小写编码，用于接口和存储。
     *
     * @return 小写环境编码，如 prod
     */
    public String code() {
        // 枚举名转小写即为对外编码
        return name().toLowerCase();
    }

    /**
     * 按编码解析环境，忽略大小写。
     *
     * @param code 环境编码
     * @return 对应的环境
     */
    public static Env of(String code) {
        // 空编码无法解析，按非法参数处理
        if (code == null) {
            throw new IllegalArgumentException("环境编码不能为空");
        }
        // 逐个比较编码，忽略大小写
        for (Env e : values()) {
            if (e.code().equalsIgnoreCase(code.trim())) {
                return e;
            }
        }
        // 没有匹配项说明编码非法
        throw new IllegalArgumentException("未知环境: " + code);
    }
}
