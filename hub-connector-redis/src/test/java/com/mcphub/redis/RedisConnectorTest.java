package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mcphub.core.FieldSpec;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class RedisConnectorTest {

    private final RedisConnector connector = new RedisConnector();

    @Test
    void onlyTimeoutAndMaskingOverridesApply() {
        // 行数、预检是 SQL 数据源的护栏，对 Redis 不生效；脱敏按 hash 字段名和 JSON 属性名生效
        assertEquals(Set.of("timeoutSeconds", "masking", "extraMaskRules"), connector.guardOverrideKeys());
    }

    @Test
    void endpointFieldsAreExactlyAddressAccountAndConnectionMode() {
        // 少标一个，改了该字段后旧密码就会被带到新的地址
        // B11：自定义 CA 和主机名校验决定了信任哪个服务端，也属于连接地址
        assertEquals(Set.of("mode", "nodes", "username", "tls", "tlsCaCert", "tlsVerifyHostname"),
                connector.configFields().stream().filter(FieldSpec::endpoint).map(FieldSpec::key)
                        .collect(Collectors.toSet()));
    }

    @Test
    void b11TlsFieldsAreOptionalPlainFieldsVerifyingByDefault() {
        var ca = field("tlsCaCert");
        var verify = field("tlsVerifyHostname");
        assertEquals(com.mcphub.core.FieldType.STRING, ca.type());
        assertEquals(com.mcphub.core.FieldType.BOOLEAN, verify.type());
        assertEquals("true", verify.defaultValue());
        for (var f : java.util.List.of(ca, verify)) {
            org.junit.jupiter.api.Assertions.assertFalse(f.secret(), f.key());
            org.junit.jupiter.api.Assertions.assertFalse(f.required(), f.key());
        }
        // 只有密码是密文
        assertEquals(Set.of("password"), connector.configFields().stream()
                .filter(FieldSpec::secret).map(FieldSpec::key).collect(Collectors.toSet()));
    }

    private FieldSpec field(String key) {
        return connector.configFields().stream().filter(f -> f.key().equals(key)).findFirst().orElseThrow();
    }

    @Test
    void noFieldIsExposed() {
        // 允许访问的 key 前缀也不直接返回，list_datasources 返回按人算好的 permission.readKeyPrefixes
        assertEquals(Set.of(), connector.configFields().stream()
                .filter(FieldSpec::exposed).map(FieldSpec::key).collect(Collectors.toSet()));
    }

    @Test
    void h5HostnameCheckOffRequiresCa() {
        var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> connector.validateConfig(java.util.Map.of("nodes", "h:1", "tls", "true",
                        "tlsVerifyHostname", "false")));
        assertEquals("关闭主机名校验时必须填写 TLS CA 证书，否则任何公共 CA 签发的证书都会被接受", e.getMessage());
        // 不启用 TLS 时 TLS 相关字段不起作用，也不解析 CA 证书
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> connector.validateConfig(java.util.Map.of(
                "nodes", "h:1", "tls", "false", "tlsVerifyHostname", "false", "tlsCaCert", "garbage")));
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> connector.validateConfig(java.util.Map.of(
                "nodes", "h:1", "tls", "true")));
        // 启用 TLS 时 CA 证书不合法在保存时就报出
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> connector.validateConfig(java.util.Map.of("nodes", "h:1", "tls", "true", "tlsCaCert", "x")));
    }

    @Test
    void m2HardReadLimitSaturatesInsteadOfOverflowing() {
        assertEquals(0, RedisConnector.hardReadLimit(0));
        assertEquals(0, RedisConnector.hardReadLimit(-1));
        assertEquals(10_000_000, RedisConnector.hardReadLimit(8_000_000));
        // 加 25% 余量溢出时取 Long.MAX_VALUE，不能变成负数（负数等于不装上限）
        assertEquals(Long.MAX_VALUE, RedisConnector.hardReadLimit(Long.MAX_VALUE));
        assertEquals(Long.MAX_VALUE, RedisConnector.hardReadLimit(Long.MAX_VALUE - 10));
    }
}
