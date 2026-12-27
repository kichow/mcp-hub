package com.mcphub.server.crypto;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 平台主密钥：32 字节，用于加密数据源密文并派生其他用途的密钥。
 */
public final class MasterKey {

    private final byte[] key;

    private MasterKey(byte[] key) {
        this.key = key;
    }

    /**
     * 从环境变量 HUB_MASTER_KEY 的 base64 取值构造主密钥。
     *
     * @param base64 base64 编码的 32 字节密钥
     * @return 主密钥
     */
    public static MasterKey fromEnv(String base64) {
        // 缺失时直接提示环境变量名
        if (base64 == null || base64.isBlank()) {
            throw new IllegalStateException("HUB_MASTER_KEY 未设置，需要 base64 编码的 32 字节密钥");
        }
        byte[] decoded;
        try {
            decoded = Base64.getDecoder().decode(base64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("HUB_MASTER_KEY 不是合法的 base64", e);
        }
        // AES-256 要求恰好 32 字节
        if (decoded.length != 32) {
            throw new IllegalStateException("HUB_MASTER_KEY 解码后必须是 32 字节，当前为 " + decoded.length + " 字节");
        }
        return new MasterKey(decoded);
    }

    /**
     * 返回 AES-256 密钥的副本。
     *
     * @return 32 字节密钥
     */
    public byte[] aesKey() {
        return key.clone();
    }

    /**
     * 按用途派生子密钥：HMAC-SHA256(主密钥, 用途)。
     *
     * @param purpose 用途标识
     * @return 32 字节派生密钥
     */
    public byte[] derive(String purpose) {
        try {
            // 以主密钥为 HMAC 密钥，用途字符串为消息
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(purpose.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("派生密钥失败", e);
        }
    }

    /**
     * 不输出任何密钥内容。
     *
     * @return 固定占位字符串
     */
    @Override
    public String toString() {
        return "MasterKey[****]";
    }
}
