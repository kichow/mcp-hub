package com.mcphub.dm;

import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import com.mcphub.jdbc.JdbcConnector;
import com.mcphub.jdbc.SqlDialect;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 达梦 DM8 连接器。
 */
public class DmConnector extends JdbcConnector {

    // 达梦不做执行计划预检，执行前检查和只在预检里用到的全表扫描阈值不生效
    private static final Set<String> GUARD_OVERRIDE_KEYS = Collections.unmodifiableSequencedSet(new LinkedHashSet<>(
            List.of("defaultRows", "maxRows", "timeoutSeconds", "masking", "extraMaskRules")));

    private static final DmDialect DIALECT = new DmDialect();

    // 达梦不做执行计划预检，管理端表单和 list_datasources 一并提示
    private static final String NOTICE = "达梦数据源不做执行计划预检，请使用只读账号并控制超时";

    @Override
    public String type() {
        return "dm";
    }

    @Override
    public String displayName() {
        return "达梦";
    }

    @Override
    public String notice() {
        return NOTICE;
    }

    @Override
    public List<FieldSpec> configFields() {
        // 主机、端口、账号和连接参数属于连接地址，改了要重新填写密码；
        // 连接参数能改写连接目标和登录账号，同样视为连接地址
        // 默认模式和允许访问的模式返回给工具使用者，让模型知道能查哪些模式
        return List.of(
                new FieldSpec("host", "主机", FieldType.STRING, true, false, null, null, "达梦实例的地址",
                        true, false),
                new FieldSpec("port", "端口", FieldType.INT, false, false, "5236", null, null, true, false),
                // 默认模式必填：没有它时会话落在账号自己的模式上，不写模式名的表会绕过模式范围校验
                new FieldSpec("defaultSchema", "默认模式", FieldType.STRING, true, false, null, null,
                        "连接后的当前模式，查询时不写模式名就用它；区分大小写，不加引号建的模式名是大写；"
                        + "只能由字母、数字、_、$、# 组成",
                        false, true),
                new FieldSpec("allowedSchemas", "允许访问的模式", FieldType.LIST, false, false, null, null,
                        "逗号分隔；不填则账号能看到的业务模式都可查，系统模式始终拒绝", false, true),
                new FieldSpec("username", "账号", FieldType.STRING, true, false, null, null, "请使用只读数据库账号",
                        true, false),
                new FieldSpec("password", "密码", FieldType.STRING, false, true, null, null, null, false, false),
                new FieldSpec("jdbcParams", "连接参数", FieldType.STRING, false, false, null, null,
                        "追加到 JDBC URL 的查询串，如 appName=mcp-hub；当前模式、超时、列名等安全项不可覆盖", true, false));
    }

    @Override
    protected SqlDialect dialect() {
        return DIALECT;
    }

    @Override
    public Set<String> guardOverrideKeys() {
        return GUARD_OVERRIDE_KEYS;
    }
}
