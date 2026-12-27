package com.mcphub.server.token;

/**
 * 新签发的令牌，原文只在签发时返回一次。
 */
public record IssuedToken(long id, String rawToken, String prefix) {

    /**
     * 不输出令牌原文。
     *
     * @return 脱敏后的字符串
     */
    @Override
    public String toString() {
        return "IssuedToken[id=" + id + ", prefix=" + prefix + "]";
    }
}
