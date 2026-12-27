package com.mcphub.jdbc;

import com.zaxxer.hikari.HikariDataSource;

/**
 * 测试用：从 jdbc 包外查看句柄的连接池，确认读写各走哪个连接池。
 */
public final class JdbcHandleProbe {

    private JdbcHandleProbe() {
    }

    /**
     * 句柄的可写连接池。
     *
     * @param h 句柄
     * @return 可写连接池；还没创建时为 null
     */
    public static HikariDataSource writePool(JdbcHandle h) {
        return h.writePoolIfCreated();
    }

    /**
     * 句柄的只读连接池。
     *
     * @param h 句柄
     * @return 只读连接池
     */
    public static HikariDataSource readPool(JdbcHandle h) {
        return h.dataSource();
    }
}
