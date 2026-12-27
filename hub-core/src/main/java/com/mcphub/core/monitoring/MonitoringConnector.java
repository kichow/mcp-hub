package com.mcphub.core.monitoring;

import com.mcphub.core.Connector;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import com.mcphub.core.GuardPolicy;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 支持 HTTP 查询网关的监控连接器，租户、地址和凭据固定在数据源上。 */
public abstract class MonitoringConnector implements Connector {
    protected static final String DEFAULT_RANGE_HOURS = "24";
    private final String service;
    private final String prefix;
    private final String addressHint;

    protected MonitoringConnector(String service, String prefix, String addressHint) {
        this.service = service;
        this.prefix = prefix;
        this.addressHint = addressHint;
    }

    @Override
    public String type() {
        return service.toLowerCase(Locale.ROOT);
    }

    @Override
    public String displayName() {
        return service;
    }

    @Override
    public String toolGroup() {
        return type();
    }

    /** 查询 API 在网关路径之后的固定后缀。 */
    protected String apiSuffix() {
        return "/api/v1";
    }

    protected FieldSpec scopeField() {
        return new FieldSpec("tenantId", "租户 ID", FieldType.STRING, false, false, null, null,
                "单个 X-Scope-OrgID，单租户或网关注入时留空", true, false);
    }

    @Override
    public List<FieldSpec> configFields() {
        return List.of(
                new FieldSpec("baseUrl", "服务地址", FieldType.STRING, true, false, null, null,
                        addressHint,
                        true, false),
                scopeField(),
                new FieldSpec("username", "Basic 用户名", FieldType.STRING, false, false, null, null,
                        "使用 Basic 认证时填写。Bearer 令牌或匿名访问请留空", true, false),
                new FieldSpec("password", "密码或令牌", FieldType.STRING, false, true, null, null,
                        "有用户名时填写密码，否则填写不含 Bearer 前缀的令牌。匿名访问留空", false, false),
                new FieldSpec("maxRangeHours", "最大跨度（小时）", FieldType.INT, false, false,
                        DEFAULT_RANGE_HOURS, null, "单次起止时间的最大跨度，1 到 744 小时，默认 24", false, true));
    }

    @Override
    public Set<String> guardOverrideKeys() {
        return MONITORING_GUARD_OVERRIDE_KEYS;
    }

    @Override
    public void validateConfig(Map<String, String> config) {
        settings(config);
    }

    private record Settings(String base, String tenant, String username, int maxHours) {
    }

    private Settings settings(Map<String, String> config) {
        String base = apiBase(config.get("baseUrl"));
        String tenant = config.get("tenantId");
        // 不接受多租户联查（竖线分隔）或任意请求头。
        if (tenant != null && (!tenant.matches("[a-zA-Z0-9!_.*'()-]{1,150}") || tenant.equals(".") || tenant.equals(".."))) {
            throw new IllegalArgumentException(service + " 租户 ID 必须是单个合法租户名");
        }
        String user = config.get("username");
        if (user != null && (user.isBlank() || user.contains(":") || user.chars().anyMatch(Character::isISOControl))) {
            throw new IllegalArgumentException("Basic 用户名不能为空或含冒号、控制字符");
        }
        return new Settings(base, tenant, user, maxHours(config));
    }

    @Override
    public void validateSecrets(Map<String, String> config, Map<String, String> secrets) {
        String credential = secrets.get("password");
        if (config.containsKey("username")) {
            if (credential == null || credential.isBlank()) {
                throw new IllegalArgumentException("请填写 " + service + " Basic 认证的密码");
            }
        } else if (credential != null && !credential.matches("[a-zA-Z0-9._~+/=-]+")) {
            throw new IllegalArgumentException("请只填写 Bearer 令牌本身，不要带认证前缀、空白或换行");
        }
    }

    protected final MonitoringHttp http(DatasourceDef def, GuardPolicy policy) {
        Map<String, String> config = def.config();
        Map<String, String> secrets = def.secrets() == null ? Map.of() : def.secrets();
        Settings s = settings(config);
        validateSecrets(config, secrets);
        return new MonitoringHttp(service, s.base(), s.tenant(), s.username(), secrets.get("password"),
                s.maxHours(), policy.timeoutSeconds());
    }

    private int maxHours(Map<String, String> config) {
        String value = config.getOrDefault("maxRangeHours", DEFAULT_RANGE_HOURS);
        int hours = value.matches("[0-9]{1,3}") ? Integer.parseInt(value) : 0;
        if (hours < 1 || hours > 744) {
            throw new IllegalArgumentException(service + " 最大跨度必须为 1 到 744 小时");
        }
        return hours;
    }

    public final String apiBase(String raw) {
        String message = "请填写 " + service + " 的 HTTP(S) 服务地址，可含网关路径，不能带账号、参数或片段";
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(message);
        }
        try {
            URI uri = new URI(raw);
            if (!("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                    || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535
                    || uri.getRawAuthority().endsWith(":") || !uri.getRawPath().matches("(/[a-zA-Z0-9._~-]+)*/?")
                    || !uri.normalize().equals(uri)) {
                throw new IllegalArgumentException(message);
            }
            String base = raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
            String path = uri.getRawPath();
            if (path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            if (path.endsWith(prefix + apiSuffix())) {
                return base;
            }
            return base + (path.endsWith(prefix) ? "" : prefix) + apiSuffix();
        } catch (URISyntaxException e) {
            // 解析失败的 URL 可能误填了凭据。
            throw new IllegalArgumentException(message);
        }
    }
}
