package com.mcphub.core;

/**
 * 被护栏规则拒绝执行，消息原样返回给客户端。
 */
public class GuardRejectedException extends RuntimeException {

    private final String rule;

    /**
     * 创建护栏拒绝异常。
     *
     * @param rule    触发的规则标识
     * @param message 返回给客户端的说明
     */
    public GuardRejectedException(String rule, String message) {
        super(message);
        // 记录触发的规则，供审计使用
        this.rule = rule;
    }

    /**
     * 触发拒绝的规则标识。
     *
     * @return 规则标识
     */
    public String rule() {
        return rule;
    }
}
