package com.mcphub.core;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * 已打开的数据源连接句柄，由运行时缓存并在空闲或配置变更后关闭。
 */
public interface ConnectorHandle extends AutoCloseable {

    /**
     * 探测数据源是否可达，不可达时抛出异常。
     */
    void ping();

    /**
     * 检查连接所用账号的权限，账号能写数据时返回给管理员看的警告。测试连接时在 {@link #ping()} 成功后调用。
     * 检查本身失败时不抛异常，返回空列表。默认不检查。
     *
     * @return 警告文案，没有时为空列表
     */
    default List<String> privilegeWarnings() {
        return List.of();
    }

    /**
     * 用只读连接列出数据源上的库名，排除系统库；数据源设置了允许访问的库时只返回其中的库。供管理员配置权限时选库。
     *
     * @return 库名，按名称排序
     * @throws UnsupportedOperationException 这类数据源不支持列出库
     */
    default List<String> schemas() {
        throw new UnsupportedOperationException("该数据源不支持读取库列表");
    }

    /**
     * 关闭句柄，可重复调用，不抛受检异常。
     */
    @Override
    void close();

    /**
     * 连接池一旦在关闭时被中断，可能已标记关闭却仍有线程存活，再调用 close 也不能补救。
     * 在独立虚拟线程完成关闭，调用方同步等待并保留关闭前或等待期间收到的中断。
     *
     * @param shutdown 连接池关闭操作
     */
    static void closePool(Runnable shutdown) {
        try {
            CompletableFuture.runAsync(shutdown, Thread::startVirtualThread).join();
        } catch (CompletionException e) {
            switch (e.getCause()) {
                case RuntimeException failure -> throw failure;
                case Error error -> throw error;
                default -> throw e;
            }
        }
    }
}
