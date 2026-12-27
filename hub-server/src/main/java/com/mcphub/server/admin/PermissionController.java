package com.mcphub.server.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.mcphub.core.Connector;
import com.mcphub.core.DataPermission;
import com.mcphub.core.SchemaNames;
import com.mcphub.server.runtime.ConnectorRegistry;
import com.mcphub.server.store.AdminLogRepository;
import com.mcphub.server.store.AdminRow;
import com.mcphub.server.store.DatasourceRepository;
import com.mcphub.server.store.PermissionRepository;
import com.mcphub.server.store.PermissionRow;
import com.mcphub.server.store.SubjectType;
import com.mcphub.server.store.TokenRepository;
import com.mcphub.server.store.TokenRow;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 数据权限配置：读取和整体替换后台账号或独立令牌的权限（只有管理员能调用，由 {@link RoleGuard} 在过滤器里拦），
 * 以及当前账号查看自己的权限。
 */
@RestController
@RequestMapping("/admin/api")
public class PermissionController {

    // 按语句和库判定权限的工具分组；其他分组（Redis、Nacos 等）只有「授权 / 不授权」
    private static final String SQL_GROUP = "sql";
    // 语句的排列顺序：读类在前，写类在后
    private static final List<String> STATEMENT_ORDER = List.of("SELECT", "SHOW", "DESCRIBE", "EXPLAIN", "INSERT",
            "UPDATE", "DELETE");
    // 库名列是 varchar(1024)，逗号拼接后不能超过它
    private static final int MAX_SCHEMAS_LENGTH = 1024;
    private static final int LOOKUP_BATCH = 100;
    private static final String CONFLICT = "权限已被他人修改，请刷新后重试";
    private static final String SOURCE_CONFLICT = "数据源已被他人修改，请刷新后重新确认写权限";
    private static final String LINKED = "令牌已关联账号，请到账号上配置权限";

    /**
     * 一个数据源上的权限；请求里缺省的集合按空处理，allowUnconditional、readSystemSchemas 缺省为 false。
     *
     * @param datasourceId       数据源 ID
     * @param statements         允许的 SQL 语句，大写关键字，其他工具组必须为空
     * @param readSchemas        可查的库或名字前缀（Redis key、Nacos dataId、Kafka 和 RocketMQ 的 topic），为空表示数据源允许的全部范围
     * @param writeSchemas       可改的库，含写类语句时必须非空
     * @param allowUnconditional 是否允许不带 WHERE 的 UPDATE、DELETE
     * @param readSystemSchemas  是否可查系统库；只有开启了「允许查询系统库」的 SQL 数据源能设为 true
     * @param datasourceVersion  扩大写权限时，必填打开授权页时看到的数据源版本号
     */
    public record PermissionItem(Long datasourceId, List<String> statements, List<String> readSchemas,
                                 List<String> writeSchemas, Boolean allowUnconditional, Boolean readSystemSchemas,
                                 @JsonInclude(JsonInclude.Include.NON_NULL)
                                 @JsonDeserialize(using = DatasourceVersionDeserializer.class) Long datasourceVersion) {

        /**
         * 不可查系统库的权限项。
         */
        public PermissionItem(Long datasourceId, List<String> statements, List<String> readSchemas,
                              List<String> writeSchemas, Boolean allowUnconditional) {
            this(datasourceId, statements, readSchemas, writeSchemas, allowUnconditional, false, null);
        }
    }

    // 不允许把 1.5 截断成版本 1，或把字符串强制转为版本号。
    static final class DatasourceVersionDeserializer extends ValueDeserializer<Long> {
        @Override
        public Long deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return context.reportInputMismatch(Long.class, "datasourceVersion 必须是正整数");
            }
            return parser.getLongValue();
        }
    }

    /**
     * 主体的全部权限和版本号；整体替换时必须带上读取时的版本号（乐观锁）。
     *
     * @param version 主体权限集合的版本号
     * @param items   各数据源上的权限
     */
    public record PermissionSet(Long version, List<PermissionItem> items) {
    }

    private final PermissionRepository permissions;
    private final TokenRepository tokens;
    private final DatasourceRepository datasources;
    private final ConnectorRegistry registry;
    private final AdminLogRepository adminLog;
    // 替换权限与操作日志放在同一事务
    private final TransactionTemplate tx;

    public PermissionController(PermissionRepository permissions, TokenRepository tokens,
                                DatasourceRepository datasources, ConnectorRegistry registry,
                                AdminLogRepository adminLog, TransactionTemplate tx) {
        this.permissions = permissions;
        this.tokens = tokens;
        this.datasources = datasources;
        this.registry = registry;
        this.adminLog = adminLog;
        this.tx = tx;
    }

    /**
     * 读取主体的权限。
     *
     * @param subjectType ADMIN 或 TOKEN
     * @param subjectId   账号主键或令牌主键
     * @return 版本号和各数据源上的权限
     */
    @GetMapping("/permissions")
    PermissionSet get(@RequestParam String subjectType, @RequestParam long subjectId) {
        return read(parseType(subjectType), subjectId);
    }

    /**
     * 当前账号自己的权限，只读，成员也能调用。
     *
     * @param admin 当前账号
     * @return 版本号和各数据源上的权限
     */
    @GetMapping("/me/permissions")
    PermissionSet mine(@RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        return read(SubjectType.ADMIN, admin.id());
    }

    /**
     * 整体替换主体的权限：先校验全部项，任何一项不合法都不改库；版本号不符返回 409 VERSION_CONFLICT。
     *
     * @param subjectType ADMIN 或 TOKEN
     * @param subjectId   账号主键或令牌主键
     * @param req         读取时的版本号和新的全部权限
     * @param admin       当前管理员
     */
    @PutMapping("/permissions")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void replace(@RequestParam String subjectType, @RequestParam long subjectId, @RequestBody PermissionSet req,
                 @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        SubjectType type = parseType(subjectType);
        long version = requirePermissionVersion(type, subjectId);
        // 关联了账号的令牌按账号的权限执行，令牌自己的权限不生效，不让配
        if (type == SubjectType.TOKEN && tokens.findById(subjectId).map(TokenRow::adminId).isPresent()) {
            throw ApiException.conflict(LINKED);
        }
        if (req.version() == null) {
            throw ApiException.badRequest("缺少 version（读取权限时返回的版本号）");
        }
        if (req.items() == null || req.items().stream().anyMatch(Objects::isNull)) {
            throw ApiException.badRequest("items 必须是权限项数组");
        }
        if (version != req.version()) {
            throw ApiException.versionConflict(CONFLICT);
        }
        List<PermissionRow> rows = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        var old = permissions.list(type, subjectId);
        var stored = old.stream().collect(Collectors.toMap(PermissionRow::datasourceId, row -> row, (a, b) -> a));
        Map<Long, Long> writeVersions = new LinkedHashMap<>();
        // 只保留当前批的配置，仍按请求顺序报错，跨批也要检查重复 ID。
        forEachBatch(req.items(), batch -> {
            var sources = datasources.permissionSources(batch.stream().map(PermissionItem::datasourceId)
                    .filter(Objects::nonNull).toList());
            for (PermissionItem item : batch) {
                Long ds = item.datasourceId();
                if (ds == null) {
                    throw ApiException.badRequest("权限项缺少 datasourceId");
                }
                if (!seen.add(ds)) {
                    throw ApiException.badRequest("数据源 ID " + ds + " 重复");
                }
                var validated = validatePermission(type, subjectId, item, sources.get(ds), stored.get(ds));
                rows.add(validated.row());
                if (validated.requiredVersion() != null) {
                    writeVersions.put(ds, validated.requiredVersion());
                }
            }
        });
        tx.executeWithoutResult(status -> {
            // 先按版本号加一占住修改权，版本不符说明期间被别人改过（含令牌改关联），整个事务回滚
            if (!permissions.bumpVersion(type, subjectId, version)) {
                throw ApiException.versionConflict(CONFLICT);
            }
            // 对本次扩大写权限的数据源做当前读，持有共享锁至提交，避免校验到写入之间再被修改。
            forEachBatch(new ArrayList<>(writeVersions.keySet()), batch -> {
                var versions = datasources.lockVersions(batch);
                if (batch.stream().anyMatch(id -> !writeVersions.get(id).equals(versions.get(id)))) {
                    throw ApiException.versionConflict(SOURCE_CONFLICT);
                }
            });
            permissions.replaceAll(type, subjectId, rows);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("old", old.stream().map(PermissionController::item).toList());
            detail.put("new", rows.stream().map(PermissionController::item).toList());
            adminLog.insert(admin.id(), admin.operatorName(), "PERMISSION_REPLACE", type.name(), subjectId, detail);
        });
    }

    private static <T> void forEachBatch(List<T> entries, Consumer<List<T>> action) {
        for (int from = 0; from < entries.size(); from += LOOKUP_BATCH) {
            action.accept(entries.subList(from, Math.min(from + LOOKUP_BATCH, entries.size())));
        }
    }

    private long requirePermissionVersion(SubjectType type, long id) {
        return permissions.version(type, id)
                .orElseThrow(() -> ApiException.notFound(type == SubjectType.ADMIN ? "账号不存在" : "令牌不存在"));
    }

    private PermissionSet read(SubjectType type, long id) {
        long version = requirePermissionVersion(type, id);
        return new PermissionSet(version, permissions.list(type, id).stream().map(PermissionController::item).toList());
    }

    private static SubjectType parseType(String raw) {
        try {
            return SubjectType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("subjectType 必须是 ADMIN 或 TOKEN");
        }
    }

    // 只有扩大的写授权才需在事务内再次核对数据源版本。
    private record ValidatedPermission(PermissionRow row, Long requiredVersion) {}

    private ValidatedPermission validatePermission(SubjectType type, long subjectId, PermissionItem item,
                                                   DatasourceRepository.PermissionSource source, PermissionRow stored) {
        long dsId = item.datasourceId();
        if (source == null) {
            throw ApiException.badRequest("数据源 ID " + dsId + " 不存在");
        }
        String code = source.code();
        Optional<Connector> connector = registry.find(source.type());
        Set<String> statements = statements(item.statements(), code);
        // 前缀授权复用 readSchemas，校验提示里按前缀称呼。
        String prefixTarget = connector.map(Connector::prefixTarget).orElse(null);
        String noun = prefixTarget != null ? prefixTarget + " 前缀" : "库名";
        Set<String> read = schemas(item.readSchemas(), code, noun);
        Set<String> write = schemas(item.writeSchemas(), code, "库名");
        boolean unconditional = Boolean.TRUE.equals(item.allowUnconditional());
        boolean system = Boolean.TRUE.equals(item.readSystemSchemas());
        // 支持按名字前缀授权，区分大小写。
        if (prefixTarget != null) {
            // 不带 WHERE 的开关和以前一样忽略
            if (!statements.isEmpty() || !write.isEmpty() || system) {
                throw ApiException.badRequest("数据源 " + code + " 只能设置可查的 " + noun + "，不能设置语句和库");
            }
            Connector c = connector.get();
            // 前缀写法要符合连接器的要求（如 Nacos 的 dataId 字符）
            for (String p : read) {
                String reason = c.invalidPrefixReason(p);
                if (reason != null) {
                    throw ApiException.badRequest("数据源 " + code + " 的" + noun + " " + p + " " + reason);
                }
            }
            // 每个新填的前缀都要落在数据源允许的某个前缀里（数据源不限时不检查），按护栏比较 key 的方式判断；
            // 原样保留的已存前缀不拦：运行时两层前缀都要满足，范围外的前缀本来就用不了，不会扩大权限
            Set<String> allowed = c.allowedKeyPrefixes(source.config());
            var within = c.keyPrefixMatcher();
            Set<String> storedRead = stored == null ? Set.of() : stored.readSchemas();
            if (!allowed.isEmpty() && !read.stream().allMatch(p -> storedRead.contains(p)
                    || allowed.stream().anyMatch(a -> within.test(p, a)))) {
                throw ApiException.badRequest("数据源 " + code + " 的可查的 " + noun + "超出了数据源允许访问的 " + noun);
            }
            var row = new PermissionRow(type, subjectId, dsId, Set.of(), read, Set.of(), false);
            return new ValidatedPermission(row, null);
        }
        // 未注册的类型只有「授权 / 不授权」，与有效权限的计算口径一致
        if (connector.isEmpty() || !SQL_GROUP.equals(connector.get().toolGroup())) {
            if (!statements.isEmpty() || !read.isEmpty() || !write.isEmpty() || system) {
                throw ApiException.badRequest("数据源 " + code + " 只有授权与否，不能设置语句和库");
            }
            var row = new PermissionRow(type, subjectId, dsId, Set.of(), Set.of(), Set.of(), false);
            return new ValidatedPermission(row, null);
        }
        if (statements.isEmpty()) {
            throw ApiException.badRequest("数据源 " + code + " 至少要允许一种语句");
        }
        boolean exact = connector.get().schemaCaseSensitive();
        boolean writes = statements.stream().anyMatch(DataPermission.WRITE_STATEMENTS::contains);
        Long requiredVersion = null;
        // 先判断是否基于过期配置扩权，再按当前允许的库做校验，旧页面才有机会刷新草稿。
        if (writes && connector.get().supportsWrite() && expandsWrite(stored, statements, write, unconditional, exact)) {
            requiredVersion = item.datasourceVersion();
            if (requiredVersion == null || requiredVersion < 1) {
                throw ApiException.badRequest("数据源 " + code + " 扩大写权限时必须提供正整数 datasourceVersion");
            }
            if (requiredVersion != source.version()) {
                throw ApiException.versionConflict(SOURCE_CONFLICT);
            }
        }
        Set<String> configured = connector.get().allowedSchemas(source.config());
        Set<String> allowed = SchemaNames.keys(configured, exact);
        Set<String> readKeys = SchemaNames.keys(read, exact);
        // 系统库只能通过「可查系统库」开放，不能写进库名单
        Set<String> systemNames = lower(connector.get().systemSchemas());
        if (lower(read).stream().anyMatch(systemNames::contains) || lower(write).stream().anyMatch(systemNames::contains)) {
            throw ApiException.badRequest("数据源 " + code + " 的系统库不能写进可查的库或可改的库，请用「可查系统库」开关");
        }
        if (system && !connector.get().systemSchemasReadable(source.config())) {
            throw ApiException.badRequest("数据源 " + code + " 未开启「允许查询系统库」，不能设置可查系统库");
        }
        // 可查的库必须在数据源允许的库里（数据源不限时不检查）
        if (!allowed.isEmpty() && !allowed.containsAll(readKeys)) {
            throw ApiException.badRequest("数据源 " + code + " 的可查的库超出了数据源允许访问的库");
        }
        if (writes) {
            if (!connector.get().supportsWrite()) {
                throw ApiException.badRequest("数据源 " + code + " 不支持写操作");
            }
            if (write.isEmpty()) {
                throw ApiException.badRequest("数据源 " + code + " 允许写类语句时必须指定可改的库");
            }
            // 可改的库是有效「可查的库」的子集：可查的库为空时按数据源允许的库算，两者都不限时不检查
            Set<String> readable = read.isEmpty() ? allowed : readKeys;
            if (!readable.isEmpty() && !readable.containsAll(SchemaNames.keys(write, exact))) {
                throw ApiException.badRequest("数据源 " + code + " 的可改的库必须在可查的库里");
            }
        } else if (!write.isEmpty()) {
            throw ApiException.badRequest("数据源 " + code + " 未允许写类语句，不能设置可改的库");
        }
        // 不带 WHERE 的开关只对 UPDATE、DELETE 有意义
        if (unconditional && !statements.contains("UPDATE") && !statements.contains("DELETE")) {
            throw ApiException.badRequest("数据源 " + code + " 没有 UPDATE 或 DELETE 权限时不能允许不带 WHERE");
        }
        var row = new PermissionRow(type, subjectId, dsId, statements, read, write, unconditional, system);
        return new ValidatedPermission(row, requiredVersion);
    }

    private static boolean expandsWrite(PermissionRow stored, Set<String> statements, Set<String> write,
                                        boolean unconditional, boolean exact) {
        return stored == null || unconditional && !stored.allowUnconditional()
                || statements.stream().anyMatch(s -> DataPermission.WRITE_STATEMENTS.contains(s)
                        && !stored.statements().contains(s))
                || !SchemaNames.keys(stored.writeSchemas(), exact).containsAll(SchemaNames.keys(write, exact));
    }

    // 语句关键字：去空白、转大写，只能取固定的 7 个
    private static Set<String> statements(List<String> raw, String code) {
        Set<String> out = new LinkedHashSet<>();
        for (String s : raw == null ? List.<String>of() : raw) {
            String k = s == null ? "" : s.trim().toUpperCase(Locale.ROOT);
            if (!STATEMENT_ORDER.contains(k)) {
                throw ApiException.badRequest("数据源 " + code + " 的语句只能是 " + String.join("、", STATEMENT_ORDER));
            }
            out.add(k);
        }
        return out;
    }

    // 库名（Redis 是 key 前缀）：去空白，不能为空、不能含逗号，拼起来不能超过列长
    private static Set<String> schemas(List<String> raw, String code, String noun) {
        Set<String> out = new LinkedHashSet<>();
        for (String s : raw == null ? List.<String>of() : raw) {
            String name = s == null ? "" : s.trim();
            if (name.isEmpty() || name.contains(",")) {
                throw ApiException.badRequest("数据源 " + code + " 的" + noun + "不能为空，也不能含逗号");
            }
            out.add(name);
        }
        if (String.join(",", out).length() > MAX_SCHEMAS_LENGTH) {
            throw ApiException.badRequest("数据源 " + code + " 的" + noun + "太多，合计不能超过 " + MAX_SCHEMAS_LENGTH + " 个字符");
        }
        return out;
    }

    // 拒绝系统库仍按宽泛的小写转换，不能用于判断允许名单。
    private static Set<String> lower(Set<String> names) {
        return names.stream().map(n -> n.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
    }

    // 权限行的对外形式：语句按读类在前排列，库名排序
    private static PermissionItem item(PermissionRow r) {
        return new PermissionItem(r.datasourceId(), STATEMENT_ORDER.stream().filter(r.statements()::contains).toList(),
                r.readSchemas().stream().sorted().toList(), r.writeSchemas().stream().sorted().toList(),
                r.allowUnconditional(), r.readSystemSchemas(), null);
    }
}
