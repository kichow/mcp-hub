package com.mcphub.server.crypto;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.support.LegacySecretFormat;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class SecretCipherTest {

    private static String key(int seed) {
        byte[] b = new byte[32];
        for (int i = 0; i < 32; i++) {
            b[i] = (byte) (i + seed);
        }
        return Base64.getEncoder().encodeToString(b);
    }

    private final SecretCipher cipher = new SecretCipher(MasterKey.fromEnv(key(0)));
    private final SecretCipher other = new SecretCipher(MasterKey.fromEnv(key(7)));

    @Test
    void roundTrip() {
        assertEquals("p@ss", cipher.decrypt(5, cipher.encrypt(5, "p@ss")));
    }

    @Test
    void randomIv() {
        assertNotEquals(cipher.encrypt(1, "x"), cipher.encrypt(1, "x"));
    }

    @Test
    void wrongKeyFails() {
        assertThrows(SecretCipher.DecryptException.class, () -> other.decrypt(1, cipher.encrypt(1, "x")));
    }

    @Test
    void garbageFails() {
        assertThrows(SecretCipher.DecryptException.class, () -> cipher.decrypt(1, "not-base64!!"));
        assertThrows(SecretCipher.DecryptException.class, () -> cipher.decrypt(1, "AAAA"));
    }

    @Test
    void c15NewFormatHasVersionByte() {
        byte[] raw = Base64.getDecoder().decode(cipher.encrypt(9, "x"));
        assertEquals(1, raw[0]);
        assertTrue(cipher.isCurrentFormat(9, cipher.encrypt(9, "x")));
    }

    @Test
    void c15BoundToDatasourceId() {
        // 密文被挪到另一个数据源的行上就解不开
        String forNine = cipher.encrypt(9, "secret");
        assertThrows(SecretCipher.DecryptException.class, () -> cipher.decrypt(10, forNine));
        assertFalse(cipher.isCurrentFormat(10, forNine));
    }

    @Test
    void c15NewFormatDoesNotUseRawMasterKey() {
        // 新格式用派生子密钥：拿主密钥按旧算法（去掉版本字节）解不开
        byte[] raw = Base64.getDecoder().decode(cipher.encrypt(9, "x"));
        byte[] withoutVersion = java.util.Arrays.copyOfRange(raw, 1, raw.length);
        assertThrows(SecretCipher.DecryptException.class,
                () -> cipher.decrypt(9, Base64.getEncoder().encodeToString(withoutVersion)));
    }

    @Test
    void c15LegacyFormatStillReadable() {
        String legacy = LegacySecretFormat.encrypt(key(0), "old-pw", null);
        assertEquals("old-pw", cipher.decrypt(3, legacy));
        assertFalse(cipher.isCurrentFormat(3, legacy));
        // 旧格式随机 IV 首字节恰好是版本号 1 时也能读
        String tricky = LegacySecretFormat.encrypt(key(0), "old-pw-2", 1);
        assertEquals("old-pw-2", cipher.decrypt(3, tricky));
        assertFalse(cipher.isCurrentFormat(3, tricky));
        // 旧格式用别的主密钥加密的照样解不开
        assertThrows(SecretCipher.DecryptException.class,
                () -> cipher.decrypt(3, LegacySecretFormat.encrypt(key(7), "x", null)));
    }

    @Test
    void badMasterKeyRejected() {
        var e = assertThrows(IllegalStateException.class, () -> MasterKey.fromEnv("short"));
        assertTrue(e.getMessage().contains("HUB_MASTER_KEY"));
        var missing = assertThrows(IllegalStateException.class, () -> MasterKey.fromEnv(null));
        assertTrue(missing.getMessage().contains("HUB_MASTER_KEY"));
    }

    @Test
    void deriveIsStablePerPurpose() {
        MasterKey k = MasterKey.fromEnv(key(0));
        assertEquals(32, k.derive("a").length);
        assertEquals(Base64.getEncoder().encodeToString(k.derive("a")), Base64.getEncoder().encodeToString(k.derive("a")));
        assertNotEquals(Base64.getEncoder().encodeToString(k.derive("a")), Base64.getEncoder().encodeToString(k.derive("b")));
    }

    @Test
    void toStringHidesKey() {
        assertTrue(!MasterKey.fromEnv(key(0)).toString().contains(key(0)));
    }

    @Test
    void c15LegacyRejectedWhenNotAccepted() {
        SecretCipher strict = new SecretCipher(MasterKey.fromEnv(key(0)), false);
        String legacy = LegacySecretFormat.encrypt(key(0), "old-pw", null);
        assertThrows(SecretCipher.DecryptException.class, () -> strict.decrypt(3, legacy));
        // 当前格式不受影响
        assertEquals("x", strict.decrypt(3, strict.encrypt(3, "x")));
    }

    @Test
    void c15LegacyReadLogsWarningOncePerDatasourceWithoutContent() {
        ch.qos.logback.classic.Logger log =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(SecretCipher.class);
        var captured = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        captured.start();
        log.addAppender(captured);
        log.setAdditive(false);
        log.setLevel(ch.qos.logback.classic.Level.WARN);
        try {
            String legacy = LegacySecretFormat.encrypt(key(0), "old-pw", null);
            cipher.decrypt(42, legacy);
            cipher.decrypt(42, legacy);
            assertEquals(1, captured.list.size());
            String message = captured.list.getFirst().getFormattedMessage();
            assertTrue(message.contains("42"), message);
            assertFalse(message.contains(legacy) || message.contains("old-pw"), message);
        } finally {
            log.detachAppender(captured);
            log.setAdditive(true);
            log.setLevel(null);
        }
    }
}
