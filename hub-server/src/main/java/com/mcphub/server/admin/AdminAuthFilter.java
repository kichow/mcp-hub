package com.mcphub.server.admin;

import com.mcphub.server.store.AdminRepository;
import com.mcphub.server.store.AdminRow;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

/**
 * 管理接口的入口校验：拦 /admin/api/**。
 * 先做跨站请求防护（写请求必须带自定义请求头，带 Origin 时必须与本站同源），
 * 再校验登录 Cookie、确认管理员仍然启用且登录态版本未变（登录接口和飞书扫码的配置、发起、回调除外）。
 */
@Component
public class AdminAuthFilter extends OncePerRequestFilter {

    // 请求属性：当前登录的管理员（AdminRow）
    public static final String ADMIN_ATTR = "hub.admin";
    // 请求属性：当前登录态 Cookie 里的身份（AdminSession.Claims），含会话到期时间
    public static final String CLAIMS_ATTR = "hub.admin.claims";
    public static final String CSRF_HEADER = "X-Hub-Admin";
    private static final String API = "/admin/api";
    private static final String LOGIN = "/admin/api/login";
    // 退出登录：Cookie 无效时也放行，由控制器清除 Cookie
    private static final String LOGOUT = "/admin/api/logout";
    // 飞书扫码的配置、发起、回调：免登录；Cookie 有效时照常带上当前账号（发起绑定要用）
    private static final Set<String> FEISHU_PUBLIC = Set.of("/admin/api/auth/feishu/config",
            "/admin/api/auth/feishu/start", "/admin/api/auth/feishu/callback");
    // 读请求不要求自定义请求头
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    // 403 的固定响应体
    private static final byte[] MISSING_HEADER_BODY =
            "{\"error\":\"FORBIDDEN\",\"message\":\"缺少请求头 X-Hub-Admin\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] BAD_ORIGIN_BODY =
            "{\"error\":\"FORBIDDEN\",\"message\":\"来源不被允许\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] ADMIN_ONLY_BODY =
            "{\"error\":\"FORBIDDEN\",\"message\":\"需要管理员权限\"}".getBytes(StandardCharsets.UTF_8);
    // 401 的固定响应体
    private static final byte[] UNAUTHORIZED_BODY =
            "{\"error\":\"UNAUTHORIZED\",\"message\":\"请先登录\"}".getBytes(StandardCharsets.UTF_8);

    private final AdminSession session;
    private final AdminRepository admins;

    public AdminAuthFilter(AdminSession session, AdminRepository admins) {
        this.session = session;
        this.admins = admins;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !underApi(requestPath(request));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        // 跨站检查在登录校验之前，且覆盖登录接口
        byte[] forbidden = crossSiteViolation(request);
        if (forbidden != null) {
            reject(response, HttpServletResponse.SC_FORBIDDEN, forbidden);
            return;
        }
        // 登录接口本身不需要已登录
        if (requestPath(request).equals(LOGIN)) {
            chain.doFilter(request, response);
            return;
        }
        Optional<Authenticated> auth = authenticate(request);
        if (requestPath(request).equals(LOGOUT) || FEISHU_PUBLIC.contains(requestPath(request))) {
            auth.ifPresent(a -> setAttributes(request, a));
            chain.doFilter(request, response);
            return;
        }
        if (auth.isEmpty()) {
            reject(response, HttpServletResponse.SC_UNAUTHORIZED, UNAUTHORIZED_BODY);
            return;
        }
        // 账号管理、权限配置、数据源写操作等接口只有管理员角色能用，规则统一在 RoleGuard
        if (RoleGuard.adminOnly(request.getMethod(), requestPath(request)) && !RoleGuard.isAdmin(auth.get().admin())) {
            reject(response, HttpServletResponse.SC_FORBIDDEN, ADMIN_ONLY_BODY);
            return;
        }
        setAttributes(request, auth.get());
        chain.doFilter(request, response);
    }

    private static void setAttributes(HttpServletRequest request, Authenticated auth) {
        request.setAttribute(ADMIN_ATTR, auth.admin());
        request.setAttribute(CLAIMS_ATTR, auth.claims());
    }

    /** 校验通过的管理员和 Cookie 里的身份。 */
    private record Authenticated(AdminRow admin, AdminSession.Claims claims) {
    }

    private static void reject(HttpServletResponse response, int status, byte[] body) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getOutputStream().write(body);
    }

    /** 路径先解码、去分号参数、合并斜杠并忽略大小写，宁可多拦也不让变形路径绕过。 */
    private static String requestPath(HttpServletRequest request) {
        return normalize(UrlPathHelper.defaultInstance.getPathWithinApplication(request));
    }

    private static boolean underApi(String path) {
        return path.equals(API) || path.startsWith(API + "/");
    }

    /** 写请求缺少自定义请求头、或 Origin 与本站不同源时返回对应的 403 响应体，否则返回 null。 */
    private static byte[] crossSiteViolation(HttpServletRequest request) {
        if (SAFE_METHODS.contains(request.getMethod().toUpperCase(Locale.ROOT))) {
            return null;
        }
        if (!"1".equals(request.getHeader(CSRF_HEADER))) {
            return MISSING_HEADER_BODY;
        }
        String origin = request.getHeader("Origin");
        // 没有 Origin（如 curl）只看自定义请求头
        if (origin == null) {
            return null;
        }
        return sameOrigin(origin, expectedHost(request)) ? null : BAD_ORIGIN_BODY;
    }

    /** 经反向代理时取 X-Forwarded-Host 的第一个值，否则取 Host。 */
    private static String expectedHost(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-Host");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getHeader("Host");
    }

    /** 比较 Origin 的主机和端口与期望主机（忽略协议与大小写；Origin 协议的默认端口可省略）。 */
    private static boolean sameOrigin(String origin, String expectedHost) {
        if (expectedHost == null) {
            return false;
        }
        URI uri;
        try {
            uri = new URI(origin);
        } catch (URISyntaxException e) {
            return false;
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null) {
            return false;
        }
        String defaultPort = scheme.equalsIgnoreCase("https") ? "443" : scheme.equalsIgnoreCase("http") ? "80" : "";
        String originHost = withoutDefaultPort(host + (uri.getPort() >= 0 ? ":" + uri.getPort() : ""), defaultPort);
        return originHost.equalsIgnoreCase(withoutDefaultPort(expectedHost.trim(), defaultPort));
    }

    private static String withoutDefaultPort(String hostPort, String defaultPort) {
        String suffix = ":" + defaultPort;
        return !defaultPort.isEmpty() && hostPort.endsWith(suffix)
                ? hostPort.substring(0, hostPort.length() - suffix.length())
                : hostPort;
    }

    private Optional<Authenticated> authenticate(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return Optional.empty();
        }
        for (Cookie c : cookies) {
            if (!AdminSession.COOKIE_NAME.equals(c.getName())) {
                continue;
            }
            Optional<AdminSession.Claims> claims = session.verify(c.getValue());
            // 签名有效后还要确认管理员仍存在且为已通过状态、登录态版本与库里一致：停用立即生效，退出登录后旧 Cookie 失效
            if (claims.isPresent()) {
                return admins.findById(claims.get().adminId())
                        .filter(AdminRow::active)
                        .filter(a -> a.sessionEpoch() == claims.get().epoch())
                        .map(a -> new Authenticated(a, claims.get()));
            }
        }
        return Optional.empty();
    }

    private static String normalize(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        // 去掉末尾斜杠，/admin/api/login/ 与 /admin/api/login 同样处理
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }
}
