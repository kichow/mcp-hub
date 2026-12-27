package com.mcphub.server.admin;

import com.mcphub.server.store.AdminLogRepository;
import com.mcphub.server.store.AdminRepository;
import com.mcphub.server.store.AdminRow;
import com.mcphub.server.store.TokenListRow;
import com.mcphub.server.store.TokenRepository;
import com.mcphub.server.store.TokenRow;
import com.mcphub.server.token.IssuedToken;
import com.mcphub.server.token.TokenService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 令牌管理接口。令牌原文只在创建时返回一次，其余接口、日志和操作记录都不含原文。
 * 成员只看得到、管得了关联到自己的令牌，别人的令牌按不存在返回 404；可见范围由 {@link RoleGuard} 给出。
 */
@RestController
@RequestMapping("/admin/api/tokens")
public class TokenController {

    private static final int MAX_USER = 64;
    private static final int MAX_REMARK = 512;
    // Host 头由客户端给出，只接受常见的主机名、IPv4/IPv6 与端口字符
    private static final Pattern HOST = Pattern.compile("^[A-Za-z0-9.\\-:\\[\\]]{1,255}$");

    /** 创建或修改令牌的请求；adminId 只在管理员创建令牌时生效，成员创建时一律关联到自己，修改时忽略。 */
    public record TokenRequest(String userName, Instant expiresAt, String remark, Long adminId, String revision) {
    }

    /** 改令牌关联账号的请求，adminId 为 null 表示取消关联。 */
    public record LinkRequest(Long adminId, String revision) {
    }

    /** 创建令牌的响应。 */
    public record CreatedToken(TokenRow token, String rawToken, Map<String, Object> clientConfig) {

        /**
         * 不输出令牌原文。
         */
        @Override
        public String toString() {
            return "CreatedToken[token=" + token + "]";
        }
    }

    private final TokenService tokenService;
    private final TokenRepository tokens;
    private final AdminRepository admins;
    private final AdminLogRepository adminLog;
    // 变更与操作日志放在同一事务
    private final TransactionTemplate tx;

    public TokenController(TokenService tokenService, TokenRepository tokens, AdminRepository admins,
                           AdminLogRepository adminLog, TransactionTemplate tx) {
        this.tokenService = tokenService;
        this.tokens = tokens;
        this.admins = admins;
        this.adminLog = adminLog;
        this.tx = tx;
    }

    /**
     * 令牌列表：管理员看全部，成员只看关联到自己的；每项带关联账号的显示名。
     */
    @GetMapping
    List<TokenListRow> list(@RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        return tokens.findAllWithGrantCount(RoleGuard.ownerScope(admin));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    CreatedToken create(@RequestBody TokenRequest req, HttpServletRequest request,
                        @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        String user = checkUser(req.userName());
        String remark = checkRemark(req.remark());
        if (req.expiresAt() != null && !req.expiresAt().isAfter(Instant.now())) {
            throw ApiException.badRequest("过期时间必须晚于当前时间");
        }
        // 成员只能给自己发令牌，请求体里的 adminId 忽略；管理员可以选关联账号，也可以不选
        Long owner = RoleGuard.isAdmin(admin) ? req.adminId() : Long.valueOf(admin.id());
        if (owner != null && RoleGuard.isAdmin(admin)) {
            requireActiveAccount(owner);
        }
        IssuedToken issued = tx.execute(status -> {
            IssuedToken t = tokenService.issue(user, req.expiresAt(), remark, owner);
            // 操作日志只记前缀，不记原文
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("userName", user);
            detail.put("tokenPrefix", t.prefix());
            detail.put("expiresAt", req.expiresAt());
            detail.put("remark", remark);
            detail.put("adminId", owner);
            adminLog.insert(admin.id(), admin.operatorName(), "TOKEN_CREATE", "TOKEN", t.id(), detail);
            return t;
        });
        TokenRow row = tokens.findById(issued.id()).orElseThrow();
        return new CreatedToken(row, issued.rawToken(), clientConfig(request, issued.rawToken()));
    }

    @PutMapping("/{id}")
    TokenRow update(@PathVariable long id, @RequestBody TokenRequest req,
                    @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        return tx.execute(status -> {
            TokenRow old = lock(id, admin, req.revision());
            String user = checkUser(req.userName());
            String remark = checkRemark(req.remark());
            Map<String, Object> detail = new LinkedHashMap<>();
            diff(detail, "userName", old.userName(), user);
            diff(detail, "expiresAt", old.expiresAt(), req.expiresAt());
            diff(detail, "remark", old.remark(), remark);
            tokens.update(id, user, req.expiresAt(), remark);
            adminLog.insert(admin.id(), admin.operatorName(), "TOKEN_UPDATE", "TOKEN", id, detail);
            return tokens.findById(id).orElseThrow();
        });
    }

    @PostMapping("/{id}/enable")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void enable(@PathVariable long id, @RequestParam(required = false) String revision,
                @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        setEnabled(id, true, revision, admin);
    }

    @PostMapping("/{id}/disable")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void disable(@PathVariable long id, @RequestParam(required = false) String revision,
                 @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        setEnabled(id, false, revision, admin);
    }

    /**
     * 改令牌关联的账号或取消关联，只有管理员能调用（由过滤器拦）。令牌自己的权限行随之删除。
     * 目标与当前关联相同时什么都不做：不删权限、不加版本号、不记日志。
     *
     * @param id    令牌主键
     * @param req   目标账号，为 null 表示取消关联
     * @param admin 当前管理员
     */
    @PutMapping("/{id}/admin")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void link(@PathVariable long id, @RequestBody LinkRequest req,
              @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        tx.executeWithoutResult(status -> {
            TokenRow t = lock(id, admin, req.revision());
            // 关联没有变化：独立令牌再提交 null 不能清掉它配好的权限
            if (Objects.equals(t.adminId(), req.adminId())) {
                return;
            }
            if (req.adminId() != null) {
                requireActiveAccount(req.adminId());
            }
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("from", t.adminId());
            detail.put("to", req.adminId());
            tokens.setAdmin(id, req.adminId());
            adminLog.insert(admin.id(), admin.operatorName(), "TOKEN_LINK_ADMIN", "TOKEN", id, detail);
        });
    }

    private void setEnabled(long id, boolean enabled, String revision, AdminRow admin) {
        tx.executeWithoutResult(status -> {
            TokenRow t = lock(id, admin, revision);
            tokens.setEnabled(id, enabled);
            adminLog.insert(admin.id(), admin.operatorName(), enabled ? "TOKEN_ENABLE" : "TOKEN_DISABLE", "TOKEN", id,
                    Map.of("userName", t.userName()));
        });
    }

    // 令牌不存在，或成员查看别人的令牌：一律 404，不暴露令牌是否存在
    private TokenRow lock(long id, AdminRow admin, String revision) {
        var token = tokens.lockForUpdate(id).filter(t -> RoleGuard.canSeeToken(admin, t.adminId()))
                .orElseThrow(() -> ApiException.notFound("令牌不存在"));
        // 兼容尚未提交 revision 的客户端。先核对归属，再向有权编辑的人提示冲突。
        if (revision != null && !revision.equals(token.revision())) {
            throw ApiException.versionConflict("令牌已被他人修改，请刷新后重试");
        }
        return token;
    }

    // 要关联的账号必须存在且是 ACTIVE
    private void requireActiveAccount(long adminId) {
        if (admins.findById(adminId).filter(AdminRow::active).isEmpty()) {
            throw ApiException.badRequest("要关联的账号不存在或不是已启用状态");
        }
    }

    private static String checkUser(String userName) {
        if (userName == null || userName.isBlank()) {
            throw ApiException.badRequest("使用者姓名不能为空");
        }
        if (userName.trim().length() > MAX_USER) {
            throw ApiException.badRequest("使用者姓名不能超过 " + MAX_USER + " 个字符");
        }
        return userName.trim();
    }

    private static String checkRemark(String remark) {
        if (remark != null && remark.length() > MAX_REMARK) {
            throw ApiException.badRequest("备注不能超过 " + MAX_REMARK + " 个字符");
        }
        return remark == null || remark.isBlank() ? null : remark;
    }

    private static void diff(Map<String, Object> out, String key, Object from, Object to) {
        if (!Objects.equals(from, to)) {
            Map<String, Object> change = new LinkedHashMap<>();
            change.put("from", from);
            change.put("to", to);
            out.put(key, change);
        }
    }

    /**
     * 客户端接入配置片段：地址用请求的协议和 Host 拼出，令牌已填好。
     */
    private static Map<String, Object> clientConfig(HttpServletRequest request, String rawToken) {
        String host = request.getHeader("Host");
        if (host == null || !HOST.matcher(host).matches()) {
            host = request.getServerName() + ":" + request.getServerPort();
        }
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("type", "http");
        server.put("url", AdminAuthController.scheme(request) + "://" + host + "/mcp");
        server.put("headers", Map.of("Authorization", "Bearer " + rawToken));
        return Map.of("mcpServers", Map.of("mcp-hub", server));
    }
}
