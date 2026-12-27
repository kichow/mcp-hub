package com.mcphub.server.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mcphub.core.Caller;
import com.mcphub.core.Connector;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.HubTool;
import com.mcphub.core.Schemas;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolResult;
import com.mcphub.server.admin.PermissionService;
import com.mcphub.server.audit.AuditWriter;
import com.mcphub.server.runtime.ConnectorRegistry;
import com.mcphub.server.runtime.DatasourceRuntime;
import com.mcphub.server.store.AuditRow;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

class ToolDispatcherTest {

    private static final Pattern REQUEST_ID = Pattern.compile("（请求编号 ([0-9a-f-]{36})）$");

    private final ConnectorRegistry registry = mock(ConnectorRegistry.class);
    private final AuditWriter audit = mock(AuditWriter.class);
    private final HubTool tool = mock(HubTool.class);
    private final ToolDispatcher dispatcher = new ToolDispatcher(registry, mock(DatasourceRuntime.class),
            mock(PermissionService.class), audit);
    private final Logger log = (Logger) LoggerFactory.getLogger(ToolDispatcher.class);
    private final ListAppender<ILoggingEvent> captured = new ListAppender<>();

    @BeforeEach
    void setUp() {
        // 不针对数据源的工具，直接执行
        when(tool.name()).thenReturn("stub");
        when(registry.tool("stub")).thenReturn(Optional.of(tool));
        // 预期内的错误日志只收集、不打印，保持测试输出干净
        captured.start();
        log.addAppender(captured);
        log.setAdditive(false);
    }

    @AfterEach
    void tearDown() {
        log.detachAppender(captured);
        log.setAdditive(true);
    }

    private DispatchOutcome call() {
        return dispatcher.dispatch("stub", Map.of(), new Caller(1, "u"), "10.0.0.1");
    }

    @SuppressWarnings("unchecked")
    private static String error(DispatchOutcome o) {
        assertTrue(o.error());
        return (String) ((Map<String, Object>) o.content()).get("error");
    }

    @Test
    void auditSummaryFailureNeverFallsBackToRawArguments() {
        when(tool.call(any())).thenReturn(new ToolResult("ok", 1, List.of()));
        when(tool.auditText(any())).thenThrow(new IllegalArgumentException("格式异常"));
        var result = dispatcher.dispatch("stub", Map.of("traceId", "private-identifier"), new Caller(1, "u"), null);
        assertFalse(result.error());
        var row = ArgumentCaptor.forClass(AuditRow.class);
        verify(audit).write(row.capture());
        assertEquals("SUCCESS", row.getValue().outcome());
        assertFalse(row.getValue().statement().contains("private-identifier"));
    }

    @Test
    void driverErrorsKeepTheRequestIdAndMaskNestedAndSuppressedCredentials() {
        var runtime = mock(DatasourceRuntime.class);
        var permissions = mock(PermissionService.class);
        var d = new ToolDispatcher(registry, runtime, permissions, audit);
        when(tool.toolGroup()).thenReturn("sql");
        when(tool.inputSchema()).thenReturn(Schemas.object(Map.of()));
        var connector = mock(Connector.class);
        when(connector.toolGroup()).thenReturn("sql");
        when(registry.find("mysql")).thenReturn(Optional.of(connector));
        var def = new DatasourceDef(5, "db", "库", "mysql", Env.TEST, null, Map.of(),
                Map.of("password", "private-password", "key", "private-password-extra"),
                GuardOverrides.none(), true, false, 1);
        when(runtime.find("db")).thenReturn(Optional.of(def));
        var caller = new Caller(1, "u");
        when(permissions.effective(caller, def)).thenReturn(Optional.of(DataPermission.readOnly()));
        var cause = new IllegalStateException("driver failed", new IllegalArgumentException("private-password"));
        cause.addSuppressed(new IllegalStateException("close failed private-password-extra"));
        when(runtime.handle(def)).thenThrow(cause);
        var result = d.dispatch("stub", Map.of("datasource", "db"), caller, null);
        assertFalse(error(result).contains("private-password"));
        assertEquals(1, captured.list.size());
        var emitted = captured.list.getFirst();
        String text = emitted.getFormattedMessage();
        if (emitted.getThrowableProxy() != null) {
            text += ch.qos.logback.classic.spi.ThrowableProxyUtil.asString(emitted.getThrowableProxy());
        }
        assertTrue(text.contains(result.requestId()));
        assertTrue(text.contains("driver failed"));
        assertFalse(text.contains("private-password"));
        assertFalse(text.contains("-extra"));
    }

    @Test
    void errorFromToolBecomesGenericMessageAndIsAudited() {
        when(tool.call(any())).thenThrow(new StackOverflowError("deep"));
        String message = error(call());
        Matcher m = REQUEST_ID.matcher(message);
        assertTrue(message.startsWith("数据源连接或执行失败，请联系管理员查看服务端日志"), message);
        assertTrue(m.find(), message);
        assertFalse(message.contains("deep"));
        assertEquals(1, captured.list.size());
        assertEquals(Level.ERROR, captured.list.getFirst().getLevel());
        assertTrue(captured.list.getFirst().getFormattedMessage().contains(m.group(1)));
        ArgumentCaptor<AuditRow> row = ArgumentCaptor.forClass(AuditRow.class);
        verify(audit).write(row.capture());
        assertEquals("ERROR", row.getValue().outcome());
        assertEquals(message, row.getValue().errorMessage());
    }

    @Test
    void interruptedCauseKeepsInterruptFlag() {
        when(tool.call(any())).thenThrow(new IllegalStateException("命令执行被中断", new InterruptedException()));
        try {
            error(call());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            // 清掉中断标记，避免影响后续测试
            Thread.interrupted();
        }
    }

    @Test
    void auditFailureDoesNotReplaceResult() {
        when(tool.call(any())).thenReturn(new ToolResult(List.of("ok"), 1, List.of()));
        doThrow(new RejectedExecutionException("closed")).when(audit).write(any());
        DispatchOutcome outcome = call();
        assertFalse(outcome.error());
        assertEquals(Map.of("result", List.of("ok"), "rowCount", 1), outcome.content());
        assertEquals(1, captured.list.size());
        assertTrue(captured.list.getFirst().getFormattedMessage().contains("提交审计失败"));
    }

    @Test
    void c7SqlOverDefaultLimitRejectedBeforeCall() {
        DispatchOutcome o = dispatcher.dispatch("stub", Map.of("sql", "x".repeat(262_145)), new Caller(1, "u"), null);
        assertTrue(o.error());
        assertEquals("PARSE_ERROR", ((Map<?, ?>) o.content()).get("rule"));
        assertTrue(error(o).contains("262144"), error(o));
        verify(tool, never()).call(any());
        ArgumentCaptor<AuditRow> row = ArgumentCaptor.forClass(AuditRow.class);
        verify(audit).write(row.capture());
        assertEquals("REJECTED", row.getValue().outcome());
        assertEquals("PARSE_ERROR", row.getValue().rule());
    }

    @Test
    void c7SqlAtLimitAccepted() {
        when(tool.call(any())).thenReturn(new ToolResult("ok", null, List.of()));
        assertFalse(dispatcher.dispatch("stub", Map.of("sql", "x".repeat(262_144)), new Caller(1, "u"), null).error());
    }

    @Test
    void c7OtherStringArgsLimited() {
        String big = "k".repeat(65_537);
        assertEquals("参数 pattern 过长（超过 65536 个字符）",
                error(dispatcher.dispatch("stub", Map.of("pattern", big), new Caller(1, "u"), null)));
        assertEquals("参数 args 过长（超过 65536 个字符）",
                error(dispatcher.dispatch("stub", Map.of("args", List.of("a", big)), new Caller(1, "u"), null)));
        verify(tool, never()).call(any());
    }

    @Test
    void effectivePermissionReachesToolAndWriteInfoIsAudited() {
        DatasourceRuntime runtime = mock(DatasourceRuntime.class);
        PermissionService permissions = mock(PermissionService.class);
        ToolDispatcher d = new ToolDispatcher(registry, runtime, permissions, audit);
        HubTool write = mock(HubTool.class);
        when(write.name()).thenReturn("sql_execute");
        when(write.toolGroup()).thenReturn("sql");
        when(write.inputSchema()).thenReturn(Schemas.object(Map.of()));
        when(registry.tool("sql_execute")).thenReturn(Optional.of(write));
        Connector connector = mock(Connector.class);
        when(connector.toolGroup()).thenReturn("sql");
        when(registry.find("mysql")).thenReturn(Optional.of(connector));
        DatasourceDef def = new DatasourceDef(5, "db", "库", "mysql", Env.TEST, null, Map.of(), Map.of(),
                GuardOverrides.none(), true, false, 1);
        when(runtime.find("db")).thenReturn(Optional.of(def));
        Caller caller = new Caller(1, "u", 3L, "张三（zs）");
        DataPermission p = new DataPermission(Set.of("SELECT", "UPDATE"), Set.of(), Set.of("shop"), false);
        when(permissions.effective(caller, def)).thenReturn(Optional.of(p));
        when(write.call(any())).thenReturn(new ToolResult(Map.of("affectedRows", 2L), 2, List.of(), "UPDATE", 2L));
        assertFalse(d.dispatch("sql_execute", Map.of("datasource", "db", "sql", "UPDATE t SET a = 1 WHERE id = 1"),
                caller, null).error());
        ArgumentCaptor<ToolInvocation> inv = ArgumentCaptor.forClass(ToolInvocation.class);
        verify(write).call(inv.capture());
        // 工具拿到的是按人计算的有效权限
        assertEquals(p, inv.getValue().permission());
        ArgumentCaptor<AuditRow> row = ArgumentCaptor.forClass(AuditRow.class);
        verify(audit).write(row.capture());
        assertEquals("SUCCESS", row.getValue().outcome());
        assertEquals("UPDATE", row.getValue().statementKind());
        assertEquals(2L, row.getValue().affectedRows());
        assertEquals(3L, row.getValue().adminId());
        assertEquals("张三（zs）", row.getValue().adminName());
    }

    @Test
    void noEffectivePermissionIsDeniedWithoutCallingTool() {
        DatasourceRuntime runtime = mock(DatasourceRuntime.class);
        PermissionService permissions = mock(PermissionService.class);
        ToolDispatcher d = new ToolDispatcher(registry, runtime, permissions, audit);
        HubTool read = mock(HubTool.class);
        when(read.name()).thenReturn("sql_query");
        when(read.toolGroup()).thenReturn("sql");
        when(registry.tool("sql_query")).thenReturn(Optional.of(read));
        DatasourceDef def = new DatasourceDef(5, "db", "库", "mysql", Env.TEST, null, Map.of(), Map.of(),
                GuardOverrides.none(), true, false, 1);
        when(runtime.find("db")).thenReturn(Optional.of(def));
        when(permissions.effective(any(), any())).thenReturn(Optional.empty());
        assertEquals("数据源 db 不存在、已停用或无权访问",
                error(d.dispatch("sql_query", Map.of("datasource", "db", "sql", "SELECT 1"), new Caller(1, "u"), null)));
        verify(read, never()).call(any());
        ArgumentCaptor<AuditRow> row = ArgumentCaptor.forClass(AuditRow.class);
        verify(audit).write(row.capture());
        assertEquals("DENIED", row.getValue().outcome());
    }
}
