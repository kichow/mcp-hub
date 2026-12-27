package com.mcphub.server.admin;

import com.mcphub.server.crypto.MasterKey;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * 无状态的管理员登录态：Cookie 值为 adminId.登录态版本.过期秒.签名，签名密钥由主密钥派生，多实例共用主密钥即可互认。
 * 登录态版本取自 hub_admin.session_epoch，退出登录等操作把它加一后，之前签发的 Cookie 一律失效。
 */
@Component
public class AdminSession {

    // Cookie 名称
    public static final String COOKIE_NAME = "hub_admin";
    // 登录态有效期
    public static final Duration TTL = Duration.ofHours(12);
    // Cookie 只在后台页面和接口路径下发送
    private static final String COOKIE_PATH = "/admin";
    // 签名是 SHA-256，base64url 无填充后固定 43 个字符，先卡长度再比较
    private static final int SIGNATURE_LEN = 43;

    /**
     * Cookie 里携带的身份。
     *
     * @param adminId   管理员主键
     * @param epoch     签发时的登录态版本
     * @param expiresAt 到期时间（整秒），签发时间为它减去 TTL
     */
    public record Claims(long adminId, long epoch, Instant expiresAt) {
    }

    private final byte[] key;
    private final Clock clock;

    @Autowired
    public AdminSession(MasterKey masterKey) {
        this(masterKey, Clock.systemUTC());
    }

    AdminSession(MasterKey masterKey, Clock clock) {
        this.key = masterKey.derive("admin-session");
        this.clock = clock;
    }

    /**
     * 签发登录态。
     *
     * @param adminId 管理员主键
     * @param epoch   管理员当前的登录态版本
     * @return Cookie 值
     */
    public String issue(long adminId, long epoch) {
        long expires = clock.instant().plus(TTL).getEpochSecond();
        String payload = adminId + "." + epoch + "." + expires;
        return payload + "." + sign(payload);
    }

    /**
     * 校验 Cookie 值，格式不对、签名不符或已过期都视为无效，不抛异常。
     *
     * @param value Cookie 值，可为 null
     * @return 管理员主键、登录态版本和到期时间，无效时为空；版本是否仍是当前版本由调用方对照库里的值
     */
    public Optional<Claims> verify(String value) {
        if (value == null) {
            return Optional.empty();
        }
        String[] parts = value.split("\\.", -1);
        // 必须恰好四段，签名段长度固定
        if (parts.length != 4 || parts[3].length() != SIGNATURE_LEN) {
            return Optional.empty();
        }
        long adminId;
        long epoch;
        long expires;
        try {
            adminId = Long.parseLong(parts[0]);
            epoch = Long.parseLong(parts[1]);
            expires = Long.parseLong(parts[2]);
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
        // 先验签再看过期；常量时间比较，避免按字节计时猜签名
        String expected = sign(parts[0] + "." + parts[1] + "." + parts[2]);
        boolean same = MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                parts[3].getBytes(StandardCharsets.UTF_8));
        if (!same || adminId < 0 || epoch < 0 || clock.instant().getEpochSecond() >= expires) {
            return Optional.empty();
        }
        return Optional.of(new Claims(adminId, epoch, Instant.ofEpochSecond(expires)));
    }

    /**
     * 登录成功后下发的 Set-Cookie。
     *
     * @param value  Cookie 值
     * @param secure 请求经 HTTPS 到达时为 true
     * @return Set-Cookie 头的值
     */
    public String setCookie(String value, boolean secure) {
        return cookie(value, secure, TTL);
    }

    /**
     * 退出登录时清除 Cookie 的 Set-Cookie。
     *
     * @param secure 请求经 HTTPS 到达时为 true
     * @return Set-Cookie 头的值
     */
    public String clearCookie(boolean secure) {
        return cookie("", secure, Duration.ZERO);
    }

    private static String cookie(String value, boolean secure, Duration maxAge) {
        return ResponseCookie.from(COOKIE_NAME, value).httpOnly(true).secure(secure).sameSite("Strict")
                .path(COOKIE_PATH).maxAge(maxAge).build().toString();
    }

    private String sign(String payload) {
        try {
            // HMAC-SHA256 后做 base64url 无填充编码
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("签名失败", e);
        }
    }
}
