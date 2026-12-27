package com.mcphub.server.store;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * 访问令牌存取，只保存摘要。
 */
@Repository
public class TokenRepository {

    // 编辑版本不包含令牌摘要及最后使用时间。关联账号会清除独立授权，因此授权版本也属于编辑依据。
    private static final String COLUMNS = "t.id, t.user_name, t.token_prefix, t.enabled, t.expires_at, t.last_used_at, "
            + "t.remark, t.created_at, t.admin_id, SHA2(JSON_ARRAY(t.id, t.user_name, t.enabled, t.expires_at, "
            + "t.remark, t.admin_id, t.permission_version), 256) AS revision";
    private static final RowMapper<TokenRow> ROW = (rs, n) -> new TokenRow(rs.getLong("id"),
            rs.getString("user_name"), rs.getString("token_prefix"), rs.getBoolean("enabled"),
            Times.read(rs, "expires_at"), Times.read(rs, "last_used_at"), rs.getString("remark"),
            Times.readTimestamp(rs, "created_at"), rs.getObject("admin_id", Long.class), rs.getString("revision"));

    private static final String OWNER_COLUMNS = "a.username, a.feishu_name, a.status AS admin_status, a.role AS admin_role";
    private static final String WITH_OWNER = " FROM hub_token t LEFT JOIN hub_admin a ON a.id = t.admin_id ";
    private static final Duration TOUCH_INTERVAL = Duration.ofMinutes(1);

    private static final RowMapper<TokenListRow> LIST_ROW = (rs, n) -> {
        var token = ROW.mapRow(rs, n);
        return new TokenListRow(token, rs.getLong("grant_count"),
                AdminRow.displayName(rs.getString("username"), rs.getString("feishu_name")),
                token.adminId() == null ? null : activeOwner(rs));
    };

    // 列表与鉴权共用账号判定。缺失的关联行、未知角色或大小写不符的状态都不能放行。
    private static boolean activeOwner(ResultSet rs) throws SQLException {
        String role = rs.getString("admin_role");
        return AdminStatus.ACTIVE.name().equals(rs.getString("admin_status"))
                && (AdminRole.ADMIN.name().equals(role) || AdminRole.MEMBER.name().equals(role));
    }

    private final JdbcClient jdbc;
    private final PermissionRepository permissions;

    public TokenRepository(JdbcClient jdbc, PermissionRepository permissions) {
        this.jdbc = jdbc;
        this.permissions = permissions;
    }

    /**
     * 新增令牌记录。
     *
     * @param userName  使用者姓名
     * @param prefix    令牌前缀
     * @param hash      令牌 SHA-256 十六进制摘要
     * @param expiresAt 过期时间，空表示不过期
     * @param remark    备注
     * @param adminId   关联的账号，为空表示独立令牌
     * @return 新主键
     */
    public long insert(String userName, String prefix, String hash, Instant expiresAt, String remark, Long adminId) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("INSERT INTO hub_token (user_name, token_prefix, token_hash, expires_at, remark, admin_id) "
                        + "VALUES (?, ?, ?, ?, ?, ?)")
                .params(userName, prefix, hash, Times.toDb(expiresAt), remark, adminId).update(keys);
        return keys.getKey().longValue();
    }

    /** 认证只读取调用者身份和使用时间，不读取账号密码摘要或计算编辑版本。 */
    public record ActiveToken(long id, String userName, Long adminId, String adminName, boolean touchDue) {}

    /**
     * 按摘要查找当前有效的令牌，在同一条查询里校验关联账号并取得审计用的操作人。
     *
     * @param hash 令牌摘要
     * @param now  当前时间
     * @return 有效令牌，否则为空
     */
    public Optional<ActiveToken> findActiveByHash(String hash, Instant now) {
        return jdbc.sql("SELECT t.id, t.user_name, t.admin_id, t.last_used_at, " + OWNER_COLUMNS + WITH_OWNER
                        + "WHERE t.token_hash = ? AND t.enabled = 1 AND (t.expires_at IS NULL OR t.expires_at > ?)")
                .params(hash, Times.toDb(now)).query((rs, n) -> {
                    Long owner = rs.getObject("admin_id", Long.class);
                    if (owner != null && !activeOwner(rs)) {
                        return null;
                    }
                    String name = owner == null ? null : AdminRow.operatorName(owner, rs.getString("username"),
                            rs.getString("feishu_name"));
                    Instant last = Times.read(rs, "last_used_at");
                    return new ActiveToken(rs.getLong("id"), rs.getString("user_name"), owner, name,
                            last == null || last.isBefore(now.minus(TOUCH_INTERVAL)));
                }).optional();
    }

    /**
     * 关联到某个后台账号的全部令牌。
     *
     * @param adminId 账号主键
     * @return 按主键倒序的令牌列表
     */
    public List<TokenRow> listByAdmin(long adminId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM hub_token t WHERE t.admin_id = ? ORDER BY t.id DESC").param(adminId)
                .query(ROW).list();
    }

    /**
     * 改令牌关联的账号，为空表示取消关联。令牌自己的权限行一并删除、权限版本号加一，与改关联在同一事务内：
     * 关联了账号的令牌按账号的权限执行，自己的行不再生效；取消关联后从没有权限开始重新配置。
     *
     * @param tokenId 令牌主键
     * @param adminId 账号主键，为空表示取消关联
     */
    @Transactional
    public void setAdmin(long tokenId, Long adminId) {
        jdbc.sql("UPDATE hub_token SET admin_id = ?, permission_version = permission_version + 1 WHERE id = ?")
                .params(adminId, tokenId).update();
        permissions.deleteAll(SubjectType.TOKEN, tokenId);
    }

    public List<TokenRow> findAll() {
        return jdbc.sql("SELECT " + COLUMNS + " FROM hub_token t ORDER BY t.id DESC").query(ROW).list();
    }

    /**
     * 列出令牌及各自有权限的数据源数，一条聚合查询算出，不逐个令牌查询。
     * 关联了账号的令牌按账号的权限行计数，独立令牌按自己的权限行计数。
     *
     * @param adminId 只列关联到这个账号的令牌，为空表示全部
     * @return 按主键倒序的令牌列表，关联账号不存在时显示名为空
     */
    public List<TokenListRow> findAllWithGrantCount(Long adminId) {
        String select = "SELECT " + COLUMNS + ", " + OWNER_COLUMNS + ", ";
        if (adminId != null) {
            // 成员只有一个权限主体，子查询可直接按联合索引计数一次。
            return jdbc.sql(select + "(SELECT COUNT(*) FROM hub_permission "
                            + "WHERE subject_type = 'ADMIN' AND subject_id = ?) AS grant_count" + WITH_OWNER
                            + "WHERE t.admin_id = ? ORDER BY t.id DESC")
                    .params(adminId, adminId).query(LIST_ROW).list();
        }
        // 管理员查看全部令牌。先按主体汇总，避免同一账号的权限按关联令牌数成倍展开。
        return jdbc.sql(select + "COALESCE(p.n, 0) AS grant_count" + WITH_OWNER
                        + "LEFT JOIN (SELECT subject_type, subject_id, COUNT(*) AS n FROM hub_permission "
                        + "GROUP BY subject_type, subject_id) p "
                        + "ON p.subject_type = IF(t.admin_id IS NULL, 'TOKEN', 'ADMIN') "
                        + "AND p.subject_id = COALESCE(t.admin_id, t.id) ORDER BY t.id DESC")
                .query(LIST_ROW).list();
    }

    public Optional<TokenRow> findById(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM hub_token t WHERE t.id = ?").param(id).query(ROW).optional();
    }

    /** 编辑前在写事务内读取并锁定令牌，归属校验、修改和操作日志使用同一行。 */
    public Optional<TokenRow> lockForUpdate(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM hub_token t WHERE t.id = ? FOR UPDATE")
                .param(id).query(ROW).optional();
    }

    /**
     * 修改使用者、过期时间和备注。
     */
    public void update(long id, String userName, Instant expiresAt, String remark) {
        jdbc.sql("UPDATE hub_token SET user_name = ?, expires_at = ?, remark = ? WHERE id = ?")
                .params(userName, Times.toDb(expiresAt), remark, id).update();
    }

    public void setEnabled(long id, boolean enabled) {
        jdbc.sql("UPDATE hub_token SET enabled = ? WHERE id = ?").params(enabled, id).update();
    }

    /**
     * 记录最后使用时间，距上次不足一分钟时不写库。
     *
     * @param id  令牌主键
     * @param now 当前时间
     */
    public void touch(long id, Instant now) {
        jdbc.sql("UPDATE hub_token SET last_used_at = ? WHERE id = ? AND (last_used_at IS NULL OR last_used_at < ?)")
                .params(Times.toDb(now), id, Times.toDb(now.minus(TOUCH_INTERVAL))).update();
    }
}
