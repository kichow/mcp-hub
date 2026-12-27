package com.mcphub.server.token;

import com.mcphub.core.Caller;
import com.mcphub.server.store.TokenRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import org.springframework.stereotype.Service;

/**
 * 个人访问令牌的签发与校验，库里只存 SHA-256 摘要。
 */
@Service
public class TokenService {

    private static final String PREFIX = "hub_";
    private static final int PREFIX_LEN = 12;

    private final TokenRepository tokens;
    private final SecureRandom random = new SecureRandom();

    public TokenService(TokenRepository tokens) {
        this.tokens = tokens;
    }

    /**
     * 签发令牌。
     *
     * @param userName  使用者姓名
     * @param expiresAt 过期时间，空表示不过期
     * @param remark    备注
     * @return 令牌信息，含原文
     */
    public IssuedToken issue(String userName, Instant expiresAt, String remark) {
        return issue(userName, expiresAt, remark, null);
    }

    /**
     * 签发令牌，可同时关联账号。
     *
     * @param userName  使用者姓名
     * @param expiresAt 过期时间，空表示不过期
     * @param remark    备注
     * @param adminId   关联的账号，空表示独立令牌
     * @return 令牌信息，含原文
     */
    public IssuedToken issue(String userName, Instant expiresAt, String remark, Long adminId) {
        // 32 个随机字节，base64url 无填充，加固定前缀
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String raw = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String prefix = raw.substring(0, PREFIX_LEN);
        long id = tokens.insert(userName, prefix, sha256Hex(raw), expiresAt, remark, adminId);
        return new IssuedToken(id, raw, prefix);
    }

    /**
     * 校验令牌，成功时记录最后使用时间。每次都查库、不缓存，账号停用或令牌改关联在下一次请求立即生效。
     *
     * @param rawToken 令牌原文
     * @return 调用方，令牌无效（未知、停用、过期，或关联的账号不存在、不是 ACTIVE）时为空
     */
    public Optional<Caller> authenticate(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        var row = tokens.findActiveByHash(sha256Hex(rawToken), now);
        if (row.isEmpty()) {
            return Optional.empty();
        }
        var r = row.get();
        // 高频调用跳过空更新，并发首次使用仍由 UPDATE 的时间条件避免重复写入。
        if (r.touchDue()) {
            tokens.touch(r.id(), now);
        }
        return Optional.of(new Caller(r.id(), r.userName(), r.adminId(), r.adminName()));
    }

    private static String sha256Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("缺少 SHA-256 算法", e);
        }
    }
}
