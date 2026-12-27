package com.mcphub.redis;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.ToolUserException;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.Transferable;

/**
 * 连接方式：ACL 账号（B3）、TLS 自定义 CA 和主机名校验（B11）、共享 ClientResources（B12）。
 */
class RedisConnectionIT {

    private static TlsMaterial tls;
    private static GenericContainer<?> tlsRedis;

    @BeforeAll
    static void startTls() {
        tls = TlsMaterial.generate();
        tlsRedis = new GenericContainer<>(TestRedis.IMAGE).withExposedPorts(6379)
                .withCopyToContainer(Transferable.of(tls.serverCertPem, 0644), "/tls/server.pem")
                .withCopyToContainer(Transferable.of(tls.serverKeyPem, 0644), "/tls/server.key")
                .withCopyToContainer(Transferable.of(tls.caPem, 0644), "/tls/ca.pem")
                .withCommand("redis-server", "--port", "0", "--tls-port", "6379", "--tls-cert-file", "/tls/server.pem",
                        "--tls-key-file", "/tls/server.key", "--tls-ca-cert-file", "/tls/ca.pem",
                        "--tls-auth-clients", "no");
        tlsRedis.start();
    }

    @AfterAll
    static void stopTls() {
        tlsRedis.stop();
    }

    private static DatasourceDef def(Map<String, String> config, Map<String, String> secrets) {
        return new DatasourceDef(20, "conn", "conn", "redis", Env.TEST, null, config, secrets, GuardOverrides.none(),
                true, false, 1);
    }

    private static DatasourceDef tlsDef(String host, Map<String, String> extra) {
        Map<String, String> cfg = new HashMap<>();
        cfg.put("nodes", host + ":" + tlsRedis.getMappedPort(6379));
        cfg.put("tls", "true");
        cfg.putAll(extra);
        return def(cfg, Map.of());
    }

    private static void ping(DatasourceDef d) {
        try (var h = new RedisConnector().open(d, TestRedis.policy(d))) {
            h.ping();
        }
    }

    @Test
    void b3AclUserWithoutPasswordIsNotTheDefaultUser() {
        TestRedis.cli("ACL", "SETUSER", "own_reader", "on", "nopass", "~own:*", "+@read", "+@connection");
        TestRedis.cli("SET", "own:k", "mine");
        var d = def(Map.of("nodes", TestRedis.CONTAINER.getHost() + ":" + TestRedis.CONTAINER.getMappedPort(6379),
                "username", "own_reader"), Map.of());
        try (var h = (RedisHandle) new RedisConnector().open(d, TestRedis.policy(d))) {
            assertEquals("mine", h.execute("GET", List.of("own:k")));
            // 只能读自己的 key 范围；若退回 default 用户就能读到 k
            var e = assertThrows(ToolUserException.class, () -> h.execute("GET", List.of("k")));
            assertEquals(RedisHandle.NO_PERM, e.getMessage());
        }
    }

    @Test
    void b11CustomCaTrustsTheServer() {
        var d = tlsDef("127.0.0.1", Map.of("tlsCaCert", tls.caPem));
        try (var h = (RedisHandle) new RedisConnector().open(d, TestRedis.policy(d))) {
            assertDoesNotThrow(h::ping);
            assertEquals(0L, h.execute("EXISTS", List.of("nope")));
        }
    }

    @Test
    void b11PemPastedOnOneLineStillWorks() {
        // 单行输入框会把换行变成空格
        var d = tlsDef("127.0.0.1", Map.of("tlsCaCert", tls.caPem.replace("\n", " ")));
        assertDoesNotThrow(() -> ping(d));
    }

    @Test
    void b11WithoutCaTheJvmTrustStoreRejects() {
        var d = tlsDef("127.0.0.1", Map.of());
        var thrown = assertThrows(Throwable.class, () -> ping(d));
        assertFalse(thrown instanceof ToolUserException, thrown.toString());
    }

    @Test
    void b11HostnameIsVerifiedByDefault() {
        // 证书只含 IP 127.0.0.1，用 localhost 连接时主机名对不上
        var d = tlsDef("localhost", Map.of("tlsCaCert", tls.caPem));
        var thrown = assertThrows(Throwable.class, () -> ping(d));
        assertFalse(thrown instanceof ToolUserException, thrown.toString());
        // 关闭主机名校验后，证书链仍然校验
        assertDoesNotThrow(() -> ping(tlsDef("localhost", Map.of("tlsCaCert", tls.caPem,
                "tlsVerifyHostname", "false"))));
        assertThrows(Throwable.class, () -> ping(tlsDef("localhost", Map.of("tlsVerifyHostname", "false"))));
    }

    @Test
    void b11InvalidPemIsConfigError() {
        var d = tlsDef("127.0.0.1", Map.of("tlsCaCert", "-----BEGIN CERTIFICATE-----\nnot base64!!\n-----END CERTIFICATE-----"));
        var e = assertThrows(IllegalArgumentException.class, () -> ping(d));
        assertTrue(e.getMessage().contains("CA 证书"), e.getMessage());
        var none = tlsDef("127.0.0.1", Map.of("tlsCaCert", "hello"));
        assertThrows(IllegalArgumentException.class, () -> ping(none));
    }

    @Test
    void b12HandlesShareOneClientResources() throws Exception {
        ClientResources shared = DefaultClientResources.create();
        try {
            var connector = new RedisConnector(shared);
            var d = TestRedis.def();
            var a = (RedisHandle) connector.open(d, TestRedis.policy(d));
            var b = (RedisHandle) connector.open(d, TestRedis.policy(d));
            // 每个句柄在共享资源上派生一份（只换了读取上限），线程池仍是同一套
            assertSame(shared.eventExecutorGroup(), a.resources().eventExecutorGroup());
            assertSame(shared.eventExecutorGroup(), b.resources().eventExecutorGroup());
            assertSame(shared.eventLoopGroupProvider(), a.resources().eventLoopGroupProvider());
            assertSame(shared.timer(), b.resources().timer());
            // H8：派生资源可以单独关闭，共享的线程池不受影响
            a.resources().shutdown(0, 2, java.util.concurrent.TimeUnit.SECONDS).get();
            assertFalse(shared.eventExecutorGroup().isShuttingDown());
            a.close();
            b.close();
            // 句柄关闭不关共享资源，之后还能再开
            assertFalse(shared.eventExecutorGroup().isShuttingDown());
            try (var c = connector.open(d, TestRedis.policy(d))) {
                assertDoesNotThrow(c::ping);
            }
        } finally {
            shared.shutdown();
        }
    }

    @Test
    void h5KeyLevelNopermDoesNotDisableTheEstimate() {
        TestRedis.cli("ACL", "SETUSER", "own_only", "on", "nopass", "~own:*", "+@read", "+@connection");
        String big = "z".repeat(2 * 1024 * 1024);
        try (var client = io.lettuce.core.RedisClient.create(io.lettuce.core.RedisURI.create(
                TestRedis.CONTAINER.getHost(), TestRedis.CONTAINER.getMappedPort(6379)));
             var raw = client.connect()) {
            raw.sync().hset("own:bigh", Map.of("f", big));
        }
        var d = def(Map.of("nodes", TestRedis.CONTAINER.getHost() + ":" + TestRedis.CONTAINER.getMappedPort(6379),
                "username", "own_only"), Map.of());
        var oneMb = new com.mcphub.core.GuardPolicy(200, 1000, 5, com.mcphub.core.PrecheckMode.OFF, 100000L, 1000,
                2000, 256 * 1024, true, List.of(), 1024 * 1024);
        try (var h = (RedisHandle) new RedisConnector().open(d, oneMb)) {
            // 访问范围外的 key 被拒（key 级 NOPERM），不能因此关掉 MEMORY USAGE 估算
            var e = assertThrows(ToolUserException.class, () -> h.execute("LINDEX", List.of("other", "0")));
            assertEquals(RedisHandle.NO_PERM, e.getMessage());
            var big2 = assertThrows(com.mcphub.core.GuardRejectedException.class,
                    () -> h.execute("HGETALL", List.of("own:bigh")));
            assertEquals("VALUE_TOO_LARGE", big2.rule());
        } finally {
            TestRedis.cli("DEL", "own:bigh");
        }
    }

    @Test
    void h5TlsOffIgnoresCaField() {
        var d = def(Map.of("nodes", TestRedis.CONTAINER.getHost() + ":" + TestRedis.CONTAINER.getMappedPort(6379),
                "tls", "false", "tlsCaCert", "not a pem", "tlsVerifyHostname", "false"), Map.of());
        assertDoesNotThrow(() -> ping(d));
    }

    @Test
    void h5HardLimitAlsoWorksOverTls() {
        // TLS 时读取上限装在解密之后：写入一个 2 MB 元素，上限 1 MB 时被中止
        var uri = io.lettuce.core.RedisURI.Builder.redis("127.0.0.1", tlsRedis.getMappedPort(6379)).withSsl(true)
                .build();
        try (var client = io.lettuce.core.RedisClient.create(uri)) {
            client.setOptions(io.lettuce.core.ClientOptions.builder()
                    .sslOptions(RedisConnector.sslOptions(tls.caPem)).build());
            try (var raw = client.connect()) {
                raw.sync().del("tl");
                raw.sync().rpush("tl", "a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "y".repeat(2 * 1024 * 1024));
            }
        }
        var d = tlsDef("127.0.0.1", Map.of("tlsCaCert", tls.caPem));
        var oneMb = new com.mcphub.core.GuardPolicy(200, 1000, 5, com.mcphub.core.PrecheckMode.OFF, 100000L, 1000,
                2000, 256 * 1024, true, List.of(), 1024 * 1024);
        try (var h = (RedisHandle) new RedisConnector().open(d, oneMb)) {
            var e = assertThrows(ToolUserException.class, () -> h.execute("LINDEX", List.of("tl", "-1")));
            assertTrue(e.getMessage().contains("超过读取上限") && e.getMessage().contains("已中止"), e.getMessage());
            assertEquals("a", h.execute("LINDEX", List.of("tl", "0")));
        }
    }

    @Test
    void h8LegacyHostnameOffWithoutCaStillOpensWithWarning() {
        // 升级前保存的「启用 TLS、关闭主机名校验、不填 CA」的数据源：打开时只告警，不报配置错误
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RedisConnector.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var thrown = assertThrows(Throwable.class,
                    () -> ping(tlsDef("localhost", Map.of("tlsVerifyHostname", "false"))));
            // 失败来自证书不受信任（JVM 信任库不认测试 CA），而不是配置校验
            assertFalse(thrown instanceof IllegalArgumentException, thrown.toString());
            assertTrue(appender.list.stream().anyMatch(ev -> ev.getLevel() == ch.qos.logback.classic.Level.WARN
                    && ev.getFormattedMessage().contains("CA")), appender.list.toString());
        } finally {
            logger.detachAppender(appender);
        }
    }
}
