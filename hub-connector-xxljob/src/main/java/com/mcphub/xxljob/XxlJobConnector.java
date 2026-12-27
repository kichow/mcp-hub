package com.mcphub.xxljob;

import com.mcphub.core.BrokerAddress;
import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.PrefixRule;
import java.time.DateTimeException;
import java.time.ZoneId;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 通过调度中心元数据库提供固定的只读查询，不接触执行器或任务管理接口。 */
public final class XxlJobConnector implements Connector {
    private static final List<String> SSL_MODES = List.of("REQUIRED", "VERIFY_IDENTITY", "DISABLED");
    private static final String DEFAULT_ZONE = "Asia/Shanghai";
    private static final int MAX_PREFIX_CHARS = 1024;
    private static final String DEFAULT_DB = "xxl_job";
    private static final PrefixRule APPS = new PrefixRule(Pattern.compile("[a-zA-Z0-9._-]{1,64}"), null, Set.of(),
            "执行器前缀只能包含英文字母、数字、点、下划线和连字符，长度为 1 到 64");

    @Override
    public String type() {
        return "xxljob";
    }

    @Override
    public String displayName() {
        return "XXL-JOB";
    }

    @Override
    public String toolGroup() {
        return type();
    }

    @Override
    public String notice() {
        return "只读查询调度中心的 MySQL 元数据库。按执行器 AppName 前缀授权，不触发、启停或修改任务。"
                + "不读取任务参数、脚本或调度原文。执行结果消息默认关闭。";
    }

    @Override
    public List<FieldSpec> configFields() {
        return List.of(
                new FieldSpec("host", "MySQL 主机", FieldType.STRING, true, false, null, null,
                        "填写调度中心所用的 MySQL 主机名或 IP，IPv6 需加方括号", true, false),
                new FieldSpec("port", "端口", FieldType.INT, false, false, "3306", null, null, true, false),
                new FieldSpec("database", "调度库名", FieldType.STRING, false, false, DEFAULT_DB, null,
                        "包含 xxl_job_group、xxl_job_info 和 xxl_job_log 三张表的库", true, false),
                new FieldSpec("sslMode", "TLS 模式", FieldType.SELECT, false, false, SSL_MODES.getFirst(), SSL_MODES,
                        "REQUIRED 要求加密。生产建议 VERIFY_IDENTITY 校验证书和主机名。DISABLED 不加密", true, false),
                new FieldSpec("username", "只读账号", FieldType.STRING, true, false, null, null,
                        "请使用仅能查询调度元数据的 MySQL 账号", true, false),
                new FieldSpec("password", "密码", FieldType.STRING, true, true, null, null, null, false, false),
                new FieldSpec("timeZone", "调度日志时区", FieldType.STRING, false, false, DEFAULT_ZONE, null,
                        "与调度中心写入 DATETIME 的时区保持一致，例如 Asia/Shanghai 或 UTC", false, false),
                new FieldSpec("allowedAppNamePrefixes", "执行器前缀", FieldType.LIST, false, false, null, null,
                        "AppName 前缀区分大小写，多个用英文逗号分隔，总长不超过 " + MAX_PREFIX_CHARS
                                + " 个字符。留空允许全部，可再按人收窄", false, false),
                new FieldSpec("maxRangeHours", "最大跨度（小时）", FieldType.INT, false, false, "24", null,
                        "调度记录和失败汇总的最大查询跨度，1 到 744 小时，默认 24", false, true),
                new FieldSpec("allowHandleMessage", "允许执行结果消息", FieldType.BOOLEAN, false, false, "false", null,
                        "授权者可在日志详情中按需读取 handle_msg，可能包含业务数据，请确认后开启", false, true));
    }

    @Override
    public Set<String> guardOverrideKeys() {
        return MONITORING_GUARD_OVERRIDE_KEYS;
    }

    @Override
    public String prefixTarget() {
        return "appName";
    }

    @Override
    public PrefixRule prefixRule() {
        return APPS;
    }

    @Override
    public Set<String> allowedKeyPrefixes(Map<String, String> config) {
        String raw = config.get("allowedAppNamePrefixes");
        if (raw == null) {
            return Set.of();
        }
        // 每个前缀会生成一个查询条件，拆分前限制总长度，与个人授权的长度上限对齐。
        if (raw.length() > MAX_PREFIX_CHARS) {
            throw new IllegalArgumentException("执行器前缀列表总长不能超过 " + MAX_PREFIX_CHARS + " 个字符");
        }
        var prefixes = new LinkedHashSet<String>();
        for (String part : raw.split(",", -1)) {
            String prefix = part.strip();
            if (!APPS.accepts(prefix)) {
                throw new IllegalArgumentException(APPS.message());
            }
            prefixes.add(prefix);
        }
        return Set.copyOf(prefixes);
    }

    @Override
    public void validateConfig(Map<String, String> config) {
        settings(config);
    }

    @Override
    public void validateSecrets(Map<String, String> config, Map<String, String> secrets) {
        if (secrets == null || secrets.get("password") == null || secrets.get("password").isBlank()) {
            throw new IllegalArgumentException("请填写 XXL-JOB 调度库的只读账号密码");
        }
    }

    record Settings(BrokerAddress server, String database, String tls, ZoneId zone, int maxHours,
                    Set<String> prefixes, boolean allowMessage) {}

    private Settings settings(Map<String, String> config) {
        String host = config.getOrDefault("host", "");
        String port = config.getOrDefault("port", "3306");
        var server = BrokerAddress.parse(host + ":" + port);
        String database = config.getOrDefault("database", DEFAULT_DB);
        if (!database.matches("[a-zA-Z0-9_-]{1,64}")) {
            throw new IllegalArgumentException("调度库名只能包含英文字母、数字、下划线和连字符，长度为 1 到 64");
        }
        String tls = config.getOrDefault("sslMode", SSL_MODES.getFirst());
        if (!SSL_MODES.contains(tls)) {
            throw new IllegalArgumentException("请选择有效的 MySQL TLS 模式");
        }
        if (config.getOrDefault("username", "").isBlank()) {
            throw new IllegalArgumentException("请填写 MySQL 只读账号");
        }
        String hours = config.getOrDefault("maxRangeHours", "24");
        int maxHours = hours.matches("[0-9]{1,3}") ? Integer.parseInt(hours) : 0;
        if (maxHours < 1 || maxHours > 744) {
            throw new IllegalArgumentException("最大跨度必须为 1 到 744 小时");
        }
        String allow = config.getOrDefault("allowHandleMessage", "false");
        if (!allow.equals("true") && !allow.equals("false")) {
            throw new IllegalArgumentException("allowHandleMessage 只接受 true 或 false");
        }
        try {
            var zone = ZoneId.of(config.getOrDefault("timeZone", DEFAULT_ZONE));
            return new Settings(server, database, tls, zone, maxHours, allowedKeyPrefixes(config), Boolean.parseBoolean(allow));
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("调度日志时区无效，请填写 Asia/Shanghai 或 UTC 等有效时区");
        }
    }

    @Override
    public ConnectorHandle open(DatasourceDef def, GuardPolicy policy) {
        var settings = settings(def.config());
        validateSecrets(def.config(), def.secrets());
        return new XxlJobHandle(def, settings, policy);
    }
}
