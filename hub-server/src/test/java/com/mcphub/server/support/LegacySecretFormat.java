package com.mcphub.server.support;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 升级前（C15 之前）的密文格式，独立于生产代码重新实现，用来造旧数据：
 * base64(iv12 || AES-256-GCM 密文含 tag)，密钥直接用主密钥，无关联数据。
 */
public final class LegacySecretFormat {

    private LegacySecretFormat() {
    }

    /**
     * 按旧格式加密。
     *
     * @param masterKeyBase64 主密钥（base64）
     * @param plain           明文
     * @param firstIvByte     IV 第一个字节，传 null 表示随机
     * @return 旧格式密文
     */
    public static String encrypt(String masterKeyBase64, String plain, Integer firstIvByte) {
        try {
            byte[] iv = new byte[12];
            new SecureRandom().nextBytes(iv);
            if (firstIvByte != null) {
                iv[0] = firstIvByte.byteValue();
            }
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(Base64.getDecoder().decode(masterKeyBase64), "AES"),
                    new GCMParameterSpec(128, iv));
            byte[] enc = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(ByteBuffer.allocate(12 + enc.length).put(iv).put(enc).array());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
