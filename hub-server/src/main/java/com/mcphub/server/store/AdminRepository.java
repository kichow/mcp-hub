package com.mcphub.server.store;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/**
 * 管理员账号存取。
 */
@Repository
public class AdminRepository {

    private static final RowMapper<AdminRow> ROW = (rs, n) -> new AdminRow(rs.getLong("id"),
            rs.getString("username"), rs.getString("password_hash"),
            AdminRole.valueOf(rs.getString("role")), AdminStatus.valueOf(rs.getString("status")),
            rs.getLong("session_epoch"), rs.getString("feishu_union_id"), rs.getString("feishu_name"),
            rs.getString("feishu_avatar"), rs.getObject("applied_at", LocalDateTime.class) == null ? null
            : rs.getObject("applied_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
    private static final String COLUMNS = "id, username, password_hash, role, status, session_epoch, "
            + "feishu_union_id, feishu_name, feishu_avatar, applied_at";

    private final JdbcClient jdbc;

    public AdminRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<AdminRow> findByUsername(String u) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM hub_admin WHERE username = ?")
                .param(u).query(ROW).optional();
    }

    public Optional<AdminRow> findById(long id) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM hub_admin WHERE id = ?")
                .param(id).query(ROW).optional();
    }

    public long count() {
        return jdbc.sql("SELECT COUNT(*) FROM hub_admin").query(Long.class).single();
    }

    /**
     * 登录态版本加一，该管理员已签发的全部 Cookie 随即失效。
     *
     * @param id 管理员主键
     */
    public void bumpSessionEpoch(long id) {
        jdbc.sql("UPDATE hub_admin SET session_epoch = session_epoch + 1 WHERE id = ?").param(id).update();
    }

    /**
     * 修改密码并把登录态版本加一，该管理员已签发的全部 Cookie 随即失效。
     * 只在登录态版本仍是 expectedEpoch 时生效，期间已退出登录或被别处改过密码则不改。
     *
     * @param id            管理员主键
     * @param expectedEpoch 当前请求 Cookie 里的登录态版本
     * @param passwordHash  新密码的 bcrypt 摘要
     * @return 是否改成功
     */
    public boolean changePassword(long id, long expectedEpoch, String passwordHash) {
        return jdbc.sql("UPDATE hub_admin SET password_hash = ?, session_epoch = session_epoch + 1 "
                        + "WHERE id = ? AND session_epoch = ?")
                .params(passwordHash, id, expectedEpoch).update() == 1;
    }

    /**
     * 设置了登录密码的账号数，用于判断是否还需要创建初始管理员。
     */
    public long countWithPassword() {
        return jdbc.sql("SELECT COUNT(*) FROM hub_admin WHERE password_hash IS NOT NULL")
                .query(Long.class).single();
    }

    /**
     * 新增有密码的管理员，角色 ADMIN、状态 ACTIVE。
     */
    public long insert(String username, String passwordHash) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("INSERT INTO hub_admin (username, password_hash, role, status) VALUES (?, ?, 'ADMIN', 'ACTIVE')")
                .params(username, passwordHash).update(keys);
        return keys.getKey().longValue();
    }

    /**
     * 全部账号：待审批的排在最前，其余按 id 升序。
     */
    public List<AdminRow> listAll() {
        return jdbc.sql("SELECT " + COLUMNS + " FROM hub_admin ORDER BY (status = 'PENDING') DESC, id ASC")
                .query(ROW).list();
    }

    /**
     * 状态从 from 改为 to，登录态版本加一；账号当前状态不是 from 时不改。
     *
     * @return 是否改成功
     */
    public boolean updateStatus(long id, AdminStatus from, AdminStatus to) {
        return jdbc.sql("UPDATE hub_admin SET status = ?, session_epoch = session_epoch + 1 "
                        + "WHERE id = ? AND status = ?")
                .params(to.name(), id, from.name()).update() == 1;
    }

    /**
     * 改角色，登录态版本加一；只改已通过（ACTIVE）的账号。
     *
     * @return 是否改成功
     */
    public boolean updateRole(long id, AdminRole to) {
        return jdbc.sql("UPDATE hub_admin SET role = ?, session_epoch = session_epoch + 1 "
                        + "WHERE id = ? AND status = 'ACTIVE'")
                .params(to.name(), id).update() == 1;
    }

    /**
     * 加锁读出所有已通过、能用密码登录的管理员，必须在事务里调用，用来串行化「减少密码管理员」的操作。
     */
    public List<Long> lockActivePasswordAdmins() {
        return jdbc.sql("SELECT id FROM hub_admin WHERE role = 'ADMIN' AND status = 'ACTIVE' "
                        + "AND password_hash IS NOT NULL FOR UPDATE")
                .query(Long.class).list();
    }

    /**
     * 按飞书 union_id 查账号。
     */
    public Optional<AdminRow> findByFeishuUnionId(String unionId) {
        return jdbc.sql("SELECT " + COLUMNS + " FROM hub_admin WHERE feishu_union_id = ?")
                .param(unionId).query(ROW).optional();
    }

    /**
     * 待审批的账号数。
     */
    public long countPending() {
        return jdbc.sql("SELECT COUNT(*) FROM hub_admin WHERE status = 'PENDING'").query(Long.class).single();
    }

    /**
     * 新增飞书申请账号：角色 MEMBER、状态 PENDING、没有密码。union_id 已存在时抛 DuplicateKeyException。
     *
     * @return 新账号主键
     */
    public long insertApplicant(String username, String unionId, String name, String avatar, Instant appliedAt) {
        var keys = new GeneratedKeyHolder();
        jdbc.sql("INSERT INTO hub_admin (username, password_hash, role, status, feishu_union_id, feishu_name, "
                        + "feishu_avatar, applied_at) VALUES (?, NULL, 'MEMBER', 'PENDING', ?, ?, ?, ?)")
                .params(username, unionId, name, avatar, Times.toDb(appliedAt)).update(keys);
        return keys.getKey().longValue();
    }

    /**
     * 刷新飞书姓名和头像；传入 null 的字段保留原值。
     */
    public void refreshFeishuProfile(long id, String name, String avatar) {
        jdbc.sql("UPDATE hub_admin SET feishu_name = COALESCE(?, feishu_name), "
                        + "feishu_avatar = COALESCE(?, feishu_avatar) WHERE id = ?")
                .params(name, avatar, id).update();
    }

    /**
     * 把飞书绑定到账号：只在账号已通过、有密码、还没绑定、登录态版本仍是 expectedEpoch 时生效。
     * union_id 已被其他账号占用时抛 DuplicateKeyException。
     *
     * @return 是否绑定成功
     */
    public boolean bindFeishu(long id, long expectedEpoch, String unionId, String name, String avatar) {
        return jdbc.sql("UPDATE hub_admin SET feishu_union_id = ?, feishu_name = ?, feishu_avatar = ? "
                        + "WHERE id = ? AND status = 'ACTIVE' AND password_hash IS NOT NULL "
                        + "AND feishu_union_id IS NULL AND session_epoch = ?")
                .params(unionId, name, avatar, id, expectedEpoch).update() == 1;
    }

    /**
     * 解绑飞书：清空 union_id、姓名和头像，只对有密码的账号生效，登录态版本不变。
     *
     * @return 是否解绑成功
     */
    public boolean unbindFeishu(long id) {
        return jdbc.sql("UPDATE hub_admin SET feishu_union_id = NULL, feishu_name = NULL, feishu_avatar = NULL "
                        + "WHERE id = ? AND password_hash IS NOT NULL AND feishu_union_id IS NOT NULL")
                .param(id).update() == 1;
    }

    /**
     * 删除飞书申请记录：只删待审批或已拒绝、且没有密码的账号。
     *
     * @return 是否删除
     */
    public boolean deleteApplicant(long id) {
        return jdbc.sql("DELETE FROM hub_admin WHERE id = ? AND status IN ('PENDING', 'REJECTED') "
                        + "AND password_hash IS NULL")
                .param(id).update() == 1;
    }
}
