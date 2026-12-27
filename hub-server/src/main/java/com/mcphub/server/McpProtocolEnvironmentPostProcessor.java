package com.mcphub.server;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * 启动时校验 MCP 协议配置（HUB_MCP_PROTOCOL）：只接受 MODERN 或 STATELESS，忽略大小写，统一成大写后再交给 Spring AI。
 */
public class McpProtocolEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    // Spring AI 选择协议的配置项，application.yml 里取自 HUB_MCP_PROTOCOL
    static final String PROTOCOL_PROP = "spring.ai.mcp.server.protocol";
    // 允许的协议取值
    private static final Set<String> ALLOWED = Set.of("MODERN", "STATELESS");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String raw = environment.getProperty(PROTOCOL_PROP);
        // 没有任何来源配置协议时沿用 Spring AI 的默认值
        if (raw == null) {
            return;
        }
        // 规范化后的值放在最高优先级，Spring AI 和条件注解读到的都是大写值
        environment.getPropertySources().addFirst(
                new MapPropertySource("hubMcpProtocol", Map.of(PROTOCOL_PROP, normalize(raw))));
    }

    /**
     * 校验并规范化协议取值。
     *
     * @param raw 配置的原始值
     * @return 大写的 MODERN 或 STATELESS
     * @throws IllegalStateException 取值为空或不是这两个之一时，启动失败
     */
    static String normalize(String raw) {
        String value = raw.trim().toUpperCase(Locale.ROOT);
        // SSE、STREAMABLE 等 Spring AI 支持但平台未适配的协议、以及空值一律拒绝
        if (!ALLOWED.contains(value)) {
            throw new IllegalStateException("HUB_MCP_PROTOCOL 取值不合法：\"" + raw + "\"，只能是 MODERN 或 STATELESS");
        }
        return value;
    }

    @Override
    public int getOrder() {
        // 在配置文件加载之后执行，才能读到 application.yml 和环境变量解析后的值
        return Ordered.LOWEST_PRECEDENCE;
    }
}
