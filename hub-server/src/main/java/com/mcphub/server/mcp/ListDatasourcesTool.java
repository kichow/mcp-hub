package com.mcphub.server.mcp;

import com.mcphub.core.Args;
import com.mcphub.core.Connector;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import com.mcphub.core.HubTool;
import com.mcphub.core.SchemaNames;
import com.mcphub.core.Schemas;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import com.mcphub.server.admin.PermissionService;
import com.mcphub.server.runtime.DatasourceRuntime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * list_datasources 工具：列出当前令牌有权使用的启用数据源，配置只返回连接器声明为公开的非密文字段，不返回地址、端口和账号；
 * SQL 数据源另外返回调用方在上面的有效权限。
 */
@Component
public class ListDatasourcesTool implements HubTool {

    // 按语句和库判定权限的工具分组，只有它的数据源返回权限项
    private static final String SQL_GROUP = "sql";
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;
    // 权限项里语句的排列顺序：读类在前，写类在后
    private static final List<String> STATEMENT_ORDER = List.of("SELECT", "SHOW", "DESCRIBE", "EXPLAIN", "INSERT",
            "UPDATE", "DELETE");

    private final DatasourceRuntime runtime;
    private final PermissionService permissions;
    // 只保存连接器声明的静态元数据。具体配置、权限和提示的可见性随每次调用重新计算。
    private record PublicInfo(Connector connector, List<FieldSpec> fields, String notice) {}

    private final Map<String, PublicInfo> connectors = new LinkedHashMap<>();
    // 工具描述和类型筛选说明按启动时注册的连接器生成，平台代码不写死具体的连接器
    private final String description;
    private final String typeHint;

    public ListDatasourcesTool(DatasourceRuntime runtime, PermissionService permissions, List<Connector> connectors) {
        this.runtime = runtime;
        this.permissions = permissions;
        for (Connector c : connectors) {
            var fields = c.configFields().stream().filter(f -> f.exposed() && !f.secret()).toList();
            this.connectors.put(c.type(), new PublicInfo(c, fields, c.notice()));
        }
        this.description = describe(connectors);
        this.typeHint = "按连接器类型筛选：" + String.join("、", this.connectors.keySet());
    }

    // 拼出工具描述：每个工具分组对应哪些连接器、该用哪组工具
    private static String describe(List<Connector> connectors) {
        // 工具分组到使用它的连接器显示名，保持注册顺序
        Map<String, List<String>> groups = new LinkedHashMap<>();
        connectors.forEach(c -> groups.computeIfAbsent(c.toolGroup(), g -> new ArrayList<>()).add(c.displayName()));
        StringJoiner usage = new StringJoiner("，");
        groups.forEach((group, names) -> usage.add(group + "（" + String.join("、", names) + "）用 " + group + "_* 工具"));
        return "列出当前令牌有权使用的数据源：编码、名称、类型、环境、对应的工具分组、备注，"
                + "以及连接器公开的配置和连接器提示（notice）。"
                + "默认返回数组。传 limit、cursor 或 compact=true 时返回分页对象，按编码升序，"
                + "用上页的 nextCursor 和相同筛选条件继续查询。精简模式请同时查看按类型合并的 notices。"
                + "调用其他工具前先用它获取数据源编码；按 toolGroup 选用工具：" + usage + "。"
                + "SQL 数据源带 permission：允许的语句 statements、可查的库 readSchemas（为空表示不限）、"
                + "可改的库 writeSchemas（为空表示不能改）、是否允许不带 WHERE 的 UPDATE/DELETE allowUnconditional、"
                + "是否可查系统库 readSystemSchemas（为 true 时可只读查询 MySQL 的 mysql、performance_schema、sys，不受 readSchemas 限制）。"
                + "Redis 数据源带 permission：可查的 key 前缀 readKeyPrefixes（为空表示不限，区分大小写）；"
                + "Nacos 的 permission.readDataIdPrefixes 限定配置 dataId 前缀，Kafka 和 RocketMQ 的 permission.readTopicPrefixes 限定主题前缀。"
                + "XXL-JOB 的 permission.readAppNamePrefixes 限定执行器 AppName 前缀及其任务和日志范围。"
                + "这些前缀均区分大小写，空列表表示不限制前缀。若 permission.readScopeEmpty 为 true，"
                + "当前无可查的业务库或前缀，不返回对应列表。Kafka 和 RocketMQ 只有 allowMessageRead 为 true 时才能读取消息。";
    }

    @Override
    public String name() {
        return "list_datasources";
    }

    @Override
    public String description() {
        return description;
    }

    @Override
    public Map<String, Object> inputSchema() {
        return Schemas.object(Map.of("type", Schemas.str(typeHint),
                "env", Schemas.str("按环境筛选：dev、test、pre、prod"),
                "codePrefix", Map.of("type", "string", "maxLength", 64, "description", "编码前缀，按字面匹配"),
                "cursor", Map.of("type", "string", "minLength", 1, "maxLength", 64,
                        "description", "上一页的 nextCursor，不包含该编码"),
                "limit", Map.of("type", "integer", "minimum", 1, "maximum", MAX_LIMIT,
                        "description", "每页条数，分页时默认 " + DEFAULT_LIMIT),
                "compact", Map.of("type", "boolean", "description", "按类型合并提示，启用分页")));
    }

    @Override
    public String toolGroup() {
        return null;
    }

    @Override
    public ToolResult call(ToolInvocation inv) {
        var args = inv.args();
        String type = Args.optString(args, "type").map(String::trim).orElse("");
        String env = Args.optString(args, "env").map(String::trim).orElse("");
        String prefix = codeArgument(args, "codePrefix");
        String cursor = codeArgument(args, "cursor");
        if (!(args.getOrDefault("compact", false) instanceof Boolean compact)) {
            throw new ToolUserException("compact 必须为布尔值");
        }
        boolean paged = compact || !cursor.isEmpty() || args.containsKey("limit");
        int limit = paged ? pageSize(args.getOrDefault("limit", DEFAULT_LIMIT)) : Integer.MAX_VALUE;

        // 快照已按编码排序。游标只是排他下界，每页都重新检查权限，隐藏行不计入页长和截断判断。
        List<DatasourceDef> candidates = runtime.list();
        if (!type.isEmpty() || !env.isEmpty() || !prefix.isEmpty() || !cursor.isEmpty()) {
            candidates = candidates.stream().filter(d -> d.code().compareTo(cursor) > 0 && d.code().startsWith(prefix))
                    .filter(d -> type.isEmpty() || d.type().equalsIgnoreCase(type))
                    .filter(d -> env.isEmpty() || d.env().code().equalsIgnoreCase(env)).toList();
        }
        Map<Long, DataPermission> granted = paged
                ? permissions.effectiveFirst(inv.caller(), candidates, limit + 1)
                : permissions.effectiveAll(inv.caller(), candidates);
        var items = new ArrayList<Map<String, Object>>();
        Map<String, String> notices = new LinkedHashMap<>();
        boolean more = false;
        for (DatasourceDef d : candidates) {
            var permission = granted.get(d.id());
            if (permission == null) {
                continue;
            }
            if (items.size() == limit) {
                more = true;
                break;
            }
            items.add(item(d, permission, compact ? notices : null));
        }
        if (!paged) {
            return new ToolResult(items, items.size(), List.of());
        }
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("items", items);
        page.put("truncated", more);
        if (more) {
            page.put("nextCursor", items.getLast().get("code"));
        }
        if (compact) {
            page.put("notices", notices);
        }
        return new ToolResult(page, items.size(), List.of());
    }

    private static int pageSize(Object value) {
        if (value instanceof Number || value instanceof String) {
            String raw = value.toString();
            if (raw.matches("[1-9][0-9]{0,2}")) {
                int limit = Integer.parseInt(raw);
                if (limit <= MAX_LIMIT) {
                    return limit;
                }
            }
        }
        throw new ToolUserException("limit 必须是 1 到 " + MAX_LIMIT + " 之间的整数");
    }

    private static String codeArgument(Map<String, Object> args, String key) {
        if (!args.containsKey(key)) {
            return "";
        }
        if (!(args.get(key) instanceof String value) || value.codePointCount(0, value.length()) > 64
                || ("cursor".equals(key) && value.isBlank())) {
            throw new ToolUserException(key + " 必须是有效的数据源编码或前缀，最长 64 个字符");
        }
        return value;
    }

    // 一个数据源的公开信息；config 只取连接器声明为公开的非密文字段，其余键（地址、端口、账号等）一律不返回
    private Map<String, Object> item(DatasourceDef d, DataPermission permission, Map<String, String> notices) {
        PublicInfo info = connectors.get(d.type());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", d.code());
        m.put("name", d.name());
        m.put("type", d.type());
        m.put("env", d.env().code());
        m.put("toolGroup", info == null ? null : info.connector().toolGroup());
        m.put("remark", d.remark());
        // 未注册的连接器类型不知道哪些字段公开，只返回基本信息
        if (info == null) {
            return m;
        }
        Connector connector = info.connector();
        for (FieldSpec f : info.fields()) {
            if (!m.containsKey(f.key())) {
                m.put(f.key(), exposedValue(f, d.config().get(f.key())));
            }
        }
        String notice = info.notice();
        // 连接器有提示时一并返回，提醒模型该数据源的特殊之处
        if (notice != null && !notice.isBlank()) {
            if (notices == null) {
                m.put("notice", notice);
            } else {
                notices.putIfAbsent(d.type(), notice);
            }
        }
        // SQL 数据源返回语句和库权限，按前缀授权的连接器返回实际可用的名字前缀。
        if (SQL_GROUP.equals(connector.toolGroup())) {
            m.put("permission", permission(connector, d.config(), permission));
        } else if (connector.prefixTarget() != null) {
            String target = connector.prefixTarget();
            var prefixes = keyPrefixes(connector, connector.allowedKeyPrefixes(d.config()), permission.readSchemas());
            String field = "read" + Character.toUpperCase(target.charAt(0)) + target.substring(1) + "Prefixes";
            m.put("permission", prefixes.isEmpty() && !permission.readSchemas().isEmpty()
                    ? Map.of("readScopeEmpty", true) : Map.of(field, prefixes));
        }
        return m;
    }

    // 实际能访问的 key 前缀，即两层前缀的交集：哪层没设就取另一层；都设了时，两两之间一个以另一个开头的，取更长的那个
    // （数据源后来收窄了范围时报出收窄后的前缀）。完全不相交时由调用方标记 readScopeEmpty。
    // 前缀按连接器比较 key 的方式判断，区分大小写
    private static List<String> keyPrefixes(Connector connector, Set<String> allowed, Set<String> mine) {
        if (mine.isEmpty() || allowed.isEmpty()) {
            return (mine.isEmpty() ? allowed : mine).stream().sorted().toList();
        }
        Set<String> overlap = new java.util.TreeSet<>();
        var within = connector.keyPrefixMatcher();
        for (String a : allowed) {
            for (String p : mine) {
                if (within.test(p, a)) {
                    overlap.add(p);
                } else if (within.test(a, p)) {
                    overlap.add(a);
                }
            }
        }
        return List.copyOf(overlap);
    }

    // 权限项：语句按读类在前排列，库名排序。可查的库为空时换成数据源允许的全部库（数据源也不限时仍为空）；
    // 不为空时与数据源允许的库取交集，按连接器的库名大小写规则比较。
    // 可查系统库要数据源开启了「允许查询系统库」才算
    private static Map<String, Object> permission(Connector connector, Map<String, String> config, DataPermission p) {
        Set<String> allowed = connector.allowedSchemas(config);
        boolean systemReadable = connector.systemSchemasReadable(config);
        boolean exact = connector.schemaCaseSensitive();
        Set<String> keys = SchemaNames.keys(allowed, exact);
        Set<String> read = p.readSchemas().isEmpty() ? allowed : allowed.isEmpty() ? p.readSchemas()
                : p.readSchemas().stream().filter(r -> keys.contains(SchemaNames.key(r, exact)))
                        .collect(Collectors.toSet());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("statements", STATEMENT_ORDER.stream().filter(p.statements()::contains).toList());
        if (read.isEmpty() && !p.readSchemas().isEmpty()) {
            m.put("readScopeEmpty", true);
            m.put("writeSchemas", List.of());
        } else {
            m.put("readSchemas", read.stream().sorted().toList());
            Set<String> readable = SchemaNames.keys(read, exact);
            m.put("writeSchemas", p.writeSchemas().stream()
                    .filter(w -> readable.isEmpty() || readable.contains(SchemaNames.key(w, exact))).sorted().toList());
        }
        m.put("allowUnconditional", p.allowUnconditional());
        m.put("readSystemSchemas", systemReadable && p.readSystemSchemas());
        return m;
    }

    // 公开字段的取值：未配置时为 null；LIST 类型按逗号拆成去空白的数组，其余类型去掉首尾空白
    private static Object exposedValue(FieldSpec f, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        if (f.type() == FieldType.LIST) {
            return Arrays.stream(raw.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        }
        return raw.trim();
    }
}
