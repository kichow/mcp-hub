package com.mcphub.server;

import com.mcphub.server.crypto.MasterKey;
import com.mcphub.server.mcp.DispatchLimits;
import java.util.TimeZone;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * MCP 聚合平台入口。主密钥、请求状态签名密钥和 *_FILE 形式的密钥由 {@link SecretSourcesEnvironmentPostProcessor} 统一处理。
 */
@SpringBootApplication
@EnableConfigurationProperties({HubProperties.class, DispatchLimits.class})
@EnableScheduling
public class HubApplication {

    public static void main(String[] args) {
        // 时区固定为 UTC，业务时间一律按 UTC 存取
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(HubApplication.class, args);
    }

    /**
     * 主密钥 Bean，缺失或非法时启动失败并提示 HUB_MASTER_KEY。
     *
     * @param base64 hub.master-key（来自 HUB_MASTER_KEY 或 HUB_MASTER_KEY_FILE）
     * @return 主密钥
     */
    @Bean
    MasterKey masterKey(@Value("${hub.master-key:}") String base64) {
        return MasterKey.fromEnv(base64);
    }
}
