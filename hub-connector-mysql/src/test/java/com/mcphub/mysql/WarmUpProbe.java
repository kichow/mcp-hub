package com.mcphub.mysql;

import com.mcphub.core.DataPermission;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.jdbc.SchemaScope;
import com.mcphub.jdbc.SqlAccess;
import com.mcphub.jdbc.SqlGuard;
import java.util.List;
import java.util.Set;

/**
 * 在新开的 JVM 里测第一次护栏检查的耗时，参数 auto 时先像启动那样由自动配置创建连接器（会预热），cold 时不预热。
 * 输出微秒数，供 {@link MySqlConnectorTest} 比较。
 */
public final class WarmUpProbe {

    private WarmUpProbe() {
    }

    public static void main(String[] args) {
        // 启动时的自动配置
        if (args.length > 0 && "auto".equals(args[0])) {
            new MySqlAutoConfiguration().mySqlConnector();
        }
        GuardPolicy policy = new GuardPolicy(200, 1000, 10, PrecheckMode.OFF, 100000L, 1000, 2000, 256 * 1024, true,
                List.of());
        SqlAccess read = new SqlAccess(DataPermission.readOnly(), false);
        long start = System.nanoTime();
        new SqlGuard(new MySqlDialect()).check("SELECT id, phone FROM users WHERE id = 1 ORDER BY id",
                new SchemaScope("app", Set.of()), policy, read);
        System.out.println((System.nanoTime() - start) / 1000);
    }
}
