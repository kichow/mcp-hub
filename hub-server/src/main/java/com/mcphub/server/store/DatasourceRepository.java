package com.mcphub.server.store;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.server.crypto.SecretCipher;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * 数据源存取：普通配置和护栏存 JSON 列，敏感配置整体加密后存 secret_config（以数据源 id 为关联数据，见 {@link SecretCipher}）。
 */
@Repository
public class DatasourceRepository {

    private static final Logger LOG = LoggerFactory.getLogger(DatasourceRepository.class);
    private static final TypeReference<Map<String, String>> STR_MAP = new TypeReference<>() {
    };
    private static final String PLAIN_COLUMNS =
            "id, code, name, type, env, config, guard, enabled, remark, version";
    private static final String COLUMNS = PLAIN_COLUMNS + ", secret_config";
    private static final int REFRESH_BATCH = 100;
    // Java 的 Unicode 小写转换可能改变字符串长度，例如 İ 会变为 i 和组合附加符。
    private static final Pattern SIMPLE_KEYWORD = Pattern.compile("[\\p{ASCII}\\p{IsHan}]+");
    // 手工修复、密文迁移等可能不递增版本，时间戳也只有秒精度。用结构化值区分空值和字段边界。
    private static final String REVISION = "SHA2(JSON_ARRAY(version, code, name, type, env, remark, "
            + "config, guard IS NULL, guard, secret_config), 256)";

    private static final RowMapper<DatasourceRow> ROW = (rs, n) -> new DatasourceRow(rs.getLong("id"),
            rs.getString("code"), rs.getString("name"), rs.getString("type"), rs.getString("env"),
            rs.getString("config"), rs.getString("secret_config"), rs.getString("guard"), rs.getBoolean("enabled"),
            rs.getString("remark"), rs.getLong("version"));

    private static final String ADMIN_COLUMNS = COLUMNS + ", created_at, updated_at";

    /**
     * 管理端看到的一行：能正常读取时 loadError 为空；读不出来（配置 JSON 损坏、环境值非法等）时 def 是占位定义
     * （配置为空、密文视为无法解密，所以修复时要重填全部字段），loadError 说明原因，rawEnv 是库里的原值。
     *
     * @param def       数据源定义
     * @param rawEnv    库里 env 列的原值
     * @param loadError 读取失败的原因，正常时为空
     * @param createdAt 创建时间
     * @param updatedAt 最后修改时间
     */
    public record Stored(DatasourceDef def, String rawEnv, String loadError, Instant createdAt, Instant updatedAt) {
    }

    private Stored adminRow(ResultSet rs, int n) throws SQLException {
        return load(ROW.mapRow(rs, n), Times.readTimestamp(rs, "created_at"), Times.readTimestamp(rs, "updated_at"));
    }

    private final JdbcClient jdbc;
    private final JsonMapper mapper;
    private final SecretCipher cipher;
    // 每行只保留最近告警的版本号，修复后允许对再次损坏的同一版本告警。
    private final Map<Long, Long> warned = new ConcurrentHashMap<>();

    public DatasourceRepository(JdbcClient jdbc, JsonMapper mapper, SecretCipher cipher) {
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.cipher = cipher;
    }

    /** 启用行的变更标记与已成功加载的定义。标记也保留损坏行，以便修复后重新加载。 */
    public record Enabled(Map<Long, String> revisions, List<DatasourceDef> definitions) {
        public Enabled {
            revisions = Map.copyOf(revisions);
            definitions = List.copyOf(definitions);
        }
    }

    /** 在同一读快照下核对启用行，只取回并解密新增或变更的配置。没有变化时复用原快照。 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Enabled refreshEnabled(Enabled previous) {
        Map<Long, String> revisions = new HashMap<>();
        List<DatasourceDef> definitions = new ArrayList<>();
        if (previous.revisions().isEmpty()) {
            jdbc.sql("SELECT " + COLUMNS + ", " + REVISION + " AS revision FROM hub_datasource WHERE enabled = 1")
                    .query((rs, n) -> {
                        revisions.put(rs.getLong("id"), rs.getString("revision"));
                        return ROW.mapRow(rs, n);
                    }).list().forEach(row -> addEnabled(row, definitions));
            return new Enabled(revisions, definitions);
        }
        jdbc.sql("SELECT id, " + REVISION + " FROM hub_datasource WHERE enabled = 1")
                .query(rs -> {
                    while (rs.next()) {
                        revisions.put(rs.getLong(1), rs.getString(2));
                    }
                    return revisions;
                });
        if (previous.revisions().equals(revisions)) {
            return previous;
        }
        for (DatasourceDef d : previous.definitions()) {
            if (previous.revisions().get(d.id()).equals(revisions.get(d.id()))) {
                definitions.add(d);
            }
        }
        var changed = revisions.entrySet().stream()
                .filter(e -> !e.getValue().equals(previous.revisions().get(e.getKey())))
                .map(Map.Entry::getKey).toList();
        for (int from = 0; from < changed.size(); from += REFRESH_BATCH) {
            var ids = changed.subList(from, Math.min(from + REFRESH_BATCH, changed.size()));
            jdbc.sql("SELECT " + COLUMNS + " FROM hub_datasource WHERE enabled = 1 AND id IN (:ids)")
                    .param("ids", ids).query(ROW).list().forEach(row -> addEnabled(row, definitions));
        }
        return new Enabled(revisions, definitions);
    }

    private void addEnabled(DatasourceRow row, List<DatasourceDef> definitions) {
        var stored = load(row);
        if (stored.loadError() == null) {
            definitions.add(stored.def());
        }
    }

    /**
     * 查询全部能正常读取的数据源，读不出来的行跳过并告警；密文解密失败的行 secrets 为空且 secretsBroken=true。
     *
     * @return 数据源列表
     */
    public List<DatasourceDef> findAll() {
        return search(null, null, null).stream().filter(s -> s.loadError() == null).map(Stored::def).toList();
    }

    /**
     * 先筛选再解密，一次读出列表含时间戳。用 LOCATE 按字面搜索，百分号和下划线不作通配符。
     * 保留损坏行供管理端修复，最后按 Java 的匹配规则排除数据库排序规则引入的额外匹配。
     */
    public List<Stored> search(String type, Env env, String keyword) {
        StringBuilder sql = new StringBuilder("SELECT " + ADMIN_COLUMNS + " FROM hub_datasource WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (type != null) {
            sql.append(" AND type = ?");
            args.add(type);
        }
        if (env != null) {
            // TRIM 默认只处理普通空格，Env.of 还接受制表符等。精确匹配留给下面的 Java 校验。
            sql.append(" AND LOCATE(?, LOWER(env)) > 0");
            args.add(env.code());
        }
        if (keyword != null && SIMPLE_KEYWORD.matcher(keyword).matches()) {
            sql.append(" AND (LOCATE(?, LOWER(code)) > 0 OR LOCATE(?, LOWER(name)) > 0)");
            args.add(keyword);
            args.add(keyword);
        }
        return jdbc.sql(sql.append(" ORDER BY id").toString()).params(args).query((rs, n) -> {
            // 先按平台规则筛选，再解析 JSON 和解密。即使不能安全地使用数据库大小写转换也只解密命中行。
            if (type != null && !type.equals(rs.getString("type"))
                    || env != null && envOrNull(rs.getString("env")) != env
                    || keyword != null && !rs.getString("code").toLowerCase(Locale.ROOT).contains(keyword)
                    && !rs.getString("name").toLowerCase(Locale.ROOT).contains(keyword)) {
                return null;
            }
            return adminRow(rs, n);
        }).list().stream().filter(Objects::nonNull).toList();
    }

    /**
     * 按主键查询能正常读取的数据源。
     *
     * @param id 主键
     * @return 数据源，不存在或读不出来时为空
     */
    public Optional<DatasourceDef> findById(long id) {
        return findStored(id).filter(s -> s.loadError() == null).map(Stored::def);
    }

    /**
     * 按主键查询，包括读不出来的行（管理端查看和修复用）。
     *
     * @param id 主键
     * @return 数据源，不存在时为空
     */
    public Optional<Stored> findStored(long id) {
        return jdbc.sql("SELECT " + ADMIN_COLUMNS + " FROM hub_datasource WHERE id = ?").param(id)
                .query(this::adminRow).optional();
    }

    /** 只用于校验授权，不能作为打开连接的定义。 */
    public record PermissionSource(String code, String type, Map<String, String> config, long version) {}

    /** 批量读取授权范围，不查密文。沿用管理端对损坏行的处理。 */
    public Map<Long, PermissionSource> permissionSources(List<Long> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        var rows = jdbc.sql("SELECT " + PLAIN_COLUMNS
                        + ", NULL AS secret_config FROM hub_datasource WHERE id IN (:ids)")
                .param("ids", ids).query(ROW).list();
        Map<Long, PermissionSource> result = new LinkedHashMap<>();
        for (DatasourceRow row : rows) {
            var def = load(row).def();
            result.put(def.id(), new PermissionSource(def.code(), def.type(), def.config(), def.version()));
        }
        return result;
    }

    /** 授权事务内取当前版本。共享锁允许同时给其他主体授权，但配置更改必须等到事务结束。 */
    public Map<Long, Long> lockVersions(List<Long> ids) {
        return jdbc.sql("SELECT id, version FROM hub_datasource WHERE id IN (:ids) ORDER BY id FOR SHARE")
                .param("ids", ids).query(rs -> {
                    Map<Long, Long> versions = new HashMap<>();
                    while (rs.next()) {
                        versions.put(rs.getLong(1), rs.getLong(2));
                    }
                    return versions;
                });
    }

    /**
     * 新增数据源。密文以新主键为关联数据，所以先插入、拿到主键后再写密文，两步在同一事务。
     *
     * @param def 数据源定义，id 与 version 忽略
     * @return 新主键
     */
    @Transactional
    public long insert(DatasourceDef def) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("INSERT INTO hub_datasource (code, name, type, env, config, guard, enabled, remark) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)")
                .params(def.code(), def.name(), def.type(), def.env().code(), json(def.config()),
                        json(guardOrNone(def.guard())), def.enabled(), def.remark())
                .update(keys);
        long id = keys.getKey().longValue();
        String secret = encryptSecrets(id, def.secrets());
        if (secret != null) {
            jdbc.sql("UPDATE hub_datasource SET secret_config = ?, updated_at = updated_at WHERE id = ?")
                    .params(secret, id).update();
        }
        return id;
    }

    /**
     * 把旧格式的密文换成当前格式：只改 secret_config，不改版本号和修改时间（明文不变，句柄不必重开）。
     * 按原值比较后再更新，多实例同时执行也只会成功一次；解不开的行保持原样。
     *
     * @return 迁移的行数
     */
    public int migrateSecretFormat() {
        int migrated = 0;
        List<Map<String, Object>> rows = jdbc.sql("SELECT id, secret_config FROM hub_datasource "
                + "WHERE secret_config IS NOT NULL AND secret_config <> ''").query().listOfRows();
        for (Map<String, Object> row : rows) {
            long id = ((Number) row.get("id")).longValue();
            String text = (String) row.get("secret_config");
            if (cipher.isCurrentFormat(id, text)) {
                continue;
            }
            String plain;
            try {
                plain = cipher.decrypt(id, text);
            } catch (SecretCipher.DecryptException e) {
                continue;
            }
            migrated += jdbc.sql("UPDATE hub_datasource SET secret_config = ?, updated_at = updated_at "
                            + "WHERE id = ? AND secret_config = ?")
                    .params(cipher.encrypt(id, plain), id, text).update();
        }
        return migrated;
    }

    /**
     * 按版本号更新数据源（编码不可改、启停状态不在这里改），版本加一。
     *
     * @param def 数据源定义，version 为修改前读到的版本
     * @return 版本号仍匹配并已更新时为 true；已被他人修改（版本不符）或不存在时为 false
     */
    public boolean update(DatasourceDef def) {
        return jdbc.sql("UPDATE hub_datasource SET name = ?, type = ?, env = ?, config = ?, secret_config = ?, "
                        + "guard = ?, remark = ?, version = version + 1 WHERE id = ? AND version = ?")
                .params(def.name(), def.type(), def.env().code(), json(def.config()),
                        encryptSecrets(def.id(), def.secrets()), json(guardOrNone(def.guard())), def.remark(),
                        def.id(), def.version())
                .update() == 1;
    }

    /**
     * 仅当版本仍匹配时启停数据源并将版本加一。
     *
     * @param id      主键
     * @param enabled 是否启用
     * @param version 列表中看到的版本号
     * @return 是否更新成功
     */
    public boolean setEnabled(long id, boolean enabled, long version) {
        return jdbc.sql("UPDATE hub_datasource SET enabled = ?, version = version + 1 WHERE id = ? AND version = ?")
                .params(enabled, id, version).update() == 1;
    }

    /**
     * 判断编码是否已存在。
     *
     * @param code 数据源编码
     * @return 已存在返回 true
     */
    public boolean existsByCode(String code) {
        return jdbc.sql("SELECT COUNT(*) FROM hub_datasource WHERE code = ?").param(code)
                .query(Integer.class).single() > 0;
    }

    // 逐行读取：一行坏数据只影响自己，不让整个列表或刷新失败
    private Stored load(DatasourceRow r) {
        return load(r, null, null);
    }

    private Stored load(DatasourceRow r, Instant createdAt, Instant updatedAt) {
        try {
            var def = toDef(r);
            warned.remove(r.id());
            return new Stored(def, r.env(), null, createdAt, updatedAt);
        } catch (RuntimeException e) {
            if (!Objects.equals(warned.put(r.id(), r.version()), r.version())) {
                // 解析异常可能包含配置原文。
                LOG.warn("数据源 {}（id={}）的配置无法读取，已跳过（{}）", r.code(), r.id(), e.getClass().getSimpleName());
            }
            DatasourceDef placeholder = new DatasourceDef(r.id(), r.code(), r.name(), r.type(), envOrNull(r.env()),
                    r.remark(), Map.of(), Map.of(), GuardOverrides.none(), r.enabled(), true, r.version());
            return new Stored(placeholder, r.env(), "配置数据无法读取，请重新填写全部字段后保存", createdAt, updatedAt);
        }
    }

    private static Env envOrNull(String env) {
        try {
            return Env.of(env);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private DatasourceDef toDef(DatasourceRow r) {
        Map<String, String> secrets = Map.of();
        boolean broken = false;
        // 有密文才解密；失败只标记，不抛出，避免一行坏数据拖垮整个列表
        if (r.secretConfig() != null && !r.secretConfig().isEmpty()) {
            try {
                secrets = readMap(cipher.decrypt(r.id(), r.secretConfig()));
            } catch (RuntimeException e) {
                broken = true;
                LOG.warn("数据源 {} 的密文无法解密，已标记为 secretsBroken", r.code());
            }
        }
        return new DatasourceDef(r.id(), r.code(), r.name(), r.type(), Env.of(r.env()), r.remark(),
                readMap(r.config()), secrets, readGuard(r.guard()), r.enabled(), broken, r.version());
    }

    // 增量刷新会长期复用同一份定义。拒绝 JSON null 和空值字段，避免坏行进入快照。
    private Map<String, String> readMap(String json) {
        return Map.copyOf(mapper.readValue(json, STR_MAP));
    }

    private GuardOverrides readGuard(String json) {
        if (json == null) {
            return GuardOverrides.none();
        }
        var g = Objects.requireNonNull(mapper.readValue(json, GuardOverrides.class));
        if (g.extraMaskRules() == null) {
            return g;
        }
        return new GuardOverrides(g.defaultRows(), g.maxRows(), g.timeoutSeconds(), g.precheck(),
                g.fullScanThreshold(), g.masking(), List.copyOf(g.extraMaskRules()), g.maxAffectedRows());
    }

    private String encryptSecrets(long id, Map<String, String> secrets) {
        // 没有敏感配置时不存密文
        if (secrets == null || secrets.isEmpty()) {
            return null;
        }
        return cipher.encrypt(id, json(secrets));
    }

    private static GuardOverrides guardOrNone(GuardOverrides g) {
        return g == null ? GuardOverrides.none() : g;
    }

    private String json(Object o) {
        return mapper.writeValueAsString(o == null ? Map.of() : o);
    }
}
