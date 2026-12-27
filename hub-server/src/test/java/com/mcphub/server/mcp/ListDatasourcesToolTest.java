package com.mcphub.server.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.mcphub.core.Caller;
import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolUserException;
import com.mcphub.redis.RedisConnector;
import com.mcphub.server.admin.PermissionService;
import com.mcphub.server.runtime.DatasourceRuntime;
import com.mcphub.trace.TempoConnector;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ListDatasourcesToolTest {

    // 测试专用连接器，只用到类型、显示名和工具分组
    private static Connector connector(String type, String displayName, String toolGroup) {
        return new Connector() {
            @Override
            public String type() {
                return type;
            }

            @Override
            public String displayName() {
                return displayName;
            }

            @Override
            public String toolGroup() {
                return toolGroup;
            }

            @Override
            public List<FieldSpec> configFields() {
                return List.of();
            }

            // 允许访问的库取自连接器自己定的配置项，列表工具不能写死配置键
            @Override
            public Set<String> allowedSchemas(Map<String, String> config) {
                String raw = config.get("dbs");
                return raw == null ? Set.of() : java.util.Arrays.stream(raw.split(",")).map(String::trim)
                        .filter(x -> !x.isEmpty()).collect(java.util.stream.Collectors.toSet());
            }

            // 允许查询系统库同样取自连接器自己定的配置项
            @Override
            public boolean systemSchemasReadable(Map<String, String> config) {
                return "yes".equals(config.get("sys"));
            }

            @Override
            public ConnectorHandle open(DatasourceDef def, GuardPolicy policy) {
                throw new UnsupportedOperationException();
            }
        };
    }

    private static ListDatasourcesTool tool(Connector... connectors) {
        return new ListDatasourcesTool(mock(DatasourceRuntime.class), mock(PermissionService.class), List.of(connectors));
    }

    @Test
    void descriptionListsRegisteredToolGroups() {
        String text = tool(connector("foo-db", "Foo 库", "foo"), connector("bar-db", "Bar 库", "foo")).description();
        assertTrue(text.contains("foo_*"), text);
        assertTrue(text.contains("Foo 库"), text);
        assertTrue(text.contains("Bar 库"), text);
        // 平台代码不写死具体的工具分组
        assertFalse(text.contains("sql_*"), text);
        assertFalse(text.contains("redis_*"), text);
    }

    @Test
    void typeFilterHintListsRegisteredTypes() {
        String schema = tool(connector("foo-db", "Foo 库", "foo")).inputSchema().toString();
        assertTrue(schema.contains("foo-db"), schema);
        assertFalse(schema.contains("mysql"), schema);
    }

    private static DatasourceDef def(long id, String code, String type, Map<String, String> config) {
        return new DatasourceDef(id, code, code, type, Env.TEST, null, config, Map.of(), GuardOverrides.none(), true,
                false, 1);
    }

    @Test
    void compactPagesIncludeOnlyCurrentGrantsAndUseAnExclusiveCodeCursor() {
        var runtime = mock(DatasourceRuntime.class);
        var permissions = mock(PermissionService.class);
        var caller = new Caller(9, "u");
        var tempo = new TempoConnector();
        var tool = new ListDatasourcesTool(runtime, permissions, List.of(tempo, new RedisConnector()));
        var visible = DataPermission.grantedOnly();
        when(runtime.list()).thenReturn(List.of(
                def(1, "acct", "tempo", Map.of()), def(2, "pay-a", "tempo", Map.of("baseUrl", "internal")),
                def(3, "pay-b", "tempo", Map.of()), def(4, "pay-c", "tempo", Map.of()),
                def(5, "pay-d", "tempo", Map.of()), def(6, "pay-e", "redis", Map.of())));
        when(permissions.effectiveFirst(eq(caller), any(), eq(3)))
                .thenReturn(Map.of(1L, visible, 2L, visible, 4L, visible, 5L, visible, 6L, visible));
        var page = tool.call(new ToolInvocation(caller, null, null, null,
                Map.of("compact", true, "codePrefix", "pay-", "limit", 2, "type", "TEMPO"), null));
        var result = assertInstanceOf(Map.class, page.content());
        assertEquals(2, page.rowCount());
        assertEquals("pay-c", result.get("nextCursor"));
        assertEquals(true, result.get("truncated"));
        assertEquals(Map.of("tempo", tempo.notice()), result.get("notices"));
        var items = assertInstanceOf(List.class, result.get("items"));
        assertEquals("pay-a", ((Map<?, ?>) items.getFirst()).get("code"));
        assertFalse(((Map<?, ?>) items.getFirst()).containsKey("notice"));
        assertFalse(result.toString().contains("internal"));

        // 第二页前撤销 pay-d，翻页不能继续使用上次的权限。
        when(permissions.effectiveFirst(eq(caller), any(), eq(51))).thenReturn(Map.of(4L, visible, 6L, visible));
        var next = tool.call(new ToolInvocation(caller, null, null, null,
                Map.of("cursor", result.get("nextCursor"), "type", "tempo", "compact", true), null));
        var last = assertInstanceOf(Map.class, next.content());
        assertEquals(0, next.rowCount());
        assertEquals(false, last.get("truncated"));
        assertEquals(Map.of(), last.get("notices"));
        assertFalse(last.containsKey("nextCursor"));
    }

    @Test
    void legacyCatalogAndPagedCatalogPreserveNoticesAndBytePrefixScopes() {
        var runtime = mock(DatasourceRuntime.class);
        var permissions = mock(PermissionService.class);
        var caller = new Caller(9, "u");
        var tempo = new TempoConnector();
        var tool = new ListDatasourcesTool(runtime, permissions, List.of(tempo, new RedisConnector()));
        when(runtime.list()).thenReturn(List.of(
                def(1, "aa", "tempo", Map.of()),
                def(2, "bb", "redis", Map.of("allowedKeyPrefixes", "p\\x41,\\xFFmsg")),
                def(3, "cc", "tempo", Map.of())));
        var prefix = new DataPermission(Set.of(), Set.of("pA:x", "\\xFF", "pa"), Set.of(), false);
        var grants = Map.of(1L, DataPermission.grantedOnly(), 2L, prefix);
        when(permissions.effectiveAll(eq(caller), any())).thenReturn(grants);
        when(permissions.effectiveFirst(eq(caller), any(), eq(3))).thenReturn(grants);
        var original = tool.call(new ToolInvocation(caller, null, null, null, Map.of(), null));
        List<?> items = assertInstanceOf(List.class, original.content());
        assertEquals(tempo.notice(), ((Map<?, ?>) items.getFirst()).get("notice"));
        assertEquals(Map.of("readKeyPrefixes", List.of("\\xFFmsg", "pA:x")), ((Map<?, ?>) items.getLast()).get("permission"));
        var page = tool.call(new ToolInvocation(caller, null, null, null, Map.of("limit", 2), null));
        var result = assertInstanceOf(Map.class, page.content());
        assertEquals(items, result.get("items"));
        assertEquals(false, result.get("truncated"));
        assertFalse(result.containsKey("nextCursor"));
        var filtered = tool.call(new ToolInvocation(caller, null, null, null, Map.of("codePrefix", "a"), null));
        assertEquals(List.of(items.getFirst()), filtered.content());
    }

    @Test
    void invalidPageArgumentsAreRejectedBeforeListing() {
        var tool = tool();
        for (var args : List.<Map<String, Object>>of(Map.of("limit", 0), Map.of("limit", 201),
                Map.of("limit", 1.2), Map.of("cursor", " "), Map.of("cursor", 1), Map.of("compact", "yes"),
                Map.of("codePrefix", List.of("pay")), Map.of("codePrefix", "p".repeat(65)))) {
            assertThrows(ToolUserException.class,
                    () -> tool.call(new ToolInvocation(new Caller(9, "u"), null, null, null, args, null)), args::toString);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void sqlItemsCarryPermissionOthersDoNot() {
        DatasourceRuntime runtime = mock(DatasourceRuntime.class);
        PermissionService permissions = mock(PermissionService.class);
        DatasourceDef all = def(1, "db-all", "foo-db", Map.of("dbs", " shop , log ,"));
        DatasourceDef limited = def(2, "db-limited", "foo-db", Map.of("dbs", "shop,log,kpi"));
        DatasourceDef unlimited = def(3, "db-unlimited", "foo-db", Map.of());
        DatasourceDef kv = def(4, "kv", "kv-store", Map.of());
        DatasourceDef hidden = def(5, "hidden", "foo-db", Map.of());
        DatasourceDef narrowed = def(6, "db-narrowed", "foo-db", Map.of("dbs", "shop"));
        when(runtime.list()).thenReturn(List.of(all, limited, unlimited, kv, hidden, narrowed));
        Caller caller = new Caller(9, "u");
        when(permissions.effectiveAll(eq(caller), any())).thenReturn(Map.of(
                1L, new DataPermission(Set.of("SELECT", "UPDATE"), Set.of(), Set.of("shop"), true),
                2L, new DataPermission(Set.of("SELECT", "UPDATE"), Set.of("log", "gone", "KPI"), Set.of("Log", "gone"), false),
                3L, new DataPermission(Set.of("SELECT"), Set.of(), Set.of(), false),
                4L, DataPermission.grantedOnly(),
                6L, new DataPermission(Set.of("SELECT", "UPDATE"), Set.of("gone"), Set.of("gone"), false)));
        ListDatasourcesTool tool = new ListDatasourcesTool(runtime, permissions,
                List.of(connector("foo-db", "Foo 库", "sql"), connector("kv-store", "KV", "kv")));
        List<Map<String, Object>> items = (List<Map<String, Object>>) tool
                .call(new ToolInvocation(caller, null, null, null, Map.of(), null)).content();
        // 没有有效权限的数据源不列出
        assertEquals(List.of("db-all", "db-limited", "db-unlimited", "kv", "db-narrowed"),
                items.stream().map(m -> m.get("code")).toList());
        Map<String, Object> p = (Map<String, Object>) items.get(0).get("permission");
        assertEquals(List.of("SELECT", "UPDATE"), p.get("statements"));
        // 可查的库为空时返回数据源允许的全部库
        assertEquals(List.of("log", "shop"), p.get("readSchemas"));
        assertEquals(List.of("shop"), p.get("writeSchemas"));
        assertEquals(true, p.get("allowUnconditional"));
        Map<String, Object> q = (Map<String, Object>) items.get(1).get("permission");
        // 可查的库与数据源允许的库取交集：数据源后来收窄了范围时不报出已经用不了的库
        assertEquals(List.of("log"), q.get("readSchemas"));
        assertEquals(List.of("Log"), q.get("writeSchemas"));
        // 数据源也不限库时为空，表示不限
        assertEquals(List.of(), ((Map<String, Object>) items.get(2).get("permission")).get("readSchemas"));
        // 非 SQL 数据源不带权限项
        assertFalse(items.get(3).containsKey("permission"));
        // 交集为空要与不限区分开，也不能把已经失效的可写库报给调用者。
        var empty = (Map<String, Object>) items.get(4).get("permission");
        assertEquals(true, empty.get("readScopeEmpty"));
        assertFalse(empty.containsKey("readSchemas"));
        assertEquals(List.of(), empty.get("writeSchemas"));
        assertEquals(false, p.get("readSystemSchemas"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void caseSensitiveConnectorKeepsOnlyExactDatabaseMatches() {
        DatasourceRuntime runtime = mock(DatasourceRuntime.class);
        PermissionService permissions = mock(PermissionService.class);
        Connector connector = mock(Connector.class);
        when(connector.type()).thenReturn("exact");
        when(connector.toolGroup()).thenReturn("sql");
        when(connector.displayName()).thenReturn("Exact");
        when(connector.schemaCaseSensitive()).thenReturn(true);
        when(connector.allowedSchemas(any())).thenReturn(Set.of("Sales", "Reports"));
        when(runtime.list()).thenReturn(List.of(def(1, "warehouse", "exact", Map.of())));
        Caller caller = new Caller(9, "u");
        var reader = new DataPermission(Set.of("SELECT"), Set.of("sales", "Reports"), Set.of(), false);
        when(permissions.effectiveAll(eq(caller), any())).thenReturn(Map.of(1L, reader));
        var tool = new ListDatasourcesTool(runtime, permissions, List.of(connector));
        var items = (List<Map<String, Object>>) tool.call(new ToolInvocation(caller, null, null, null, Map.of(), null))
                .content();
        assertEquals(List.of("Reports"), ((Map<String, Object>) items.getFirst().get("permission")).get("readSchemas"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void readSystemSchemasNeedsDatasourceSwitch() {
        DatasourceRuntime runtime = mock(DatasourceRuntime.class);
        PermissionService permissions = mock(PermissionService.class);
        DatasourceDef open = def(1, "db-open", "foo-db", Map.of("sys", "yes"));
        DatasourceDef closed = def(2, "db-closed", "foo-db", Map.of());
        when(runtime.list()).thenReturn(List.of(open, closed));
        Caller caller = new Caller(9, "u");
        DataPermission reader = new DataPermission(Set.of("SELECT"), Set.of(), Set.of(), false, true);
        when(permissions.effectiveAll(eq(caller), any())).thenReturn(Map.of(1L, reader, 2L, reader));
        ListDatasourcesTool tool = new ListDatasourcesTool(runtime, permissions,
                List.of(connector("foo-db", "Foo 库", "sql")));
        List<Map<String, Object>> items = (List<Map<String, Object>>) tool
                .call(new ToolInvocation(caller, null, null, null, Map.of(), null)).content();
        assertEquals(true, ((Map<String, Object>) items.get(0).get("permission")).get("readSystemSchemas"));
        // 数据源没开启时，个人勾了也报 false
        assertEquals(false, ((Map<String, Object>) items.get(1).get("permission")).get("readSystemSchemas"));
    }

    // 按名字前缀限定范围的连接器：前缀作用在 target 上，数据源的前缀取自配置项 keys
    private static Connector keyScoped() {
        return prefixScoped("kv-scoped", "redis", "key");
    }

    private static Connector prefixScoped(String type, String group, String target) {
        Connector base = connector(type, "KV", group);
        return new Connector() {
            @Override
            public String type() {
                return base.type();
            }

            @Override
            public String displayName() {
                return base.displayName();
            }

            @Override
            public String toolGroup() {
                return base.toolGroup();
            }

            @Override
            public List<FieldSpec> configFields() {
                return List.of();
            }

            @Override
            public String prefixTarget() {
                return target;
            }

            @Override
            public Set<String> allowedKeyPrefixes(Map<String, String> config) {
                String raw = config.get("keys");
                return raw == null ? Set.of() : Set.of(raw.split(","));
            }

            @Override
            public com.mcphub.core.ConnectorHandle open(DatasourceDef def, com.mcphub.core.GuardPolicy policy) {
                throw new UnsupportedOperationException();
            }
        };
    }

    @Test
    @SuppressWarnings("unchecked")
    void keyScopedItemsCarryReadKeyPrefixes() {
        DatasourceRuntime runtime = mock(DatasourceRuntime.class);
        PermissionService permissions = mock(PermissionService.class);
        DatasourceDef inherit = def(1, "kv-inherit", "kv-scoped", Map.of("keys", "order:,cache:"));
        DatasourceDef mine = def(2, "kv-mine", "kv-scoped", Map.of("keys", "cache:"));
        DatasourceDef narrowed = def(3, "kv-narrowed", "kv-scoped", Map.of("keys", "cache:"));
        DatasourceDef open = def(4, "kv-open", "kv-scoped", Map.of());
        DatasourceDef shrunk = def(5, "kv-shrunk", "kv-scoped", Map.of("keys", "cache:a:,order:"));
        when(runtime.list()).thenReturn(List.of(inherit, mine, narrowed, open, shrunk));
        Caller caller = new Caller(9, "u");
        when(permissions.effectiveAll(eq(caller), any())).thenReturn(Map.of(
                1L, DataPermission.grantedOnly(),
                2L, new DataPermission(Set.of(), Set.of("cache:p:", "order:"), Set.of(), false),
                3L, new DataPermission(Set.of(), Set.of("user:"), Set.of(), false),
                4L, DataPermission.grantedOnly(),
                5L, new DataPermission(Set.of(), Set.of("cache:", "order:x:"), Set.of(), false)));
        ListDatasourcesTool tool = new ListDatasourcesTool(runtime, permissions, List.of(keyScoped()));
        List<Map<String, Object>> items = (List<Map<String, Object>>) tool
                .call(new ToolInvocation(caller, null, null, null, Map.of(), null)).content();
        // 两边都不限时返回空数组，完全不相交时单独标明无可用范围。
        assertEquals(Map.of("readKeyPrefixes", List.of("cache:", "order:")), items.get(0).get("permission"));
        assertEquals(Map.of("readKeyPrefixes", List.of("cache:p:")), items.get(1).get("permission"));
        assertEquals(Map.of("readScopeEmpty", true), items.get(2).get("permission"));
        assertEquals(Map.of("readKeyPrefixes", List.of()), items.get(3).get("permission"));
        // 数据源后来收窄：两两取更长的那个，即真正能访问的范围
        assertEquals(Map.of("readKeyPrefixes", List.of("cache:a:", "order:x:")), items.get(4).get("permission"));
    }

    @Test
    void disjointTopicPrefixesNeverLookLikeAnUnrestrictedGrant() {
        var runtime = mock(DatasourceRuntime.class);
        var permissions = mock(PermissionService.class);
        var ds = def(1, "bus", "mq", Map.of("keys", "orders."));
        when(runtime.list()).thenReturn(List.of(ds));
        var caller = new Caller(9, "u");
        when(permissions.effectiveAll(eq(caller), any())).thenReturn(Map.of(
                1L, new DataPermission(Set.of(), Set.of("orders_"), Set.of(), false)));
        var tool = new ListDatasourcesTool(runtime, permissions, List.of(prefixScoped("mq", "mq", "topic")));
        var result = tool.call(new ToolInvocation(caller, null, null, null, Map.of(), null));
        var item = (Map<?, ?>) ((List<?>) result.content()).getFirst();
        assertEquals(Map.of("readScopeEmpty", true), item.get("permission"));
        assertTrue(tool.description().contains("readScopeEmpty"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void dataIdScopedItemsCarryReadDataIdPrefixes() {
        DatasourceRuntime runtime = mock(DatasourceRuntime.class);
        PermissionService permissions = mock(PermissionService.class);
        DatasourceDef conf = def(1, "conf", "conf-store", Map.of());
        when(runtime.list()).thenReturn(List.of(conf));
        Caller caller = new Caller(9, "u");
        when(permissions.effectiveAll(eq(caller), any())).thenReturn(Map.of(
                1L, new DataPermission(Set.of(), Set.of("order-"), Set.of(), false)));
        ListDatasourcesTool tool = new ListDatasourcesTool(runtime, permissions,
                List.of(prefixScoped("conf-store", "nacos", "dataId")));
        List<Map<String, Object>> items = (List<Map<String, Object>>) tool
                .call(new ToolInvocation(caller, null, null, null, Map.of(), null)).content();
        assertEquals(Map.of("readDataIdPrefixes", List.of("order-")), items.get(0).get("permission"));
    }
}
