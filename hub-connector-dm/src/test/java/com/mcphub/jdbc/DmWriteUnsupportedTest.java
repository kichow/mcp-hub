package com.mcphub.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.mcphub.core.DataPermission;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolUserException;
import com.mcphub.dm.DmDialect;
import com.zaxxer.hikari.HikariDataSource;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * 达梦保持只读：写工具在护栏和取连接之前就被拒绝。放在 jdbc 包里，才能不连库直接构造句柄。
 */
class DmWriteUnsupportedTest {

    // 有全部写权限的调用方
    private static final SqlAccess WRITE = new SqlAccess(new DataPermission(Set.of("SELECT", "INSERT", "UPDATE",
            "DELETE"), Set.of(), Set.of("APP"), true), true);

    @Test
    void dmDoesNotSupportWrite() {
        assertFalse(new DmDialect().supportsWrite());
        AtomicInteger created = new AtomicInteger();
        GuardPolicy policy = new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, 2000, 256 * 1024, true,
                List.of());
        try (HikariDataSource read = new HikariDataSource()) {
            JdbcHandle h = new JdbcHandle(read, () -> {
                created.incrementAndGet();
                return new HikariDataSource();
            }, new DmDialect(), policy, new SchemaScope("APP", Set.of()));
            // 写语句、读语句都给出同一个提示，不会先按语句类型拒绝
            for (String sql : List.of("UPDATE T SET A = 1 WHERE ID = 1", "SELECT 1 FROM DUAL")) {
                var e = assertThrows(ToolUserException.class, () -> h.execute(sql, List.of(), WRITE));
                assertEquals("该数据源不支持写操作", e.getMessage());
            }
            // 没有创建可写连接池
            assertEquals(0, created.get());
        }
    }
}
