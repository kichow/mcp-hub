package com.mcphub.nacos;

import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.PrefixRule;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Nacos 连接器：一个数据源对应一个 Nacos 集群上的一个命名空间，支持 2.x 和 3.x 服务端，只做只读查询。
 */
public class NacosConnector implements Connector {

    // 主机名或 IPv4（ASCII 字母、数字、点、连字符、下划线），或带方括号的 IPv6，规则与 JDBC 连接器一致；下划线另行拒绝
    private static final Pattern PLAIN_HOST = Pattern.compile("[A-Za-z0-9._-]+|\\[[0-9A-Fa-f:.]+]");

    // 1 到 5 位 ASCII 数字
    private static final Pattern PLAIN_PORT = Pattern.compile("[0-9]{1,5}");

    // contextPath：若干段 /名称，规整后的空串表示根路径（填写时用 /，留空按默认 /nacos）
    private static final Pattern CONTEXT_PATH = Pattern.compile("(/[A-Za-z0-9._-]+)*");

    // 未写端口时用 Nacos 默认端口
    private static final int DEFAULT_PORT = 8848;

    private static final String ADDRESS_HINT = "Nacos 地址格式应为 host:port，可加 http 或 https 协议前缀，多个用逗号分隔";

    @Override
    public String type() {
        return "nacos";
    }

    @Override
    public String displayName() {
        return "Nacos";
    }

    @Override
    public String toolGroup() {
        return "nacos";
    }

    @Override
    public List<FieldSpec> configFields() {
        // 地址、contextPath、版本和账号属于连接地址，改了要重新填写密码；命名空间和分组范围在 list_datasources 里公开
        return List.of(
                new FieldSpec("serverAddr", "服务地址", FieldType.STRING, true, false, null, null,
                        "如 http://10.0.0.5:8848，多个地址用逗号分隔，按顺序故障转移；不写协议按 http，不写端口按 8848",
                        true, false),
                new FieldSpec("contextPath", "上下文路径", FieldType.STRING, false, false, "/nacos", null,
                        "Nacos 服务端的 contextPath，部署在根路径时填 /", true, false),
                new FieldSpec("version", "服务端版本", FieldType.SELECT, false, false, "2", List.of("2", "3"),
                        "2 表示 Nacos 2.x，3 表示 Nacos 3.x", true, false),
                new FieldSpec("namespace", "命名空间", FieldType.STRING, false, false, null, null,
                        "命名空间 ID，留空为默认命名空间", false, true),
                new FieldSpec("username", "账号", FieldType.STRING, false, false, null, null,
                        "服务端开启鉴权时填写，建议使用只读账号；未开启鉴权留空", true, false),
                new FieldSpec("password", "密码", FieldType.STRING, false, true, null, null, null, false, false),
                new FieldSpec("allowedGroups", "允许访问的分组", FieldType.LIST, false, false, null, null,
                        "多个用逗号分隔，区分大小写；留空不限制，但 Nacos 3.x 的内部分组 nacos_internal 要写进来才能访问",
                        false, true),
                new FieldSpec("extraSecretKeys", "额外脱敏键名", FieldType.LIST, false, false, null, null,
                        "在默认规则之外按键名脱敏的正则，忽略大小写、整段匹配键名最后一段，多个用逗号分隔", false, false));
    }

    /**
     * 按人设的前缀作用在配置的 dataId 上；数据源没有前缀配置，范围仍由允许访问的分组决定。
     */
    @Override
    public String prefixTarget() {
        return "dataId";
    }

    // Nacos 允许的 dataId 字符：字母、数字和 _ - . :
    private static final PrefixRule DATA_ID_PREFIX = new PrefixRule(Pattern.compile("[A-Za-z0-9_.:-]+"), null,
            Set.of(), "只能由字母、数字和 _ - . : 组成");

    /**
     * 与 Nacos 对 dataId 的要求一致：含 *、%、空格等的前缀永远匹配不上，还会被当成模糊查询的通配符。
     */
    @Override
    public PrefixRule prefixRule() {
        return DATA_ID_PREFIX;
    }

    @Override
    public ConnectorHandle open(DatasourceDef def, GuardPolicy policy) {
        String version = trimmed(def.config().get("version"));
        if (version == null) {
            version = "2";
        }
        if (!version.equals("2") && !version.equals("3")) {
            throw new IllegalArgumentException("Nacos 服务端版本只能是 2 或 3");
        }
        String contextPath = def.config().get("contextPath");
        List<URI> bases = bases(def.config().get("serverAddr"), contextPath == null ? "/nacos" : contextPath);
        String namespace = trimmed(def.config().get("namespace"));
        String username = trimmed(def.config().get("username"));
        String password = def.secrets() == null ? null : def.secrets().get("password");
        // 额外规则不合法时在这里报错，不等到读配置时
        SecretRedactor redactor = new SecretRedactor(list(def.config().get("extraSecretKeys")));
        NacosHttp http = new NacosHttp(bases, username, password,
                version.equals("2") ? "/v1/auth/login" : "/v3/auth/user/login", policy.timeoutSeconds());
        NacosApi api = version.equals("2") ? new NacosV2Api(http, namespace) : new NacosV3Api(http, namespace);
        return new NacosHandle(api, http::close, policy, list(def.config().get("allowedGroups")), redactor);
    }

    /**
     * 按校验过的协议、主机、端口和 contextPath 构造各地址的根路径。地址里不允许带账号、路径、查询串，
     * 防止填写的值把请求或凭据带到别的地方；提示不回显填写的值。
     *
     * @param serverAddr  逗号分隔的地址
     * @param contextPath 上下文路径，可不带开头的 /，/ 为根路径
     * @return 根路径列表，按填写顺序
     * @throws IllegalArgumentException 地址或 contextPath 不合法
     */
    static List<URI> bases(String serverAddr, String contextPath) {
        String ctx = contextPath(contextPath);
        List<URI> out = new ArrayList<>();
        if (serverAddr != null) {
            for (String part : serverAddr.split(",")) {
                String entry = part.trim();
                if (!entry.isEmpty()) {
                    out.add(base(entry, ctx));
                }
            }
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("Nacos 数据源缺少 serverAddr 配置");
        }
        return out;
    }

    // 一个地址：可选协议前缀，主机，可选端口，可选末尾的 /
    private static URI base(String entry, String ctx) {
        String scheme = "http";
        String rest = entry;
        String lower = entry.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://")) {
            rest = entry.substring("http://".length());
        } else if (lower.startsWith("https://")) {
            scheme = "https";
            rest = entry.substring("https://".length());
        }
        if (rest.endsWith("/")) {
            rest = rest.substring(0, rest.length() - 1);
        }
        String host;
        String port = null;
        if (rest.startsWith("[")) {
            // IPv6：端口在方括号之后
            int close = rest.indexOf(']');
            if (close < 0) {
                throw new IllegalArgumentException(ADDRESS_HINT);
            }
            host = rest.substring(0, close + 1);
            String tail = rest.substring(close + 1);
            if (!tail.isEmpty()) {
                if (!tail.startsWith(":")) {
                    throw new IllegalArgumentException(ADDRESS_HINT);
                }
                port = tail.substring(1);
            }
        } else {
            int colon = rest.indexOf(':');
            host = colon < 0 ? rest : rest.substring(0, colon);
            port = colon < 0 ? null : rest.substring(colon + 1);
        }
        if (!PLAIN_HOST.matcher(host).matches()) {
            throw new IllegalArgumentException(ADDRESS_HINT);
        }
        // JDK 的 HTTP 客户端按 URI 规范不接受带下划线的主机名
        if (host.indexOf('_') >= 0) {
            throw new IllegalArgumentException("Nacos 主机名不能含下划线（JDK HTTP 客户端不支持），请改用 IP 或不含下划线的域名");
        }
        int p = DEFAULT_PORT;
        if (port != null) {
            if (!PLAIN_PORT.matcher(port).matches()) {
                throw new IllegalArgumentException(ADDRESS_HINT);
            }
            p = Integer.parseInt(port);
            if (p < 1 || p > 65535) {
                throw new IllegalArgumentException("Nacos 端口应在 1 到 65535 之间");
            }
        }
        try {
            // 各部分已校验，交给 URI 拼装，不做字符串拼接
            return new URI(scheme, null, host, p, ctx.isEmpty() ? null : ctx, null, null);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(ADDRESS_HINT);
        }
    }

    // contextPath：补上开头的 /，去掉末尾的 /，每段只能是字母、数字、点、下划线、连字符，且不能是 . 或 ..
    private static String contextPath(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (!s.isEmpty() && !s.startsWith("/")) {
            s = "/" + s;
        }
        if (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (!CONTEXT_PATH.matcher(s).matches()
                || Arrays.stream(s.split("/")).anyMatch(seg -> seg.equals(".") || seg.equals(".."))) {
            throw new IllegalArgumentException("Nacos contextPath 只能由 /名称 组成，名称只含字母、数字、点、下划线、连字符");
        }
        return s;
    }

    // 逗号分隔的列表，去掉空白和空项
    private static List<String> list(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private static String trimmed(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    @Override
    public Set<String> guardOverrideKeys() {
        // 行数、预检、脱敏都是 SQL 数据源的护栏，Nacos 只有超时生效
        return Set.of("timeoutSeconds");
    }
}
