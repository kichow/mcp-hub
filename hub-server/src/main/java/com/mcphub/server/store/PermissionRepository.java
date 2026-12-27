package com.mcphub.server.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * 数据权限存取：后台账号或独立令牌在各数据源上的权限行，以及主体的权限版本号。
 */
@Repository
public class PermissionRepository {

    private static final Logger LOG = LoggerFactory.getLogger(PermissionRepository.class);
    // 允许的语句关键字，按保存时的先后顺序排列：读类在前，写类在后
    private static final List<String> KEYWORDS = List.of("SELECT", "SHOW", "DESCRIBE", "EXPLAIN", "INSERT", "UPDATE",
            "DELETE");
    private static final List<String> COLUMN_NAMES = List.of("subject_type", "subject_id", "datasource_id",
            "statements", "read_schemas", "write_schemas", "allow_unconditional", "read_system_schemas");
    private static final String COLUMNS = String.join(", ", COLUMN_NAMES);
    private static final String INSERT_ROW = "(" + String.join(",", Collections.nCopies(COLUMN_NAMES.size(), "?")) + ")";
    private static final int INSERT_BATCH = 100;

    private final JdbcClient jdbc;

    public PermissionRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 主体的全部有效权限行，按数据源 ID 升序；含无法识别的语句关键字的行不返回。
     *
     * @param type 主体类型
     * @param id   主体 ID
     * @return 权限行
     */
    public List<PermissionRow> list(SubjectType type, long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM hub_permission WHERE subject_type = ? AND subject_id = ? "
                        + "ORDER BY datasource_id")
                .params(type.name(), id).query((rs, n) -> map(type, rs)).list().stream()
                .filter(Objects::nonNull).toList();
    }

    /** 查询指定数据源的权限，使用与整表读取相同的无效行过滤规则。 */
    public List<PermissionRow> listFor(SubjectType type, long id, List<Long> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.sql("SELECT " + COLUMNS + " FROM hub_permission WHERE subject_type = :type AND subject_id = :id "
                        + "AND datasource_id IN (:ids)")
                .param("type", type.name()).param("id", id).param("ids", ids)
                .query((rs, n) -> map(type, rs)).list().stream().filter(Objects::nonNull).toList();
    }

    /**
     * 主体在某个数据源上的权限行；没有行或行无效时为空。
     *
     * @param type         主体类型
     * @param id           主体 ID
     * @param datasourceId 数据源 ID
     * @return 权限行
     */
    public Optional<PermissionRow> find(SubjectType type, long id, long datasourceId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM hub_permission WHERE subject_type = ? AND subject_id = ? "
                        + "AND datasource_id = ?")
                .params(type.name(), id, datasourceId).query((rs, n) -> map(type, rs)).list().stream()
                .filter(Objects::nonNull).findFirst();
    }

    /**
     * 主体有有效权限的数据源 ID，与 {@link #list} 口径一致。
     *
     * @param type 主体类型
     * @param id   主体 ID
     * @return 数据源 ID 集合
     */
    public Set<Long> datasourceIds(SubjectType type, long id) {
        return list(type, id).stream().map(PermissionRow::datasourceId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    /**
     * 是否有任何主体在这个数据源上被允许写类语句（不论行是否生效），测试连接据此决定还要不要提示账号有写权限。
     *
     * @param datasourceId 数据源 ID
     * @return 有时为 true
     */
    public boolean anyWrite(long datasourceId) {
        return jdbc.sql("SELECT COUNT(*) FROM hub_permission WHERE datasource_id = ? "
                        + "AND (FIND_IN_SET('INSERT', statements) > 0 OR FIND_IN_SET('UPDATE', statements) > 0 "
                        + "OR FIND_IN_SET('DELETE', statements) > 0)")
                .param(datasourceId).query(Long.class).single() > 0;
    }

    /**
     * 整体替换主体的权限，删除与插入在同一事务内。
     *
     * @param type 主体类型
     * @param id   主体 ID
     * @param rows 新的权限行，主体必须与 type、id 一致
     * @throws IllegalArgumentException 行的主体不一致、语句关键字不认识或库名含逗号时
     */
    @Transactional
    public void replaceAll(SubjectType type, long id, List<PermissionRow> rows) {
        // 先整体校验并整理入库值，任何一行不合法都不改库。
        int width = COLUMN_NAMES.size();
        List<Object> values = new ArrayList<>(rows.size() * width);
        for (PermissionRow r : rows) {
            if (r.subjectType() != type || r.subjectId() != id) {
                throw new IllegalArgumentException("权限行的主体与要替换的主体不一致");
            }
            Collections.addAll(values, type.name(), id, r.datasourceId(), statementsColumn(r.statements()),
                    schemasColumn(r.readSchemas()), schemasColumn(r.writeSchemas()), r.allowUnconditional(),
                    r.readSystemSchemas());
        }
        deleteAll(type, id);
        // 用多行占位符，不依赖驱动是否开启批处理重写。所有批次仍在同一事务中。
        for (int from = 0; from < rows.size(); from += INSERT_BATCH) {
            int end = Math.min(from + INSERT_BATCH, rows.size());
            String marks = String.join(",", Collections.nCopies(end - from, INSERT_ROW));
            jdbc.sql("INSERT INTO hub_permission (" + COLUMNS + ") VALUES " + marks)
                    .params(values.subList(from * width, end * width)).update();
        }
    }

    /**
     * 删除主体的全部权限行。
     *
     * @param type 主体类型
     * @param id   主体 ID
     */
    public void deleteAll(SubjectType type, long id) {
        jdbc.sql("DELETE FROM hub_permission WHERE subject_type = ? AND subject_id = ?").params(type.name(), id)
                .update();
    }

    /**
     * 主体权限集合的版本号，存在账号表或令牌表上。
     *
     * @param type 主体类型
     * @param id   主体 ID
     * @return 版本号，主体不存在时为空
     */
    public Optional<Long> version(SubjectType type, long id) {
        return jdbc.sql("SELECT permission_version FROM " + table(type) + " WHERE id = ?").param(id)
                .query(Long.class).optional();
    }

    /**
     * 版本号仍是 expected 时加一，用作整体替换权限前的乐观锁。
     *
     * @param type     主体类型
     * @param id       主体 ID
     * @param expected 修改前读到的版本号
     * @return 版本匹配并已加一时为 true
     */
    public boolean bumpVersion(SubjectType type, long id, long expected) {
        return jdbc.sql("UPDATE " + table(type) + " SET permission_version = permission_version + 1 "
                        + "WHERE id = ? AND permission_version = ?")
                .params(id, expected).update() == 1;
    }

    // 版本号所在的表，表名只来自枚举，不拼接外部输入
    private static String table(SubjectType type) {
        return switch (type) {
            case ADMIN -> "hub_admin";
            case TOKEN -> "hub_token";
        };
    }

    // 读一行；主体类型用查询条件里的值，不解析列值（列按不区分大小写比较，存成小写的行也会查出来）；
    // 语句列含无法识别的关键字时整行按无效处理，返回 null 由调用方过滤，日志不带列值
    private static PermissionRow map(SubjectType type, ResultSet rs) throws SQLException {
        long subjectId = rs.getLong("subject_id");
        long datasourceId = rs.getLong("datasource_id");
        Set<String> statements = split(rs.getString("statements"), true);
        if (!KEYWORDS.containsAll(statements)) {
            LOG.warn("权限行含无法识别的语句关键字，按无权限处理：主体 {} {}，数据源 {}", type, subjectId, datasourceId);
            return null;
        }
        return new PermissionRow(type, subjectId, datasourceId, statements, split(rs.getString("read_schemas"), false),
                split(rs.getString("write_schemas"), false), rs.getBoolean("allow_unconditional"),
                rs.getBoolean("read_system_schemas"));
    }

    // 逗号分隔的列拆成集合：每项去掉两端空白，空项丢弃
    private static Set<String> split(String raw, boolean uppercase) {
        if (raw == null || raw.isEmpty()) {
            return Set.of();
        }
        Set<String> values = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String value = part.trim();
            if (!value.isEmpty()) {
                values.add(uppercase ? value.toUpperCase(Locale.ROOT) : value);
            }
        }
        return values;
    }

    // 语句列：按固定顺序拼成大写关键字，没有语句时存空
    private static String statementsColumn(Set<String> statements) {
        Set<String> upper = statements.stream().map(s -> s.trim().toUpperCase(Locale.ROOT)).collect(Collectors.toSet());
        if (!KEYWORDS.containsAll(upper)) {
            throw new IllegalArgumentException("不支持的语句关键字");
        }
        String joined = KEYWORDS.stream().filter(upper::contains).collect(Collectors.joining(","));
        return joined.isEmpty() ? null : joined;
    }

    // 库名列：去掉两端空白、丢弃空项后按名称排序拼接，没有库时存空；库名不能含逗号
    private static String schemasColumn(Set<String> schemas) {
        List<String> names = schemas.stream().map(String::trim).filter(s -> !s.isEmpty()).sorted().toList();
        if (names.stream().anyMatch(s -> s.contains(","))) {
            throw new IllegalArgumentException("库名不能含逗号");
        }
        return names.isEmpty() ? null : String.join(",", names);
    }
}
