package com.mcphub.server.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mcphub.core.Caller;
import com.mcphub.core.HubTool;
import com.mcphub.core.ResultPage;
import com.mcphub.core.Schemas;
import com.mcphub.jdbc.Column;
import com.mcphub.jdbc.QueryResult;
import com.mcphub.jdbc.SqlToolProvider;
import com.mcphub.server.runtime.ConnectorRegistry;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.spec.McpSchema;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.json.JsonMapper;

class McpWiringTest {

    private final ToolDispatcher dispatcher = mock(ToolDispatcher.class);
    private final ConnectorRegistry registry = mock(ConnectorRegistry.class);
    private McpWiring wiring;

    @BeforeEach
    void setUp() {
        HubTool tool = mock(HubTool.class);
        when(tool.name()).thenReturn("sql_query");
        when(tool.description()).thenReturn("查询");
        when(tool.inputSchema()).thenReturn(Schemas.object(Map.of()));
        when(registry.tools()).thenReturn(List.of(tool));
        for (HubTool sql : new SqlToolProvider().tools()) {
            when(registry.tool(sql.name())).thenReturn(Optional.of(sql));
        }
        wiring = new McpWiring(registry, dispatcher, JsonMapper.builder().build());
    }

    @Test
    void statelessHandlerWithoutCallerIsUnauthenticated() {
        var spec = wiring.hubStatelessTools().getFirst();
        McpSchema.CallToolResult result = spec.callHandler()
                .apply(McpTransportContext.EMPTY, new McpSchema.CallToolRequest("sql_query", Map.of()));
        assertTrue(result.isError());
        assertEquals("未认证", ((McpSchema.TextContent) result.content().getFirst()).text());
        verifyNoInteractions(dispatcher);
    }

    @Test
    void modernHandlerWithoutCallerIsUnauthenticated() {
        McpRequestContext ctx = mock(McpRequestContext.class);
        when(ctx.transportContext()).thenReturn(McpTransportContext.EMPTY);
        var request = io.modelcontextprotocol.modern.McpSchema.CallToolRequest.builder("sql_query").build();
        var response = wiring.hubModernTools().getFirst().handler().call(ctx, request);
        var result = (io.modelcontextprotocol.modern.McpSchema.CallToolResult)
                ((McpSyncResponse.Result<?>) response).result();
        assertTrue(result.isError());
        assertEquals("未认证",
                ((io.modelcontextprotocol.modern.McpSchema.TextContent) result.content().getFirst()).text());
        verifyNoInteractions(dispatcher);
    }

    @Test
    void resultTextUsesTheBudgetEncodingEvenIfTheApplicationEscapesUnicode() {
        JsonMapper configured = JsonMapper.builder().enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();
        var result = new QueryResult(List.of(new Column("v", "VARCHAR")), List.of(List.of("中".repeat(50))),
                false, null, List.of());
        assertTrue(ResultPage.jsonBytes(result) <= 300);
        assertTrue(configured.writeValueAsBytes(result).length > 300);
        when(dispatcher.dispatch(any(), any(), any(), any()))
                .thenReturn(new DispatchOutcome(false, Map.of("result", result), "query"));
        var endpoint = new McpWiring(registry, dispatcher, configured);
        int envelope = "{\"result\":}".getBytes(StandardCharsets.UTF_8).length;
        for (String name : List.of("sql_query", "sql_explain", "sql_describe_table", "sql_list_tables")) {
            var reply = endpoint.call(McpTransportContext.create(Map.of("caller", new Caller(1, "u"))),
                    name, Map.of());
            assertFalse(reply.error());
            assertEquals(ResultPage.jsonBytes(result), reply.text().getBytes(StandardCharsets.UTF_8).length - envelope);
        }
    }

    @Test
    void otherToolsKeepTheApplicationsJsonSettings() {
        JsonMapper configured = JsonMapper.builder().enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();
        var content = Map.of("result", "中文");
        when(dispatcher.dispatch(any(), any(), any(), any()))
                .thenReturn(new DispatchOutcome(false, content, "other"));
        var endpoint = new McpWiring(registry, dispatcher, configured);
        for (String name : List.of("sql_execute", "list_datasources")) {
            var reply = endpoint.call(McpTransportContext.create(Map.of("caller", new Caller(1, "u"))),
                    name, Map.of());
            assertFalse(reply.error());
            assertEquals(configured.writeValueAsString(content), reply.text());
        }
    }

    @Test
    void unserializableResultBecomesGenericError() {
        String requestId = "0f8e2c4a-1b3d-4e5f-8a9b-0c1d2e3f4a5b";
        when(dispatcher.dispatch(any(), any(), any(), any()))
                .thenReturn(new DispatchOutcome(false, Map.of("result", new Exploding()), requestId));
        Logger log = (Logger) LoggerFactory.getLogger(McpWiring.class);
        boolean additive = log.isAdditive();
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        // 预期内的错误日志只收集、不打印，保持测试输出干净
        log.addAppender(captured);
        log.setAdditive(false);
        McpWiring.Reply reply;
        try {
            reply = wiring.call(McpTransportContext.create(Map.of("caller", new Caller(1, "u"))), "sql_query",
                    Map.of());
        } finally {
            log.detachAppender(captured);
            log.setAdditive(additive);
            captured.stop();
        }
        assertTrue(reply.error());
        Matcher m = Pattern.compile(
                "^\\{\"error\":\"数据源连接或执行失败，请联系管理员查看服务端日志（请求编号 ([0-9a-f-]{36})）\"}$")
                .matcher(reply.text());
        assertTrue(m.find(), reply.text());
        // 沿用分发器生成的请求编号，与审计记录里的一致
        assertEquals(requestId, m.group(1));
        assertFalse(reply.text().contains("boom"));
        assertEquals(1, captured.list.size());
        assertEquals(Level.ERROR, captured.list.getFirst().getLevel());
        assertTrue(captured.list.getFirst().getFormattedMessage().contains(m.group(1)));
        assertNull(captured.list.getFirst().getThrowableProxy());
        assertFalse(captured.list.getFirst().getFormattedMessage().contains("boom"));
    }

    // 序列化时取值会抛异常的对象
    static final class Exploding {
        public String getValue() {
            throw new IllegalStateException("boom");
        }
    }
}
