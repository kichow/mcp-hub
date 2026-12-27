package com.mcphub.server.admin;

import com.mcphub.server.feishu.FeishuClient;
import com.mcphub.server.feishu.FeishuException;
import com.mcphub.server.feishu.FeishuProperties;
import com.mcphub.server.feishu.FeishuStateCookie;
import com.mcphub.server.feishu.FeishuStateCookie.Purpose;
import com.mcphub.server.feishu.FeishuUser;
import com.mcphub.server.net.ClientIpResolver;
import com.mcphub.server.store.AdminRow;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 飞书扫码：是否启用、发起授权、授权回调。三个接口都免登录，回调按 state Cookie 里的用途分流到登录（或申请）和绑定。
 * 跳转地址里只带结果或错误编码，不带授权码、令牌和任何细节。
 */
@RestController
@RequestMapping("/admin/api/auth/feishu")
public class FeishuAuthController {

    private static final Logger log = LoggerFactory.getLogger(FeishuAuthController.class);

    // union_id 列的长度，超长按飞书返回异常处理
    private static final int MAX_UNION_ID = 64;
    // 跳转目标
    private static final String HOME = "/admin/#/";
    private static final String LOGIN_PAGE = "/admin/#/login";
    private static final String BIND_PAGE = "/admin/#/datasources";
    // 错误编码，前端按编码显示文案
    private static final String STATE_MISMATCH = "state_mismatch";
    private static final String CODE_INVALID = "code_invalid";
    private static final String NO_PERMISSION = "no_permission";
    private static final String FEISHU_UNAVAILABLE = "feishu_unavailable";
    private static final String PENDING_FULL = "pending_full";
    private static final String TOO_MANY_ATTEMPTS = "too_many_attempts";
    private static final String CANCELLED = "cancelled";
    private static final String CANNOT_BIND = "当前账号不能绑定飞书";

    /** 回调的处理结果：跳转地址，以及登录成功时要下发的登录 Cookie 值。 */
    private record Outcome(String location, String loginCookie) {
    }

    private final FeishuProperties props;
    private final FeishuClient client;
    private final FeishuStateCookie stateCookie;
    private final LoginThrottle throttle;
    private final AccountService accounts;
    private final AdminSession session;
    private final ClientIpResolver clientIps;

    public FeishuAuthController(FeishuProperties props, FeishuClient client, FeishuStateCookie stateCookie,
                                LoginThrottle throttle, AccountService accounts, AdminSession session,
                                ClientIpResolver clientIps) {
        this.props = props;
        this.client = client;
        this.stateCookie = stateCookie;
        this.throttle = throttle;
        this.accounts = accounts;
        this.session = session;
        this.clientIps = clientIps;
    }

    /** 是否配置了飞书登录，登录页据此决定是否显示二维码。 */
    @GetMapping("/config")
    Map<String, Object> config() {
        return Map.of("enabled", props.enabled());
    }

    /**
     * 发起授权：生成 state 和 PKCE verifier，写进签名的 state Cookie（Cookie 名带 state 前缀，多个标签页互不覆盖），
     * 返回两个授权地址：authorizeUrl 给整页跳转用（新版），qrAuthorizeUrl 给二维码用（旧版），两者的 state 和 challenge 相同。
     * 未配置飞书时 404；绑定需要已登录、有密码、还没绑定飞书。
     */
    @GetMapping("/start")
    ResponseEntity<Map<String, String>> start(@RequestParam(defaultValue = "login") String purpose,
                                              @RequestAttribute(name = AdminAuthFilter.ADMIN_ATTR, required = false)
                                              AdminRow admin, HttpServletRequest request) {
        if (!props.enabled()) {
            throw ApiException.notFound("未启用飞书登录");
        }
        FeishuStateCookie.State state = switch (purpose) {
            case "login" -> stateCookie.create(Purpose.LOGIN, null, null);
            case "bind" -> {
                if (admin == null) {
                    throw ApiException.unauthorized("请先登录");
                }
                if (!admin.hasPassword() || admin.feishuBound()) {
                    throw ApiException.conflict(CANNOT_BIND);
                }
                yield stateCookie.create(Purpose.BIND, admin.id(), admin.sessionEpoch());
            }
            default -> throw ApiException.badRequest("参数 purpose 只能是 login 或 bind");
        };
        String challenge = FeishuStateCookie.challenge(state.verifier());
        Map<String, String> body = new LinkedHashMap<>();
        body.put("authorizeUrl", client.authorizeUrl(state.state(), challenge));
        body.put("qrAuthorizeUrl", client.qrAuthorizeUrl(state.state(), challenge));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .header(HttpHeaders.SET_COOKIE, stateCookie.setCookie(FeishuStateCookie.cookieName(state.state()),
                        stateCookie.encode(state), AdminAuthController.isHttps(request)))
                .body(body);
    }

    /**
     * 飞书授权回调，总是 302。按参数里 state 的前 12 个字符找对应的 state Cookie，无论结果如何都清除这一个 Cookie，
     * 同一个 state 只能用一次，其他标签页的 Cookie 不受影响；参数里的 state 格式不对时当作没带 Cookie。
     * 只有 state 校验通过之后的失败才按 IP 计入飞书扫码的限流，伪造的回调不能锁住别人的出口 IP。
     */
    @GetMapping("/callback")
    ResponseEntity<Void> callback(@RequestParam(required = false) String code,
                                  @RequestParam(required = false) String state,
                                  @RequestParam(required = false) String error,
                                  HttpServletRequest request) {
        String ip = clientIps.clientIp(request);
        Optional<String> cookieName = FeishuStateCookie.cookieNameForParam(state);
        String cookie = cookieName.map(n -> cookieValue(request, n)).orElse(null);
        boolean secure = AdminAuthController.isHttps(request);
        Outcome out;
        try {
            out = handle(code, state, error, cookie, ip);
        } catch (RuntimeException e) {
            // 兜底：限流读写等意外失败也只跳到「暂时连不上飞书」，不出现 500
            log.warn("飞书回调处理失败", e);
            out = new Outcome(errorTarget(Purpose.LOGIN, FEISHU_UNAVAILABLE), null);
        }
        ResponseEntity.BodyBuilder resp = ResponseEntity.status(HttpStatus.FOUND)
                .cacheControl(CacheControl.noStore())
                .header(HttpHeaders.LOCATION, out.location());
        cookieName.ifPresent(n -> resp.header(HttpHeaders.SET_COOKIE, stateCookie.clearCookie(n, secure)));
        if (out.loginCookie() != null) {
            resp.header(HttpHeaders.SET_COOKIE, session.setCookie(out.loginCookie(), secure));
        }
        return resp.build();
    }

    /** 按顺序处理回调：限流、取消、未配置、state 校验、飞书错误、换用户信息、按用途分流。 */
    private Outcome handle(String code, String stateParam, String error, String cookie, String ip) {
        // 被限流时不请求飞书，也不再计数
        if (throttle.feishuLocked(ip)) {
            return new Outcome(errorTarget(purposeOf(stateCookie.decode(cookie)), TOO_MANY_ATTEMPTS), null);
        }
        Optional<FeishuStateCookie.State> decoded = stateCookie.decode(cookie);
        // 签名有效时按 Cookie 里的用途决定跳回哪个页面，否则跳登录页
        Purpose purpose = purposeOf(decoded);
        // 用户在飞书页面取消授权（error=access_denied）：正常操作，不计数
        if ("access_denied".equals(error)) {
            return new Outcome(errorTarget(purpose, CANCELLED), null);
        }
        // 未配置飞书：不是这个 IP 的问题，不计数
        if (!props.enabled()) {
            return new Outcome(errorTarget(purpose, FEISHU_UNAVAILABLE), null);
        }
        // state 缺失或不符：谁都能伪造这种请求，只提示登录已失效，不计数
        if (decoded.isEmpty() || stateParam == null || !sameState(decoded.get().state(), stateParam)
                || (purpose == Purpose.BIND && (decoded.get().adminId() == null || decoded.get().epoch() == null))) {
            return new Outcome(errorTarget(purpose, STATE_MISMATCH), null);
        }
        // 以下失败都发生在 state 校验通过之后，计入限流
        // 其他 error 值是飞书侧异常
        if (error != null) {
            return failed(ip, purpose, FEISHU_UNAVAILABLE);
        }
        FeishuStateCookie.State st = decoded.get();
        if (code == null || code.isBlank()) {
            return failed(ip, purpose, CODE_INVALID);
        }
        FeishuUser user;
        try {
            user = client.exchange(code, st.verifier());
        } catch (FeishuException e) {
            // 异常消息只有飞书错误码和 HTTP 状态
            log.warn("飞书授权失败：{}", e.getMessage());
            return failed(ip, purpose, switch (e.kind()) {
                case CODE_INVALID -> CODE_INVALID;
                case NO_PERMISSION -> NO_PERMISSION;
                case UNAVAILABLE -> FEISHU_UNAVAILABLE;
            });
        }
        if (user.unionId().length() > MAX_UNION_ID) {
            log.warn("飞书返回的 union_id 超过 {} 个字符", MAX_UNION_ID);
            return failed(ip, purpose, FEISHU_UNAVAILABLE);
        }
        try {
            if (purpose == Purpose.BIND) {
                accounts.bind(st.adminId(), st.epoch(), user);
                return new Outcome(BIND_PAGE + "?feishu=bound", null);
            }
            AccountService.FeishuResult r = accounts.loginOrApply(user, ip);
            return switch (r.outcome()) {
                case LOGGED_IN -> new Outcome(HOME, session.issue(r.loggedIn().id(), r.loggedIn().sessionEpoch()));
                case APPLIED -> new Outcome(LOGIN_PAGE + "?feishu=applied", null);
                case PENDING -> new Outcome(LOGIN_PAGE + "?feishu=pending", null);
                case REJECTED -> new Outcome(LOGIN_PAGE + "?feishu=rejected", null);
                case DISABLED -> new Outcome(LOGIN_PAGE + "?feishu=disabled", null);
                case PENDING_FULL -> failed(ip, purpose, PENDING_FULL);
            };
        } catch (ApiException e) {
            // 绑定冲突或绑定已失效
            String detail = e.detailCode();
            boolean known = AccountService.BIND_CONFLICT.equals(detail) || AccountService.BIND_EXPIRED.equals(detail);
            return failed(ip, purpose, known ? detail : FEISHU_UNAVAILABLE);
        } catch (RuntimeException e) {
            log.warn("飞书扫码处理失败", e);
            return failed(ip, purpose, FEISHU_UNAVAILABLE);
        }
    }

    /** 计入飞书扫码限流，并跳到对应的错误页。 */
    private Outcome failed(String ip, Purpose purpose, String errorCode) {
        throttle.feishuFailed(ip);
        return new Outcome(errorTarget(purpose, errorCode), null);
    }

    // 取请求里指定名字的 Cookie 值，没有时为 null
    private static String cookieValue(HttpServletRequest request, String name) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie c : cookies) {
            if (name.equals(c.getName())) {
                return c.getValue();
            }
        }
        return null;
    }

    private static Purpose purposeOf(Optional<FeishuStateCookie.State> decoded) {
        return decoded.map(FeishuStateCookie.State::purpose).orElse(Purpose.LOGIN);
    }

    /** 失败跳转：绑定回数据源页，登录回登录页。 */
    private static String errorTarget(Purpose purpose, String errorCode) {
        return (purpose == Purpose.BIND ? BIND_PAGE : LOGIN_PAGE) + "?feishu_error=" + errorCode;
    }

    // 常量时间比较 state
    private static boolean sameState(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }
}
