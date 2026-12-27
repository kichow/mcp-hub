package com.mcphub.clickhouse;

import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import com.mcphub.jdbc.JdbcConnector;
import com.mcphub.jdbc.SchemaScope;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 使用 ClickHouse 官方 JDBC 驱动，通过 HTTP(S) 查询。 */
public final class ClickHouseConnector extends JdbcConnector {

    private static final ClickHouseDialect DIALECT = new ClickHouseDialect();
    private static final Set<String> OVERRIDES = Collections.unmodifiableSequencedSet(new LinkedHashSet<>(
            List.of("defaultRows", "maxRows", "timeoutSeconds", "masking", "extraMaskRules")));

    @Override
    public String type() {
        return "clickhouse";
    }

    @Override
    public String displayName() {
        return "ClickHouse";
    }

    @Override
    protected ClickHouseDialect dialect() {
        return DIALECT;
    }

    @Override
    public String notice() {
        return "ClickHouse 只读，库表名区分大小写。请使用只读账号并在服务端限制查询资源。"
                + "不做全表扫描预检。查表和字段请用 sql_list_tables、sql_describe_table，不能直接查系统库。";
    }

    @Override
    public Set<String> guardOverrideKeys() {
        return OVERRIDES;
    }

    @Override
    public List<FieldSpec> configFields() {
        return List.of(
                new FieldSpec("host", "主机", FieldType.STRING, true, false, null, null,
                        "主机名或 IP，不带协议、端口和路径", true, false),
                new FieldSpec("port", "端口", FieldType.INT, false, false, "8123", null,
                        "HTTP 通常为 8123，HTTPS 通常为 8443，请勿填原生 TCP 端口", true, false),
                new FieldSpec("tls", "启用 HTTPS", FieldType.BOOLEAN, false, false, "false", null,
                        "ClickHouse Cloud 请开启并填写 HTTPS 端口", true, false),
                new FieldSpec("defaultSchema", "默认库", FieldType.STRING, true, false, "default", null,
                        "未显式指定库名时使用，区分大小写", false, true),
                new FieldSpec("allowedSchemas", "允许访问的库", FieldType.LIST, false, false, null, null,
                        "区分大小写。留空表示不额外限制业务库，system 和 information_schema 始终禁止直接访问",
                        false, true),
                new FieldSpec("username", "账号", FieldType.STRING, true, false, "default", null,
                        "使用只授予目标业务库 SELECT 权限的账号", true, false),
                new FieldSpec("password", "密码", FieldType.STRING, false, true, null, null, null, false, false));
    }

    @Override
    public void validateConfig(Map<String, String> config) {
        ClickHouseDialect.endpoint(config);
        SchemaScope.fromConfig(config).allowed().forEach(ClickHouseDialect::validateDatabase);
    }
}
