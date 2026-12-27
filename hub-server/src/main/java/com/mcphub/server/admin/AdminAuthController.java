package com.mcphub.server.admin;

import com.mcphub.server.net.ClientIpResolver;
import com.mcphub.server.store.AdminLogRepository;
import com.mcphub.server.store.AdminRepository;
import com.mcphub.server.store.AdminRow;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理员登录、退出、当前身份和修改密码。
 */
@RestController
@RequestMapping("/admin/api")
public class AdminAuthController {

    // 登录失败统一提示，不区分账号不存在、密码错误和账号停用
    private static final String LOGIN_FAILED = "用户名或密码错误";
    // 锁定期间的统一提示，不区分按登录名还是按 IP 锁定，也不透露账号是否存在
    private static final String LOCKED = "登录失败次数过多，请稍后再试";
    // 限流事务繁忙（等许可超时、行锁冲突）时的提示，与锁定区分开
    private static final String BUSY = "登录繁忙，请稍后再试";
    // 修改密码时当前密码校验失败的提示
    private static final String BAD_PASSWORD = "当前密码不正确";
    // 新密码不合规的提示，写明全部规则；规则与启动时校验初始密码共用
    private static final String WEAK_PASSWORD = "新" + AdminPasswordPolicy.RULES;
    private static final String SAME_PASSWORD = "新密码不能与当前密码相同";
    // 飞书申请建的账号没有密码，不能修改密码
    private static final String NO_PASSWORD = "当前账号没有密码，不能修改密码";
    // 修改密码的操作日志
    private static final String ACTION_PASSWORD_CHANGE = "ADMIN_PASSWORD_CHANGE";
    private static final String TARGET_ADMIN = "ADMIN";

    /** 登录请求。 */
    public record LoginRequest(String username, String password) {
    }

    /** 修改密码请求。 */
    public record PasswordRequest(String currentPassword, String newPassword) {
    }

    private final AdminRepository admins;
    private final AdminSession session;
    private final LoginThrottle throttle;
    private final AdminLogRepository adminLog;
    private final TransactionTemplate tx;
    private final AccountService accounts;
    private final ClientIpResolver clientIps;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    // 账号不存在时也做一次 bcrypt 比较，让两种失败的耗时接近
    private final String dummyHash = encoder.encode("hub-dummy-password");

    public AdminAuthController(AdminRepository admins, AdminSession session, LoginThrottle throttle,
                               AdminLogRepository adminLog, TransactionTemplate tx, AccountService accounts,
                               ClientIpResolver clientIps) {
        this.admins = admins;
        this.session = session;
        this.throttle = throttle;
        this.adminLog = adminLog;
        this.tx = tx;
        this.accounts = accounts;
        this.clientIps = clientIps;
    }

    @PostMapping("/login")
    ResponseEntity<Map<String, Object>> login(@RequestBody LoginRequest req, HttpServletRequest request) {
        if (req.username() == null || req.username().isBlank() || req.password() == null || req.password().isEmpty()) {
            throw ApiException.badRequest("用户名和密码不能为空");
        }
        String ip = clientIps.clientIp(request);
        // 原子地占用一次尝试（含按登录名的逐步延迟），锁定期间不校验密码，直接拒绝
        acquireOrReject(req.username(), ip);
        AdminRow admin = admins.findByUsername(req.username()).orElse(null);
        // 账号不存在或没有密码（飞书申请建的账号）时用 dummyHash 比较，耗时与密码错误接近
        boolean matched = passwordMatches(req.password(),
                admin == null || !admin.hasPassword() ? dummyHash : admin.passwordHash());
        if (admin == null || !admin.hasPassword() || !matched || !admin.active()) {
            throttle.failed(req.username());
            // 剩余次数只按「登录名 + IP」和 IP 计，存在与不存在的登录名结果相同
            throw ApiException.loginFailed(LOGIN_FAILED, throttle.remainingFor(req.username(), ip));
        }
        throttle.succeeded(req.username(), ip);
        String cookie = session.issue(admin.id(), admin.sessionEpoch());
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, session.setCookie(cookie, isHttps(request)))
                .body(Map.of("id", admin.id(), "username", admin.username()));
    }

    /**
     * 退出登录：登录态有效时版本加一，该管理员在所有设备上的 Cookie 一并失效；Cookie 已失效时也清除 Cookie 并返回 204。
     */
    @PostMapping("/logout")
    ResponseEntity<Void> logout(@RequestAttribute(name = AdminAuthFilter.ADMIN_ATTR, required = false) AdminRow admin,
                                HttpServletRequest request) {
        if (admin != null) {
            admins.bumpSessionEpoch(admin.id());
        }
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, session.clearCookie(isHttps(request))).build();
    }

    /**
     * 当前身份和本次会话的登录时间、到期时间（ISO-8601 UTC）；登录时间由到期时间减去有效期得出。
     */
    @GetMapping("/me")
    Map<String, Object> me(@RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin,
                           @RequestAttribute(AdminAuthFilter.CLAIMS_ATTR) AdminSession.Claims claims) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", admin.id());
        out.put("username", admin.username());
        out.put("displayName", admin.displayName());
        out.put("role", admin.role().name());
        out.put("hasPassword", admin.hasPassword());
        out.put("feishuBound", admin.feishuBound());
        out.put("avatar", admin.feishuAvatar());
        out.put("loginAt", claims.expiresAt().minus(AdminSession.TTL).toString());
        out.put("sessionExpiresAt", claims.expiresAt().toString());
        return out;
    }

    /**
     * 修改当前管理员的密码。先按密码规则校验新密码，再按登录同一套限流校验当前密码；
     * 成功后登录态版本加一（该管理员所有会话失效）、写操作日志，并清除本次请求的 Cookie。
     */
    @PostMapping("/me/password")
    ResponseEntity<Void> changePassword(@RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin,
                                        @RequestBody PasswordRequest req, HttpServletRequest request) {
        // 没有密码的账号直接拒绝，不占用限流次数
        if (!admin.hasPassword()) {
            throw ApiException.conflict(NO_PASSWORD);
        }
        if (req.currentPassword() == null || req.currentPassword().isEmpty() || req.newPassword() == null) {
            throw ApiException.badRequest("当前密码和新密码不能为空");
        }
        String next = req.newPassword();
        // 与启动校验同一套规则：长度、字节数、示例前缀、全空白
        if (AdminPasswordPolicy.violation(next) != null) {
            throw ApiException.weakPassword(WEAK_PASSWORD);
        }
        String ip = clientIps.clientIp(request);
        // 当前密码校验与登录共用计数：占用一次尝试，失败记一次，成功清零
        acquireOrReject(admin.username(), ip);
        if (!passwordMatches(req.currentPassword(), admin.passwordHash())) {
            throttle.failed(admin.username());
            throw ApiException.badPassword(BAD_PASSWORD, throttle.remainingFor(admin.username(), ip));
        }
        throttle.succeeded(admin.username(), ip);
        if (next.equals(req.currentPassword())) {
            throw ApiException.samePassword(SAME_PASSWORD);
        }
        // bcrypt 较慢，在事务外先算好摘要
        String hash = encoder.encode(next);
        tx.executeWithoutResult(status -> {
            // 期间已退出登录或在别处改过密码时登录态版本已变，按未登录处理
            if (!admins.changePassword(admin.id(), admin.sessionEpoch(), hash)) {
                throw ApiException.unauthorized("请先登录");
            }
            // 操作日志不含任何密码
            adminLog.insert(admin.id(), admin.operatorName(), ACTION_PASSWORD_CHANGE, TARGET_ADMIN, admin.id(),
                    Map.of("clientIp", ip));
        });
        return ResponseEntity.noContent()
                .header(HttpHeaders.SET_COOKIE, session.clearCookie(isHttps(request))).build();
    }

    /**
     * 解绑自己的飞书：只限有密码且已绑定的账号，否则 409；登录态版本不变，当前会话继续有效。
     */
    @PostMapping("/me/feishu/unbind")
    ResponseEntity<Void> unbindFeishu(@RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        accounts.unbind(admin);
        return ResponseEntity.noContent().build();
    }

    /**
     * 原子地占用一次尝试，锁定（带距解锁秒数）或繁忙时直接拒绝。
     */
    private void acquireOrReject(String username, String ip) {
        LoginThrottle.Result acquired = throttle.tryAcquire(username, ip);
        if (acquired == LoginThrottle.Result.LOCKED) {
            // 刚判定锁定、读秒数时恰好到期的极端情况也至少提示 1 秒
            throw ApiException.tooManyAttempts(LOCKED, Math.max(1, throttle.retryAfterSeconds(username, ip)));
        }
        if (acquired != LoginThrottle.Result.ALLOWED) {
            throw ApiException.loginBusy(BUSY);
        }
    }

    /**
     * bcrypt 只接受 72 字节以内的密码，更长的一定不匹配，仍做一次比较让耗时接近。
     */
    private boolean passwordMatches(String password, String hash) {
        boolean tooLong = AdminPasswordPolicy.tooLong(password);
        return encoder.matches(tooLong ? "" : password, hash) && !tooLong;
    }

    /**
     * 请求使用的协议：优先取代理传来的 X-Forwarded-Proto（只认 http 和 https），否则取请求自身的协议。
     *
     * @param request 请求
     * @return http 或 https
     */
    static String scheme(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-Proto");
        if (forwarded != null) {
            String first = forwarded.split(",", 2)[0].trim().toLowerCase();
            if (first.equals("http") || first.equals("https")) {
                return first;
            }
        }
        return request.isSecure() ? "https" : "http";
    }

    static boolean isHttps(HttpServletRequest request) {
        return scheme(request).equals("https");
    }
}
