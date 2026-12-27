package com.mcphub.mysql;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

class MySqlGrantsTest {

    private static List<String> hits(String... lines) {
        return MySqlGrants.writePrivileges(List.of(lines));
    }

    @Test
    void readOnlyGrantsHaveNoHits() {
        assertEquals(List.of(), hits("GRANT USAGE ON *.* TO `ro`@`%`",
                "GRANT SELECT, SHOW VIEW, EXECUTE ON `app`.* TO `ro`@`%`",
                "GRANT SELECT (`id`, `name`) ON `app`.`users` TO `ro`@`%`"));
    }

    @Test
    void allPrivilegesIsReportedAsSuch() {
        assertEquals(List.of("ALL PRIVILEGES", "GRANT OPTION"),
                hits("GRANT ALL PRIVILEGES ON *.* TO `root`@`%` WITH GRANT OPTION"));
        assertEquals(List.of("ALL PRIVILEGES"), hits("GRANT ALL ON `app`.* TO 'u'@'%'"));
    }

    @Test
    void listedWritePrivilegesInFixedOrder() {
        assertEquals(List.of("INSERT", "UPDATE", "DELETE", "CREATE", "DROP", "ALTER", "INDEX"),
                hits("GRANT SELECT, INDEX, ALTER, DROP, CREATE, DELETE, UPDATE, INSERT, RELOAD ON *.* TO `u`@`%`"));
    }

    @Test
    void columnPrivilegesCount() {
        assertEquals(List.of("INSERT", "UPDATE"),
                hits("GRANT SELECT (`a`, `b`), INSERT (`a`), UPDATE (`b`) ON `app`.`t` TO `u`@`%`"));
    }

    @Test
    void grantOptionAloneCounts() {
        assertEquals(List.of("GRANT OPTION"), hits("GRANT USAGE ON *.* TO `u`@`%` WITH GRANT OPTION"));
        assertEquals(List.of("GRANT OPTION"), hits("GRANT SELECT, GRANT OPTION ON `app`.* TO `u`@`%`"));
    }

    @Test
    void similarlyNamedPrivilegesDoNotCount() {
        // 按完整权限名匹配：CREATE TEMPORARY TABLES、CREATE ROLE、DROP ROLE 等不按 CREATE、DROP 计
        assertEquals(List.of(), hits("GRANT SELECT, CREATE TEMPORARY TABLES, LOCK TABLES, CREATE ROLE, DROP ROLE, "
                + "CREATE TABLESPACE, SHOW VIEW, EXECUTE, PROCESS, REPLICATION CLIENT ON *.* TO `u`@`%`"));
    }

    @Test
    void objectAccountAndServerPrivilegesCount() {
        // 能改库对象（视图、触发器、事件、存储过程）、账号、全局状态或读写服务器文件的权限同样告警
        assertEquals(List.of("CREATE VIEW", "TRIGGER", "EVENT", "CREATE ROUTINE", "ALTER ROUTINE", "CREATE USER",
                        "SUPER", "FILE"),
                hits("GRANT FILE, SUPER, CREATE USER ON *.* TO `u`@`%`",
                        "GRANT ALTER ROUTINE, CREATE ROUTINE, EVENT, TRIGGER, CREATE VIEW ON `app`.* TO `u`@`%`"));
        assertEquals(List.of("INSERT", "CREATE VIEW", "GRANT OPTION"),
                hits("GRANT SELECT, CREATE VIEW, INSERT ON `app`.* TO `u`@`%` WITH GRANT OPTION"));
    }

    @Test
    void parenthesesInSchemaNameAreNotColumnLists() {
        // 库名里的括号不能当成列名列表去掉，否则 `performance_schema(1)` 会被误认成 performance_schema 而漏报
        assertEquals(List.of("INSERT"), hits("GRANT INSERT ON `performance_schema(1)`.* TO `u`@`%`"));
    }

    @Test
    void closingParenthesisInsideQuotedColumnName() {
        // 列名 `a)b` 里的右括号在反引号内，不结束列名列表
        assertEquals(List.of("UPDATE"), hits("GRANT SELECT (`id`), UPDATE (`a)b`) ON `app`.`t` TO `u`@`%`"));
        // 列名里像权限列表的内容不算权限
        assertEquals(List.of(), hits("GRANT SELECT (`x), INSERT, (y`) ON `app`.`t` TO `u`@`%`"));
        assertEquals(List.of(), hits("GRANT SELECT (`x``) ON *.* TO `) ON `app`.`t` TO `u`@`%`"));
    }

    @Test
    void schemaOnlyGrantsOnMonitoringSchemasAreIgnored() {
        assertEquals(List.of(), hits("GRANT SELECT, UPDATE, DROP ON `performance_schema`.* TO `u`@`%`",
                "GRANT UPDATE ON `performance_schema`.`setup_instruments` TO `u`@`%`",
                "GRANT INSERT ON 'information_schema'.* TO 'u'@'%'",
                "GRANT DELETE ON PERFORMANCE_SCHEMA.* TO u@'%'"));
    }

    @Test
    void writeOnMysqlOrSysSchemaCounts() {
        // 写 mysql 库能改账号权限，写 sys 库能改其中的视图和存储过程，都算写权限
        assertEquals(List.of("UPDATE"), hits("GRANT UPDATE ON `mysql`.* TO `u`@`%`"));
        assertEquals(List.of("CREATE"), hits("GRANT CREATE ON `sys`.* TO `u`@`%`"));
    }

    @Test
    void wildcardSchemaPatternsCount() {
        // `perf\_%` 这种通配写法可能匹配到业务库，不按系统库排除
        assertEquals(List.of("INSERT"), hits("GRANT INSERT ON `performance\\_schema%`.* TO `u`@`%`"));
        assertEquals(List.of("DELETE"), hits("GRANT DELETE ON `app\\_%`.* TO `u`@`%`"));
    }

    @Test
    void roleAndProxyLinesAreIgnored() {
        assertEquals(List.of(), hits("GRANT `app_reader`@`%` TO `u`@`%`",
                "GRANT PROXY ON ``@`` TO `u`@`%`",
                "GRANT XA_RECOVER_ADMIN, BACKUP_ADMIN ON *.* TO `u`@`%`", "", "unexpected text"));
    }

    @Test
    void proxyWithGrantOptionCounts() {
        // WITH GRANT OPTION 让账号能把自己的权限转授他人
        assertEquals(List.of("GRANT OPTION"), hits("GRANT PROXY ON ``@`` TO `root`@`%` WITH GRANT OPTION"));
    }

    @Test
    void warningText() {
        assertEquals("账号有写权限（INSERT、UPDATE），建议改用只读账号", MySqlGrants.warning(List.of("INSERT", "UPDATE")));
    }
}
