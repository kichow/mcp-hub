package com.mcphub.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.crypto.MasterKey;
import com.mcphub.server.support.MySqlTestBase;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

/**
 * C16：主密钥、初始管理员密码、平台库密码支持 *_FILE；请求状态签名密钥与 MasterKey Bean 从同一来源（hub.master-key）派生。
 */
class SecretSourcesEnvironmentPostProcessorTest {

    private static final String STATE_SECRET = "spring.ai.mcp.server.modern.request-state-secret";

    @TempDir
    Path dir;

    private final SecretSourcesEnvironmentPostProcessor processor = new SecretSourcesEnvironmentPostProcessor();

    // 与 application.yml 一致的占位引用
    private MockEnvironment env() {
        return new MockEnvironment()
                .withProperty("hub.master-key", "${HUB_MASTER_KEY:}")
                .withProperty("hub.admin.initial-password", "${HUB_ADMIN_PASSWORD:}")
                .withProperty("spring.datasource.password", "${HUB_DB_PASSWORD:}");
    }

    private String file(String name, String content) throws Exception {
        Path p = dir.resolve(name);
        Files.writeString(p, content, StandardCharsets.UTF_8);
        return p.toString();
    }

    private static String derived(String key) {
        return Base64.getEncoder().encodeToString(MasterKey.fromEnv(key).derive("mcp-request-state"));
    }

    @Test
    void c16FilesAreReadWithoutTrailingNewline() throws Exception {
        MockEnvironment env = env()
                .withProperty("HUB_MASTER_KEY_FILE", file("key", MySqlTestBase.TEST_MASTER_KEY + "\n"))
                .withProperty("HUB_ADMIN_PASSWORD_FILE", file("admin", "Admin pass 123 \r\n"))
                .withProperty("HUB_DB_PASSWORD_FILE", file("db", "db-secret\n\n"));
        processor.postProcessEnvironment(env, null);
        assertEquals(MySqlTestBase.TEST_MASTER_KEY, env.getProperty("hub.master-key"));
        // 只去掉末尾换行，保留其他空白
        assertEquals("Admin pass 123 ", env.getProperty("hub.admin.initial-password"));
        assertEquals("db-secret", env.getProperty("spring.datasource.password"));
        assertEquals(derived(MySqlTestBase.TEST_MASTER_KEY), env.getProperty(STATE_SECRET));
    }

    @Test
    void c16StateSecretDerivedFromSameSourceAsBean() {
        // 用配置项而不是环境变量给主密钥：请求状态签名密钥也要从它派生
        MockEnvironment env = new MockEnvironment().withProperty("hub.master-key", MySqlTestBase.TEST_MASTER_KEY);
        processor.postProcessEnvironment(env, null);
        assertEquals(derived(MySqlTestBase.TEST_MASTER_KEY), env.getProperty(STATE_SECRET));
    }

    @Test
    void c16ExplicitStateSecretKept() {
        MockEnvironment env = new MockEnvironment().withProperty("hub.master-key", MySqlTestBase.TEST_MASTER_KEY)
                .withProperty(STATE_SECRET, "explicit-secret-explicit-secret-0123");
        processor.postProcessEnvironment(env, null);
        assertEquals("explicit-secret-explicit-secret-0123", env.getProperty(STATE_SECRET));
    }

    @Test
    void c16MissingKeyLeftToBean() {
        // 主密钥缺失或非法时不派生，由 MasterKey Bean 给出指明 HUB_MASTER_KEY 的错误
        MockEnvironment env = env();
        processor.postProcessEnvironment(env, null);
        assertNull(env.getProperty(STATE_SECRET));
    }

    @Test
    void c16BothValueAndFileIsError() throws Exception {
        MockEnvironment env = env().withProperty("HUB_MASTER_KEY", MySqlTestBase.TEST_MASTER_KEY)
                .withProperty("HUB_MASTER_KEY_FILE", file("key", MySqlTestBase.TEST_MASTER_KEY));
        var e = assertThrows(IllegalStateException.class, () -> processor.postProcessEnvironment(env, null));
        assertTrue(e.getMessage().contains("HUB_MASTER_KEY_FILE"), e.getMessage());
    }

    @Test
    void c16UnreadableFileIsError() {
        MockEnvironment env = env().withProperty("HUB_DB_PASSWORD_FILE", dir.resolve("missing").toString());
        var e = assertThrows(IllegalStateException.class, () -> processor.postProcessEnvironment(env, null));
        assertTrue(e.getMessage().contains("HUB_DB_PASSWORD_FILE"), e.getMessage());
    }
}
