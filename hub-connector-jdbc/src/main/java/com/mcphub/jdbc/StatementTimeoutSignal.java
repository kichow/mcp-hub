package com.mcphub.jdbc;

/**
 * 方言在 {@link SqlDialect#translate} 里返回它，表示数据库按超时设置中断了语句；句柄把它换成与驱动计时超时相同、
 * 带超时秒数的提示。它只在方言和句柄之间传递，不会抛给调用方。
 */
public final class StatementTimeoutSignal extends RuntimeException {

    /**
     * 创建超时信号，不带消息和堆栈。
     */
    public StatementTimeoutSignal() {
        super(null, null, false, false);
    }
}
