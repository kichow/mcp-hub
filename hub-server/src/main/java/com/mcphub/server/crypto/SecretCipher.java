package com.mcphub.server.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 数据源密文的 AES-256-GCM 加解密。
 * <ul>
 *   <li>当前格式（版本 1）：base64(0x01 || iv12 || 密文含 tag)，密钥为主密钥派生的子密钥，
 *       关联数据（AAD）为数据源 id，密文挪到别的行上解不开。</li>
 *   <li>旧格式（升级前）：base64(iv12 || 密文含 tag)，密钥直接用主密钥，无关联数据。只读不写，
 *       启动时由 {@link SecretFormatMigrator} 换成当前格式。</li>
 * </ul>
 */
@Component
public final class SecretCipher {

    private static final Logger LOG = LoggerFactory.getLogger(SecretCipher.class);

    // 当前格式的版本字节
    static final byte VERSION_1 = 1;
    // 版本 1 子密钥的派生用途
    private static final String V1_PURPOSE = "datasource-secret-v1";
    private static final String AAD_PREFIX = "hub_datasource:";
    private static final int IV_LEN = 12;
    private static final int TAG_BITS = 128;
    private static final int TAG_LEN = TAG_BITS / 8;

    private final SecretKeySpec v1Key;
    private final SecretKeySpec legacyKey;
    private final SecureRandom random = new SecureRandom();
    private final boolean acceptLegacy;
    // 已告警过读到旧格式的数据源 id，同一数据源只告警一次
    private final Set<Long> warnedLegacy = ConcurrentHashMap.newKeySet();

    /**
     * 默认接受旧格式，供测试使用。
     */
    public SecretCipher(MasterKey masterKey) {
        this(masterKey, true);
    }

    /**
     * @param masterKey    主密钥
     * @param acceptLegacy 是否接受旧格式密文（hub.crypto.accept-legacy-secrets）；为 false 时旧格式按无法解密处理，需要重填
     */
    @Autowired
    public SecretCipher(MasterKey masterKey,
                        @Value("${hub.crypto.accept-legacy-secrets:true}") boolean acceptLegacy) {
        this.v1Key = new SecretKeySpec(masterKey.derive(V1_PURPOSE), "AES");
        this.legacyKey = new SecretKeySpec(masterKey.aesKey(), "AES");
        this.acceptLegacy = acceptLegacy;
    }

    /**
     * 按当前格式加密，每次使用新的随机 IV。
     *
     * @param datasourceId 数据源 id，作为关联数据
     * @param plain        明文
     * @return base64 密文
     */
    public String encrypt(long datasourceId, String plain) {
        try {
            byte[] iv = new byte[IV_LEN];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, v1Key, new GCMParameterSpec(TAG_BITS, iv));
            c.updateAAD(aad(datasourceId));
            byte[] enc = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(
                    ByteBuffer.allocate(1 + IV_LEN + enc.length).put(VERSION_1).put(iv).put(enc).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("加密失败", e);
        }
    }

    /**
     * 解密，当前格式和旧格式都能读。
     *
     * @param datasourceId 数据源 id
     * @param cipherText   base64 密文
     * @return 明文
     * @throws DecryptException 格式非法、密钥不匹配、被篡改或属于别的数据源
     */
    public String decrypt(long datasourceId, String cipherText) {
        byte[] all = decode(cipherText);
        byte[] plain = decryptV1(datasourceId, all);
        if (plain == null) {
            plain = decryptLegacy(datasourceId, all);
        }
        if (plain == null) {
            // 异常信息不带任何密文或明文内容
            throw new DecryptException("密文无法解密", null);
        }
        return new String(plain, StandardCharsets.UTF_8);
    }

    /**
     * 是否已是当前格式且属于这个数据源（启动迁移据此跳过）。
     *
     * @param datasourceId 数据源 id
     * @param cipherText   base64 密文
     * @return 当前格式且能解开时为 true
     */
    public boolean isCurrentFormat(long datasourceId, String cipherText) {
        try {
            return decryptV1(datasourceId, decode(cipherText)) != null;
        } catch (DecryptException e) {
            return false;
        }
    }

    private static byte[] decode(String cipherText) {
        try {
            return Base64.getDecoder().decode(cipherText);
        } catch (IllegalArgumentException e) {
            throw new DecryptException("密文无法解密", e);
        }
    }

    // 首字节是版本 1 时按当前格式解；不是或解不开返回 null。旧格式的随机 IV 首字节也可能是 1，所以解不开要再试旧格式
    private byte[] decryptV1(long datasourceId, byte[] all) {
        if (all.length < 1 + IV_LEN + TAG_LEN || all[0] != VERSION_1) {
            return null;
        }
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, v1Key, new GCMParameterSpec(TAG_BITS, all, 1, IV_LEN));
            c.updateAAD(aad(datasourceId));
            return c.doFinal(all, 1 + IV_LEN, all.length - 1 - IV_LEN);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    // 旧格式：主密钥直接加密、无关联数据；解不开或不接受旧格式时返回 null。读到时按数据源告警一次，不带密文内容
    private byte[] decryptLegacy(long datasourceId, byte[] all) {
        if (all.length < IV_LEN + TAG_LEN) {
            return null;
        }
        byte[] plain;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, legacyKey, new GCMParameterSpec(TAG_BITS, all, 0, IV_LEN));
            plain = c.doFinal(all, IV_LEN, all.length - IV_LEN);
        } catch (GeneralSecurityException e) {
            return null;
        }
        if (warnedLegacy.add(datasourceId)) {
            if (acceptLegacy) {
                LOG.warn("数据源 id={} 的密文是旧格式（无版本号、未绑定数据源），已按旧格式读取，启动迁移或下次保存时换成新格式",
                        datasourceId);
            } else {
                LOG.warn("数据源 id={} 的密文是旧格式，hub.crypto.accept-legacy-secrets=false，按需要重填密码处理",
                        datasourceId);
            }
        }
        return acceptLegacy ? plain : null;
    }

    private static byte[] aad(long datasourceId) {
        return (AAD_PREFIX + datasourceId).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 解密失败，如主密钥变更或密文损坏。
     */
    public static final class DecryptException extends RuntimeException {

        public DecryptException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
