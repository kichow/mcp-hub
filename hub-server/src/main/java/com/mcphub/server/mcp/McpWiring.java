package com.mcphub.server.mcp;

import com.mcphub.core.Caller;
import com.mcphub.core.HubTool;
import com.mcphub.core.ResultPage;
import com.mcphub.server.runtime.ConnectorRegistry;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import io.modelcontextprotocol.server.McpTransportContextExtractor;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.customizer.McpServerCustomizer;
import org.springframework.ai.mcp.server.webmvc.transport.WebMvcStatelessServerTransport;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.ServerRequest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 把平台工具接到 MCP 服务端：按协议注册工具，并把鉴权过滤器认出的调用方通过传输上下文交给工具处理函数。
 */
@Configuration(proxyBeanMethods = false)
public class McpWiring {

    private static final Logger LOG = LoggerFactory.getLogger(McpWiring.class);

    // 传输上下文里调用方的键
    static final String CALLER_KEY = "caller";
    // 传输上下文里客户端 IP 的键
    static final String CLIENT_IP_KEY = "clientIp";
    // 选择 MCP 协议的配置项，取值 MODERN（默认）或 STATELESS，来自 HUB_MCP_PROTOCOL
    private static final String PROTOCOL_PROP = "spring.ai.mcp.server.protocol";
    // 传输上下文里没有调用方时返回的错误文本
    private static final String UNAUTHENTICATED = "未认证";

    private final ConnectorRegistry registry;
    private final ToolDispatcher dispatcher;
    private final JsonMapper json;

    public McpWiring(ConnectorRegistry registry, ToolDispatcher dispatcher, JsonMapper json) {
        this.registry = registry;
        this.dispatcher = dispatcher;
        this.json = json;
    }

    /**
     * 两种协议共用的上下文提取：从请求属性取鉴权过滤器放入的调用方和客户端 IP。
     * MODERN 协议的自动配置直接使用这个 Bean。
     *
     * @return 上下文提取器
     */
    @Bean
    McpTransportContextExtractor<ServerRequest> hubTransportContextExtractor() {
        return request -> {
            Map<String, Object> values = new HashMap<>();
            // 属性缺失时不放键（传输上下文不接受空值），处理函数据此返回未认证
            request.attribute(TokenAuthFilter.CALLER_ATTR).ifPresent(c -> values.put(CALLER_KEY, c));
            request.attribute(TokenAuthFilter.CLIENT_IP_ATTR).ifPresent(ip -> values.put(CLIENT_IP_KEY, ip));
            return McpTransportContext.create(values);
        };
    }

    /**
     * STATELESS 协议的传输层不读提取器 Bean，通过定制器注册同一个提取器。
     *
     * @param extractor 上下文提取器
     * @return 传输层定制器
     */
    @Bean
    McpServerCustomizer<WebMvcStatelessServerTransport.Builder> hubStatelessContextExtractor(
            McpTransportContextExtractor<ServerRequest> extractor) {
        return builder -> builder.contextExtractor(extractor);
    }

    /**
     * MODERN（2026-07-28）协议的工具列表，未配置协议时默认使用。
     *
     * @return 全部平台工具
     */
    @Bean
    @ConditionalOnProperty(name = PROTOCOL_PROP, havingValue = "MODERN", matchIfMissing = true)
    List<McpSyncTool> hubModernTools() {
        return registry.tools().stream().map(this::modernTool).toList();
    }

    /**
     * STATELESS（上一版无状态）协议的工具列表。
     *
     * @return 全部平台工具
     */
    @Bean
    @ConditionalOnProperty(name = PROTOCOL_PROP, havingValue = "STATELESS")
    List<McpStatelessServerFeatures.SyncToolSpecification> hubStatelessTools() {
        return registry.tools().stream().map(this::statelessTool).toList();
    }

    /**
     * 转换成新协议的工具：定义沿用平台工具的名称、描述和入参 Schema，按工具是否只读标注只读和破坏性提示。
     *
     * @param tool 平台工具
     * @return 新协议的工具
     */
    private McpSyncTool modernTool(HubTool tool) {
        var definition = io.modelcontextprotocol.modern.McpSchema.Tool.builder(tool.name(), tool.inputSchema())
                .description(tool.description())
                .annotations(io.modelcontextprotocol.modern.McpSchema.ToolAnnotations.builder()
                        .readOnlyHint(tool.readOnly()).destructiveHint(!tool.readOnly()).build())
                .build();
        return McpSyncTool.of(definition, (ctx, request) -> {
            // 调用方在传输上下文里，结果包装成一段文本内容并带上是否出错
            Reply reply = call(ctx.transportContext(), request.name(), request.arguments());
            return McpSyncResponse.result(io.modelcontextprotocol.modern.McpSchema.CallToolResult.builder()
                    .addContent(io.modelcontextprotocol.modern.McpSchema.TextContent.builder(reply.text()).build())
                    .isError(reply.error())
                    .build());
        });
    }

    /**
     * 转换成上一版无状态协议的工具：定义沿用平台工具的名称、描述和入参 Schema，按工具是否只读标注只读和破坏性提示。
     *
     * @param tool 平台工具
     * @return 上一版协议的工具
     */
    private McpStatelessServerFeatures.SyncToolSpecification statelessTool(HubTool tool) {
        McpSchema.Tool definition = McpSchema.Tool.builder()
                .name(tool.name())
                .description(tool.description())
                .inputSchema(tool.inputSchema())
                .annotations(McpSchema.ToolAnnotations.builder().readOnlyHint(tool.readOnly())
                        .destructiveHint(!tool.readOnly()).build())
                .build();
        return McpStatelessServerFeatures.SyncToolSpecification.builder()
                .tool(definition)
                .callHandler((ctx, request) -> {
                    // 处理函数直接拿到传输上下文，结果同样包装成一段文本内容
                    Reply reply = call(ctx, request.name(), request.arguments());
                    return McpSchema.CallToolResult.builder().addTextContent(reply.text()).isError(reply.error())
                            .build();
                })
                .build();
    }

    /**
     * 两种协议共用的调用逻辑：从传输上下文取调用方和 IP，交给分发器，结果序列化成一段 JSON 文本。
     *
     * @param ctx  传输上下文
     * @param name 工具名
     * @param args 调用参数，可为 null
     * @return 是否出错和文本内容
     */
    Reply call(McpTransportContext ctx, String name, Map<String, Object> args) {
        // 鉴权过滤器保证有调用方；万一缺失（如过滤器未覆盖到）只返回未认证，不执行工具
        if (!(ctx.get(CALLER_KEY) instanceof Caller caller)) {
            return new Reply(true, UNAUTHENTICATED);
        }
        // 授权、参数检查、脱敏和审计都在分发器里完成，这里只做协议适配
        String clientIp = ctx.get(CLIENT_IP_KEY) instanceof String ip ? ip : null;
        DispatchOutcome outcome = dispatcher.dispatch(name, args, caller, clientIp);
        try {
            // SQL 读取结果沿用字节计量的编码。错误、写操作和其他工具保留应用的 JSON 配置。
            boolean sqlRead = !outcome.error() && registry.tool(name)
                    .filter(tool -> tool.readOnly() && "sql".equals(tool.toolGroup())).isPresent();
            String text = sqlRead ? ResultPage.jsonText(outcome.content()) : json.writeValueAsString(outcome.content());
            return new Reply(outcome.error(), text);
        } catch (Throwable e) {
            // 序列化异常可能带结果原文，日志只保留请求编号、工具名和异常类型。
            // 沿用分发器生成的编号，管理员能按它找到审计记录（审计已按分发结果提交，不再改写）
            String requestId = outcome.requestId() != null ? outcome.requestId() : UUID.randomUUID().toString();
            LOG.error("工具结果序列化失败，请求编号 {}，工具 {}，异常类型 {}", requestId, name, e.getClass().getName());
            return new Reply(true, json.writeValueAsString(Map.of("error", ToolDispatcher.internalError(requestId))));
        }
    }

    /**
     * 一次工具调用返回给客户端的内容。
     *
     * @param error 是否为错误结果
     * @param text  文本内容
     */
    record Reply(boolean error, String text) {
    }
}
