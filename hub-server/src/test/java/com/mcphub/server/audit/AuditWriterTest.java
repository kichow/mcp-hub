package com.mcphub.server.audit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.mcphub.core.Caller;
import com.mcphub.core.HubTool;
import com.mcphub.core.ToolResult;
import com.mcphub.server.admin.PermissionService;
import com.mcphub.server.mcp.DispatchOutcome;
import com.mcphub.server.mcp.ToolDispatcher;
import com.mcphub.server.runtime.ConnectorRegistry;
import com.mcphub.server.runtime.DatasourceRuntime;
import com.mcphub.server.store.AuditRepository;
import com.mcphub.server.store.AuditRow;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class AuditWriterTest {

    private final AuditRepository repository = mock(AuditRepository.class);
    private final AuditWriter writer = new AuditWriter(repository);
    private final Logger log = (Logger) LoggerFactory.getLogger(AuditWriter.class);
    private final ListAppender<ILoggingEvent> captured = new ListAppender<>();

    @BeforeEach
    void setUp() {
        // 预期内的错误日志只收集、不打印，保持测试输出干净
        captured.start();
        log.addAppender(captured);
        log.setAdditive(false);
        // 模拟停机：执行器已关闭，之后的提交会被拒绝
        writer.shutdown();
    }

    @AfterEach
    void tearDown() {
        log.detachAppender(captured);
        log.setAdditive(true);
    }

    @Test
    void c10WriteAfterShutdownIsSynchronous() {
        AuditRow row = new AuditRow(1L, "u", "t", null, null, null, null, 0, null, "SUCCESS", null, null, null, null);
        assertDoesNotThrow(() -> writer.write(row));
        // 停机后不再排队，直接同步写入
        verify(repository).insert(row);
        assertEquals(0, captured.list.size());
    }

    @Test
    void dispatchOutcomeUnaffectedAfterShutdown() {
        HubTool tool = mock(HubTool.class);
        when(tool.name()).thenReturn("stub");
        when(tool.call(any())).thenReturn(new ToolResult("ok", null, List.of()));
        ConnectorRegistry registry = mock(ConnectorRegistry.class);
        when(registry.tool("stub")).thenReturn(Optional.of(tool));
        ToolDispatcher dispatcher = new ToolDispatcher(registry, mock(DatasourceRuntime.class),
                mock(PermissionService.class), writer);
        DispatchOutcome outcome = dispatcher.dispatch("stub", Map.of(), new Caller(1, "u"), null);
        assertFalse(outcome.error());
        assertEquals(Map.of("result", "ok"), outcome.content());
        verify(repository).insert(any());
    }
}
