package com.mcphub.mysql;

import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import com.mcphub.jdbc.JdbcConnector;
import com.mcphub.jdbc.SqlDialect;
import java.util.List;

/**
 * MySQL 连接器。
 */
public class MySqlConnector extends JdbcConnector {

    private static final MySqlDialect DIALECT = new MySqlDialect();

    @Override
    public String type() {
        return "mysql";
    }

    @Override
    public String displayName() {
        return "MySQL";
    }

    @Override
    public List<FieldSpec> configFields() {
        // 主机、端口、账号和连接参数属于连接地址，改了要重新填写密码；
        // 连接参数能改写连接目标或关闭加密，同样视为连接地址
        // 默认库和允许访问的库返回给工具使用者，让模型知道能查哪些库
        return List.of(
                new FieldSpec("host", "主机", FieldType.STRING, true, false, null, null, "MySQL 实例的地址",
                        true, false),
                new FieldSpec("port", "端口", FieldType.INT, false, false, "3306", null, null, true, false),
                new FieldSpec("defaultSchema", "默认库", FieldType.STRING, false, false, null, null,
                        "查询时不写库名就用它", false, true),
                new FieldSpec("allowedSchemas", "允许访问的库", FieldType.LIST, false, false, null, null,
                        "逗号分隔；不填则账号能看到的业务库都可查。系统库不受这里限制，由下面的开关控制", false, true),
                new FieldSpec("allowSystemSchemas", "允许查询系统库", FieldType.BOOLEAN, false, false, "false", null,
                        "开启后，权限里勾了「可查系统库」的人能查 mysql、performance_schema、sys，始终只读。"
                                + "这些库里有其他库执行过的 SQL 原文和数据库账号信息，只给需要排查问题的人", false, false),
                new FieldSpec("username", "账号", FieldType.STRING, true, false, null, null, "请使用只读数据库账号",
                        true, false),
                new FieldSpec("password", "密码", FieldType.STRING, false, true, null, null, null, false, false),
                new FieldSpec("jdbcParams", "连接参数", FieldType.STRING, false, false, null, null,
                        "追加到 JDBC URL 的查询串，如 useSSL=false；allowMultiQueries 等安全项不可覆盖", true, false));
    }

    @Override
    protected SqlDialect dialect() {
        return DIALECT;
    }
}
