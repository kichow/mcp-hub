package com.mcphub.server.feishu;

import com.mcphub.server.crypto.MasterKey;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * 飞书授权的 state Cookie：发起授权时签发，回调时核对。内容为 state、PKCE verifier、用途、签发时间和
 * （绑定时的）管理员与登录态版本，用主密钥派生的密钥做 HMAC 签名，10 分钟内有效，无需服务端存储。
 * Cookie 名带上 state 的前 12 个字符，同一浏览器的多个标签页各自发起授权时互不覆盖。
 */
@Component
public class FeishuStateCookie {

    // Cookie 名称前缀，后面接 state 的前 12 个字符
    public static final String COOKIE_PREFIX = "hub_feishu_state_";
    // Cookie 名里取 state 的前几个字符
    private static final int NAME_STATE_CHARS = 12;
    // 合法的 state：32 字节随机数的 base64url 无填充，固定 43 个字符
    private static final Pattern STATE_SHAPE = Pattern.compile("[A-Za-z0-9_-]{43}");
    // Cookie 有效期，同时是签名内容的有效期
    public static final Duration TTL = Duration.ofMinutes(10);
    // Cookie 只在飞书授权相关接口下发送
    private static final String COOKIE_PATH = "/admin/api/auth/feishu";
    // 随机数字节数
    private static final int RANDOM_BYTES = 32;

    /** 授权用途：登录或把飞书绑定到当前账号。 */
    public enum Purpose { LOGIN, BIND }

    /**
     * Cookie 里携带的内容。
     *
     * @param state    随机 state，随授权地址发给飞书，回调时核对
     * @param verifier PKCE code_verifier
     * @param purpose  用途
     * @param issuedAt 签发时间（整秒）
     * @param adminId  绑定时的管理员主键，登录时为空
     * @param epoch    绑定时该管理员的登录态版本，登录时为空
     */
    public record State(String state, String verifier, Purpose purpose, Instant issuedAt, Long adminId, Long epoch) {
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final byte[] key;
    private final Clock clock;

    @Autowired
    public FeishuStateCookie(MasterKey masterKey) {
        this(masterKey, Clock.systemUTC());
    }

    FeishuStateCookie(MasterKey masterKey, Clock clock) {
        this.key = masterKey.derive("feishu-state");
        this.clock = clock;
    }

    /**
     * 生成新的 state 和 verifier。
     *
     * @param purpose 用途
     * @param adminId 绑定时的管理员主键，登录时传 null
     * @param epoch   绑定时的登录态版本，登录时传 null
     * @return 新状态，签发时间为当前时间
     */
    public State create(Purpose purpose, Long adminId, Long epoch) {
        return new State(randomToken(), randomToken(), purpose, Instant.ofEpochSecond(clock.instant().getEpochSecond()),
                adminId, epoch);
    }

    /**
     * 编码并签名。
     *
     * @param s 状态
     * @return Cookie 值
     */
    public String encode(State s) {
        String payload = s.state() + "." + s.verifier() + "." + s.purpose().name() + "." + s.issuedAt().getEpochSecond()
                + "." + (s.adminId() == null ? "" : s.adminId()) + "." + (s.epoch() == null ? "" : s.epoch());
        return payload + "." + sign(payload);
    }

    /**
     * 校验并解码；格式不对、签名不符或超过 10 分钟都返回空，不抛异常。
     *
     * @param value Cookie 值，可为 null
     * @return 状态，无效时为空
     */
    public Optional<State> decode(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String[] p = value.split("\\.", -1);
        if (p.length != 7) {
            return Optional.empty();
        }
        String payload = String.join(".", p[0], p[1], p[2], p[3], p[4], p[5]);
        // 常量时间比较签名
        if (!MessageDigest.isEqual(sign(payload).getBytes(StandardCharsets.US_ASCII),
                p[6].getBytes(StandardCharsets.UTF_8))) {
            return Optional.empty();
        }
        try {
            Purpose purpose = Purpose.valueOf(p[2]);
            Instant issued = Instant.ofEpochSecond(Long.parseLong(p[3]));
            Long adminId = p[4].isEmpty() ? null : Long.valueOf(p[4]);
            Long epoch = p[5].isEmpty() ? null : Long.valueOf(p[5]);
            Instant now = clock.instant();
            if (issued.plus(TTL).isBefore(now) || issued.isAfter(now.plusSeconds(60))) {
                return Optional.empty();
            }
            return Optional.of(new State(p[0], p[1], purpose, issued, adminId, epoch));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * 某个 state 对应的 Cookie 名。
     *
     * @param state 发起授权时生成的 state
     * @return 前缀加 state 的前 12 个字符
     */
    public static String cookieName(String state) {
        return COOKIE_PREFIX + state.substring(0, NAME_STATE_CHARS);
    }

    /**
     * 回调参数里的 state 对应的 Cookie 名；格式不是本服务签发的 state 时为空，当作没带 Cookie。
     *
     * @param stateParam 回调参数里的 state，可为 null
     * @return Cookie 名
     */
    public static Optional<String> cookieNameForParam(String stateParam) {
        if (stateParam == null || !STATE_SHAPE.matcher(stateParam).matches()) {
            return Optional.empty();
        }
        return Optional.of(cookieName(stateParam));
    }

    /**
     * 下发 state Cookie 的 Set-Cookie。
     *
     * @param name   Cookie 名，见 {@link #cookieName}
     * @param value  Cookie 值
     * @param secure 请求经 HTTPS 到达时为 true
     * @return Set-Cookie 头的值
     */
    public String setCookie(String name, String value, boolean secure) {
        return cookie(name, value, secure, TTL);
    }

    /**
     * 回调处理完后清除 state Cookie 的 Set-Cookie。
     *
     * @param name   要清除的 Cookie 名
     * @param secure 请求经 HTTPS 到达时为 true
     * @return Set-Cookie 头的值
     */
    public String clearCookie(String name, boolean secure) {
        return cookie(name, "", secure, Duration.ZERO);
    }

    /**
     * PKCE S256：base64url(SHA-256(verifier)) 无填充。
     *
     * @param verifier code_verifier
     * @return code_challenge
     */
    public static String challenge(String verifier) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(d);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("计算 code_challenge 失败", e);
        }
    }

    // 飞书回调是从飞书站点跳回来的顶层 GET，所以用 Lax（Strict 不会带上）
    private static String cookie(String name, String value, boolean secure, Duration maxAge) {
        return ResponseCookie.from(name, value).httpOnly(true).secure(secure).sameSite("Lax")
                .path(COOKIE_PATH).maxAge(maxAge).build().toString();
    }

    private static String randomToken() {
        byte[] b = new byte[RANDOM_BYTES];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private String sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("签名失败", e);
        }
    }
}
