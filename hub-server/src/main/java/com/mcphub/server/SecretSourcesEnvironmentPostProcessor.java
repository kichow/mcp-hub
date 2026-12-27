package com.mcphub.server;

import com.mcphub.server.crypto.MasterKey;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * 统一密钥来源，在配置加载之后执行：
 * <ol>
 *   <li>HUB_MASTER_KEY、HUB_ADMIN_PASSWORD、HUB_DB_PASSWORD、HUB_FEISHU_APP_SECRET 支持 *_FILE 形式（如 Docker secrets）：读文件内容、去掉末尾换行，
 *       作为同名变量放在最高优先级；同时设置两种形式时启动失败。</li>
 *   <li>MCP 请求状态签名密钥从 hub.master-key（与 MasterKey Bean 同一来源）派生，多实例一致；已显式配置时不覆盖。</li>
 * </ol>
 */
public class SecretSourcesEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    // 支持 *_FILE 的变量
    static final List<String> FILE_VARIABLES = List.of("HUB_MASTER_KEY", "HUB_ADMIN_PASSWORD", "HUB_DB_PASSWORD",
            "HUB_FEISHU_APP_SECRET");
    // 请求状态签名密钥的配置项
    static final String STATE_SECRET_PROP = "spring.ai.mcp.server.modern.request-state-secret";
    private static final String FILE_SUFFIX = "_FILE";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> fromFiles = new LinkedHashMap<>();
        for (String name : FILE_VARIABLES) {
            String file = environment.getProperty(name + FILE_SUFFIX);
            if (file == null || file.isBlank()) {
                continue;
            }
            String direct = environment.getProperty(name);
            if (direct != null && !direct.isBlank()) {
                throw new IllegalStateException(name + " 与 " + name + FILE_SUFFIX + " 只能设置一个");
            }
            fromFiles.put(name, read(name + FILE_SUFFIX, file.trim()));
        }
        if (!fromFiles.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource("hubSecretFiles", fromFiles));
        }
        deriveStateSecret(environment);
    }

    // 主密钥合法时派生请求状态签名密钥；缺失或非法时不处理，由 MasterKey Bean 报出指明 HUB_MASTER_KEY 的错误
    private static void deriveStateSecret(ConfigurableEnvironment environment) {
        String explicit = environment.getProperty(STATE_SECRET_PROP);
        if (explicit != null && !explicit.isBlank()) {
            return;
        }
        MasterKey key;
        try {
            key = MasterKey.fromEnv(environment.getProperty("hub.master-key"));
        } catch (IllegalStateException e) {
            return;
        }
        environment.getPropertySources().addFirst(new MapPropertySource("hubRequestStateSecret",
                Map.of(STATE_SECRET_PROP, Base64.getEncoder().encodeToString(key.derive("mcp-request-state")))));
    }

    // 读取文件内容，只去掉末尾的换行（\n、\r\n），保留其他字符
    private static String read(String variable, String path) {
        String content;
        try {
            content = Files.readString(Path.of(path), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            throw new IllegalStateException("读取 " + variable + " 指定的文件失败：" + path, e);
        }
        int end = content.length();
        while (end > 0 && (content.charAt(end - 1) == '\n' || content.charAt(end - 1) == '\r')) {
            end--;
        }
        return content.substring(0, end);
    }

    @Override
    public int getOrder() {
        // 在配置文件加载之后执行，才能读到 application.yml 和环境变量
        return Ordered.LOWEST_PRECEDENCE;
    }
}
