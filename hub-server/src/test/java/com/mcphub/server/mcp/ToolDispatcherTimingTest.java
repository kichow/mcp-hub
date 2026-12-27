package com.mcphub.server.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mcphub.core.Caller;
import com.mcphub.core.HubTool;
import com.mcphub.server.admin.PermissionService;
import com.mcphub.server.audit.AuditWriter;
import com.mcphub.server.runtime.ConnectorRegistry;
import com.mcphub.server.runtime.DatasourceRuntime;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * C6：数据源不存在时也做一次与权限检查等价的查库，未授权和不存在的响应耗时没有可测的差别。
 */
class ToolDispatcherTimingTest {

    @Test
    void c6MissingDatasourceStillQueriesPermissions() {
        ConnectorRegistry registry = mock(ConnectorRegistry.class);
        DatasourceRuntime runtime = mock(DatasourceRuntime.class);
        PermissionService permissions = mock(PermissionService.class);
        HubTool tool = mock(HubTool.class);
        when(tool.name()).thenReturn("sql_query");
        when(tool.toolGroup()).thenReturn("sql");
        when(registry.tool("sql_query")).thenReturn(Optional.of(tool));
        when(runtime.find("nope")).thenReturn(Optional.empty());
        ToolDispatcher dispatcher = new ToolDispatcher(registry, runtime, permissions, mock(AuditWriter.class));
        DispatchOutcome o = dispatcher.dispatch("sql_query", Map.of("datasource", "nope", "sql", "SELECT 1"),
                new Caller(7, "u"), null);
        assertTrue(o.error());
        assertEquals("数据源 nope 不存在、已停用或无权访问", ((Map<?, ?>) o.content()).get("error"));
        verify(permissions).granted(argThat(c -> c.tokenId() == 7L), anyLong());
    }
}
