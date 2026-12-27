package com.mcphub.server.admin;

import com.mcphub.server.feishu.FeishuUser;
import com.mcphub.server.store.AdminLogRepository;
import com.mcphub.server.store.AdminRepository;
import com.mcphub.server.store.AdminRole;
import com.mcphub.server.store.AdminRow;
import com.mcphub.server.store.AdminStatus;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 账号管理：审批、拒绝、停用、启用、改角色，以及飞书扫码的申请、登录、绑定和解绑。
 * 除 loginOrApply 外，每个方法在一个事务里完成检查、改动和写操作日志。
 */
@Service
public class AccountService {

    private static final String TARGET_TYPE = "ADMIN";
    private static final String SELF = "不能修改自己的账号";
    private static final String STALE = "账号状态已变化，请刷新后重试";
    private static final String LAST_ADMIN = "至少要保留一个能用密码登录的管理员";
    // 同一时间最多保留的待审批申请数
    static final int PENDING_CAP = 50;
    // 飞书姓名、头像地址的列长度（按字符计）
    static final int MAX_NAME = 64;
    static final int MAX_AVATAR = 512;
    // 飞书申请账号登录名的前缀，后面接 union_id 的 SHA-256 前 10 位十六进制
    private static final String APPLICANT_PREFIX = "feishu-";
    // 绑定失败的细分编码和提示
    static final String BIND_CONFLICT = "bind_conflict";
    static final String BIND_EXPIRED = "bind_expired";
    private static final String BIND_CONFLICT_MESSAGE = "这个飞书账号已绑定其他账号或已提交申请";
    private static final String BIND_EXPIRED_MESSAGE = "绑定已失效，请重新登录后再绑定";

    /** 飞书扫码登录的结果。 */
    public enum FeishuOutcome {
        /** 已通过的账号，可以签发登录 Cookie。 */
        LOGGED_IN,
        /** 首次扫码，已提交申请。 */
        APPLIED,
        /** 申请正在审批中。 */
        PENDING,
        /** 申请未通过。 */
        REJECTED,
        /** 账号已停用。 */
        DISABLED,
        /** 待审批的申请已达上限，没有新建申请。 */
        PENDING_FULL
    }

    /**
     * 飞书扫码登录的结果和登录的账号。
     *
     * @param outcome  结果
     * @param loggedIn 结果为 LOGGED_IN 时是登录的账号（已刷新飞书姓名和头像），其他结果为 null
     */
    public record FeishuResult(FeishuOutcome outcome, AdminRow loggedIn) {
    }

    private final AdminRepository admins;
    private final AdminLogRepository adminLog;
    private final TransactionTemplate tx;

    public AccountService(AdminRepository admins, AdminLogRepository adminLog, TransactionTemplate tx) {
        this.admins = admins;
        this.adminLog = adminLog;
        this.tx = tx;
    }

    /** 全部账号，待审批的在前。 */
    public List<AdminRow> list() {
        return admins.listAll();
    }

    /** 待审批或已拒绝的账号改为已通过，角色保持成员。 */
    @Transactional
    public void approve(AdminRow actor, long id) {
        AdminRow target = load(actor, id);
        if (target.status() != AdminStatus.PENDING && target.status() != AdminStatus.REJECTED) {
            throw ApiException.conflict(STALE);
        }
        transition(actor, target, AdminStatus.ACTIVE, "ADMIN_APPROVE");
    }

    /** 只能拒绝待审批的账号。 */
    @Transactional
    public void reject(AdminRow actor, long id) {
        AdminRow target = load(actor, id);
        if (target.status() != AdminStatus.PENDING) {
            throw ApiException.conflict(STALE);
        }
        transition(actor, target, AdminStatus.REJECTED, "ADMIN_REJECT");
    }

    /** 停用已通过的账号。 */
    @Transactional
    public void disable(AdminRow actor, long id) {
        AdminRow target = load(actor, id);
        if (target.status() != AdminStatus.ACTIVE) {
            throw ApiException.conflict(STALE);
        }
        guardLastPasswordAdmin(target);
        transition(actor, target, AdminStatus.DISABLED, "ADMIN_DISABLE");
    }

    /** 启用已停用的账号。 */
    @Transactional
    public void enable(AdminRow actor, long id) {
        AdminRow target = load(actor, id);
        if (target.status() != AdminStatus.DISABLED) {
            throw ApiException.conflict(STALE);
        }
        transition(actor, target, AdminStatus.ACTIVE, "ADMIN_ENABLE");
    }

    /** 改已通过账号的角色；角色没有变化时什么也不做。 */
    @Transactional
    public void changeRole(AdminRow actor, long id, AdminRole role) {
        AdminRow target = load(actor, id);
        if (target.status() != AdminStatus.ACTIVE) {
            throw ApiException.conflict(STALE);
        }
        if (target.role() == role) {
            return;
        }
        if (role != AdminRole.ADMIN) {
            guardLastPasswordAdmin(target);
        }
        if (!admins.updateRole(id, role)) {
            throw ApiException.conflict(STALE);
        }
        adminLog.insert(actor.id(), actor.operatorName(), "ADMIN_ROLE_CHANGE", TARGET_TYPE, id,
                Map.of("from", target.role().name(), "to", role.name()));
    }

    /** 读出目标账号：不存在返回 404，是自己返回 409。 */
    private AdminRow load(AdminRow actor, long id) {
        if (actor.id() == id) {
            throw ApiException.conflict(SELF);
        }
        return admins.findById(id).orElseThrow(() -> ApiException.notFound("账号不存在"));
    }

    private void transition(AdminRow actor, AdminRow target, AdminStatus to, String action) {
        if (!admins.updateStatus(target.id(), target.status(), to)) {
            throw ApiException.conflict(STALE);
        }
        adminLog.insert(actor.id(), actor.operatorName(), action, TARGET_TYPE, target.id(),
                Map.of("from", target.status().name(), "to", to.name()));
    }

    /** 先加锁再判断：目标在锁定的「已通过、有密码的管理员」里且只剩它一个时，拒绝减少，409。 */
    private void guardLastPasswordAdmin(AdminRow target) {
        List<Long> locked = admins.lockActivePasswordAdmins();
        if (locked.contains(target.id()) && locked.size() == 1) {
            throw ApiException.conflict(LAST_ADMIN);
        }
    }

    /**
     * 飞书扫码登录：已通过的账号刷新姓名和头像后登录；待审批、已拒绝、已停用的返回对应结果；
     * 没有账号时新建待审批申请（待审批已满 50 个时不建）。
     * 不整体包在一个事务里：两个标签页几乎同时首次扫码时，后插入的一方撞唯一键后要重新查到另一方已提交的申请。
     *
     * @param user     飞书用户，union_id 非空
     * @param clientIp 客户端 IP，写进操作日志
     * @return 结果
     */
    public FeishuResult loginOrApply(FeishuUser user, String clientIp) {
        String name = truncate(user.name(), MAX_NAME);
        String avatar = truncate(user.avatarUrl(), MAX_AVATAR);
        Optional<AdminRow> existing = admins.findByFeishuUnionId(user.unionId());
        if (existing.isPresent()) {
            return scanned(existing.get(), name, avatar, clientIp);
        }
        // 软上限：先计数再插入，并发首次扫码时可能略超 50 个，只为防止刷申请，不需要精确
        if (admins.countPending() >= PENDING_CAP) {
            return new FeishuResult(FeishuOutcome.PENDING_FULL, null);
        }
        String username = applicantUsername(user.unionId());
        try {
            tx.executeWithoutResult(status -> {
                long id = admins.insertApplicant(username, user.unionId(), name, avatar, Instant.now());
                // 操作人为申请人自己
                adminLog.insert(id, AdminRow.operatorName(id, username, name), "ADMIN_APPLY", TARGET_TYPE, id,
                        Map.of("clientIp", clientIp));
            });
            return new FeishuResult(FeishuOutcome.APPLIED, null);
        } catch (DuplicateKeyException e) {
            // 另一个请求已建好同一个人的申请：重新查询，按查到的状态处理
            AdminRow row = admins.findByFeishuUnionId(user.unionId())
                    .orElseThrow(() -> new IllegalStateException("飞书申请账号的登录名冲突"));
            return scanned(row, name, avatar, clientIp);
        }
    }

    /**
     * 把飞书绑定到有密码的账号。这个 union_id 属于待审批或已拒绝的申请时，删掉申请后再绑定（接管）。
     *
     * @param adminId 发起绑定的账号，来自 state Cookie
     * @param epoch   发起绑定时的登录态版本
     * @param user    飞书用户，union_id 非空
     * @throws ApiException 409：union_id 属于其他已通过或已停用的账号时编码 bind_conflict；
     *                      账号已不是已通过、登录态版本已变、没有密码或已绑定时编码 bind_expired
     */
    @Transactional
    public void bind(long adminId, long epoch, FeishuUser user) {
        AdminRow admin = admins.findById(adminId)
                .filter(a -> a.active() && a.sessionEpoch() == epoch && a.hasPassword() && !a.feishuBound())
                .orElseThrow(AccountService::bindExpired);
        Long replaced = null;
        Optional<AdminRow> holder = admins.findByFeishuUnionId(user.unionId());
        if (holder.isPresent()) {
            AdminRow h = holder.get();
            boolean applicant = (h.status() == AdminStatus.PENDING || h.status() == AdminStatus.REJECTED)
                    && !h.hasPassword();
            // 删除带条件：期间申请被通过时删不掉，按冲突处理
            if (!applicant || !admins.deleteApplicant(h.id())) {
                throw bindConflict();
            }
            replaced = h.id();
        }
        boolean bound;
        try {
            bound = admins.bindFeishu(adminId, epoch, user.unionId(), truncate(user.name(), MAX_NAME),
                    truncate(user.avatarUrl(), MAX_AVATAR));
        } catch (DuplicateKeyException e) {
            // 查询之后有人用同一个飞书账号提交了申请或完成了绑定
            throw bindConflict();
        }
        if (!bound) {
            throw bindExpired();
        }
        adminLog.insert(admin.id(), admin.operatorName(), "ADMIN_FEISHU_BIND", TARGET_TYPE, admin.id(),
                replaced == null ? null : Map.of("replacedApplicantId", replaced));
    }

    /**
     * 解绑自己的飞书，只限有密码且已绑定的账号；登录态版本不变，当前会话继续有效。
     *
     * @param actor 当前登录的账号
     */
    @Transactional
    public void unbind(AdminRow actor) {
        if (!actor.hasPassword()) {
            throw ApiException.conflict("没有密码的账号不能解绑飞书");
        }
        if (!actor.feishuBound() || !admins.unbindFeishu(actor.id())) {
            throw ApiException.conflict("当前账号没有绑定飞书");
        }
        adminLog.insert(actor.id(), actor.operatorName(), "ADMIN_FEISHU_UNBIND", TARGET_TYPE, actor.id(), null);
    }

    /**
     * 已有账号的扫码结果；已通过的账号刷新飞书姓名和头像并写登录日志。
     * 飞书这次返回的姓名或头像为空时保留库里的旧值，不覆盖成空。
     */
    private FeishuResult scanned(AdminRow row, String name, String avatar, String clientIp) {
        return switch (row.status()) {
            case ACTIVE -> {
                String newName = name != null ? name : row.feishuName();
                String newAvatar = avatar != null ? avatar : row.feishuAvatar();
                AdminRow refreshed = new AdminRow(row.id(), row.username(), row.passwordHash(), row.role(),
                        row.status(), row.sessionEpoch(), row.feishuUnionId(), newName, newAvatar, row.appliedAt());
                tx.executeWithoutResult(status -> {
                    admins.refreshFeishuProfile(row.id(), newName, newAvatar);
                    adminLog.insert(row.id(), refreshed.operatorName(), "ADMIN_FEISHU_LOGIN", TARGET_TYPE, row.id(),
                            Map.of("clientIp", clientIp));
                });
                yield new FeishuResult(FeishuOutcome.LOGGED_IN, refreshed);
            }
            case PENDING -> new FeishuResult(FeishuOutcome.PENDING, null);
            case REJECTED -> new FeishuResult(FeishuOutcome.REJECTED, null);
            case DISABLED -> new FeishuResult(FeishuOutcome.DISABLED, null);
        };
    }

    /** 飞书申请账号的登录名：feishu- 加 union_id 的 SHA-256 前 10 位十六进制。 */
    static String applicantUsername(String unionId) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(unionId.getBytes(StandardCharsets.UTF_8));
            return APPLICANT_PREFIX + HexFormat.of().formatHex(d).substring(0, 10);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("缺少 SHA-256", e);
        }
    }

    /** 按 code point 截断到 max 个字符，不切开代理对；空白返回 null。 */
    static String truncate(String s, int max) {
        if (s == null || s.isBlank()) {
            return null;
        }
        if (s.codePointCount(0, s.length()) <= max) {
            return s;
        }
        return s.substring(0, s.offsetByCodePoints(0, max));
    }

    private static ApiException bindConflict() {
        return ApiException.conflict(BIND_CONFLICT_MESSAGE, BIND_CONFLICT);
    }

    private static ApiException bindExpired() {
        return ApiException.conflict(BIND_EXPIRED_MESSAGE, BIND_EXPIRED);
    }
}
