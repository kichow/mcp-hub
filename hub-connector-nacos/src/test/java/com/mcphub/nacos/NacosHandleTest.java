package com.mcphub.nacos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Env;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import com.mcphub.nacos.NacosApi.ConfigContent;
import com.mcphub.nacos.NacosApi.ConfigItem;
import com.mcphub.nacos.NacosApi.InstanceItem;
import com.mcphub.nacos.NacosApi.PageResult;
import com.mcphub.nacos.NacosApi.ServiceItem;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class NacosHandleTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_RESULT = 64 * 1024;

    // 记录最后一次查询参数的假接口
    private static class StubApi implements NacosApi {
        String lastGroup = "unset";
        String lastLike = "unset";
        int lastPage;
        int lastSize;
        List<ConfigItem> configs = List.of();
        List<ServiceItem> services = List.of();
        String content = "a=1";
        // 模糊查询时 _ 是否按字面匹配：3.x 为 true，2.x 为 false
        boolean underscoreLiteral;

        @Override
        public boolean likeUnderscoreLiteral() {
            return underscoreLiteral;
        }
        String type = "properties";
        boolean truncated;

        @Override
        public PageResult<ConfigItem> listConfigs(String dataIdLike, String group, int page, int size) {
            lastGroup = group;
            lastLike = dataIdLike;
            lastPage = page;
            lastSize = size;
            return new PageResult<>(configs, configs.size(), page, size);
        }

        @Override
        public Optional<ConfigContent> getConfig(String dataId, String group) {
            lastGroup = group;
            if (dataId.equals("missing")) {
                return Optional.empty();
            }
            return Optional.of(new ConfigContent(dataId, group, type, content, 0, truncated));
        }

        @Override
        public PageResult<ServiceItem> listServices(String group, int page, int size) {
            lastGroup = group;
            return new PageResult<>(services, services.size(), page, size);
        }

        @Override
        public List<InstanceItem> listInstances(String service, String group) {
            lastGroup = group;
            return List.of(new InstanceItem("10.0.0.1", 8080, 1.0, true, true, false, "DEFAULT",
                    Map.of("token", "t-123", "version", "1.0", "url", "jdbc:mysql://u:pw@h/db")));
        }
    }

    private final StubApi api = new StubApi();

    private NacosHandle handle(List<String> allowedGroups) {
        GuardPolicy policy = GuardPolicy.resolve(new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, MAX_RESULT,
                List.of(), 8L * 1024 * 1024, null), GuardOverrides.none(), Env.TEST, "nacos");
        return new NacosHandle(api, () -> { }, policy, allowedGroups, new SecretRedactor(List.of()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> content(ToolResult r) {
        return (Map<String, Object>) r.content();
    }

    @Test
    void allowedGroupsTrimmedCaseSensitiveAndDefaultGroup() {
        NacosHandle h = handle(List.of("DEFAULT_GROUP"));
        GuardRejectedException e = assertThrows(GuardRejectedException.class, () -> h.getConfig("a", "OTHER_GROUP"));
        assertEquals("GROUP_DENIED", e.rule());
        assertEquals("GROUP_DENIED", assertThrows(GuardRejectedException.class,
                () -> h.getConfig("a", "default_group")).rule());
        h.getConfig("a", " DEFAULT_GROUP ");
        assertEquals("DEFAULT_GROUP", api.lastGroup);
        h.getConfig("a", null);
        assertEquals("DEFAULT_GROUP", api.lastGroup);
        // 列表工具不传分组时，数据源限定了分组就按 DEFAULT_GROUP 查，不列出全部分组
        h.listConfigs(null, null, null, null);
        assertEquals("DEFAULT_GROUP", api.lastGroup);
        h.listServices("  ", null, null);
        assertEquals("DEFAULT_GROUP", api.lastGroup);
        assertThrows(GuardRejectedException.class, () -> h.listServices("OTHER_GROUP", null, null));
        assertThrows(GuardRejectedException.class, () -> h.listInstances("s", "OTHER_GROUP"));
        assertThrows(GuardRejectedException.class, () -> h.listConfigs("a", "\tOTHER_GROUP", 1, 10));
    }

    @Test
    void unrestrictedListConfigsWithoutGroupListsAllGroups() {
        handle(List.of()).listConfigs(null, null, null, null);
        assertNull(api.lastGroup);
        handle(List.of()).listServices(null, null, null);
        assertEquals("DEFAULT_GROUP", api.lastGroup);
    }

    @Test
    void itemsOutsideRequestedOrAllowedGroupsDropped() {
        // 模糊查询时服务端可能按 LIKE 或包含匹配分组，返回相近分组的条目
        api.configs = List.of(new ConfigItem("a", "DEFAULT_GROUP", "text", null),
                new ConfigItem("b", "DEFAULTXGROUP", "text", null));
        api.services = List.of(new ServiceItem("s1", "DEFAULT_GROUP"), new ServiceItem("s2", "DEFAULT_GROUPX"));
        NacosHandle h = handle(List.of("DEFAULT_GROUP"));
        ToolResult r = h.listConfigs("a", "DEFAULT_GROUP", 1, 10);
        List<?> items = (List<?>) content(r).get("items");
        assertEquals(1, items.size());
        assertEquals(1, r.rowCount());
        assertFalse(r.warnings().isEmpty());
        // 数据源限定了分组又有行被过滤：不返回服务端总数和过滤条数，看不出范围外分组有几条
        assertNull(content(r).get("total"));
        assertFalse(r.warnings().stream().anyMatch(w -> w.contains("已过滤 ")), r.warnings().toString());
        assertNull(content(h.listServices("DEFAULT_GROUP", 1, 10)).get("total"));
        ToolResult open = handle(List.of()).listServices("DEFAULT_GROUP", 1, 10);
        List<?> svc = (List<?>) content(open).get("items");
        assertEquals(List.of(Map.of("name", "s1", "group", "DEFAULT_GROUP")), svc);
        // 不限分组时照旧返回总数并提示过滤条数
        assertEquals(2L, content(open).get("total"));
        assertTrue(open.warnings().stream().anyMatch(w -> w.contains("已过滤 1 条")), open.warnings().toString());
    }

    @Test
    void pageAndSizeDefaultsAndLimits() {
        NacosHandle h = handle(List.of());
        Map<String, Object> c = content(h.listConfigs(null, null, null, null));
        assertEquals(1, api.lastPage);
        assertEquals(50, api.lastSize);
        assertEquals(1, c.get("page"));
        assertEquals(50, c.get("size"));
        h.listConfigs(null, null, 2, 1000);
        assertEquals(100, api.lastSize);
        assertThrows(ToolUserException.class, () -> h.listConfigs(null, null, 0, 10));
        assertThrows(ToolUserException.class, () -> h.listConfigs(null, null, 1, 0));
    }

    @Test
    void configRedactedAndMissingIsClearMessage() {
        api.content = "db.url=x\ndb.password=s3cret\n";
        Map<String, Object> c = content(handle(List.of()).getConfig("app.properties", null));
        assertEquals("db.url=x\ndb.password=******\n", c.get("content"));
        assertEquals(1, c.get("redactedCount"));
        assertEquals(false, c.get("truncated"));
        assertEquals("DEFAULT_GROUP", c.get("group"));
        assertEquals("properties", c.get("type"));
        ToolUserException e = assertThrows(ToolUserException.class,
                () -> handle(List.of()).getConfig("missing", " DEFAULT_GROUP"));
        assertEquals("配置 missing（分组 DEFAULT_GROUP）不存在", e.getMessage());
    }

    @Test
    void redactBeforeShapingToMaxResultBytes() throws Exception {
        // 密钥在截断点之后，截断前已替换；截断后返回总量不超过上限
        StringBuilder sb = new StringBuilder();
        while (sb.length() < 200_000) {
            sb.append("k").append(sb.length()).append("=\"quoted\\value\"\n");
        }
        sb.append("password=tail-secret\n");
        api.content = sb.toString();
        api.truncated = false;
        ToolResult r = handle(List.of()).getConfig("big.txt", null);
        Map<String, Object> c = content(r);
        assertEquals(true, c.get("truncated"));
        assertTrue(JSON.writeValueAsBytes(c).length <= MAX_RESULT, String.valueOf(JSON.writeValueAsBytes(c).length));
        assertEquals(1, c.get("redactedCount"));
        assertFalse(c.get("content").toString().contains("tail-secret"));
        assertFalse(r.warnings().isEmpty());
    }

    @Test
    void readTruncationKeptInResult() {
        api.truncated = true;
        assertEquals(true, content(handle(List.of()).getConfig("a", null)).get("truncated"));
    }

    @Test
    void instanceMetadataRedactedByKey() {
        Map<String, Object> c = content(handle(List.of()).listInstances("order-service", null));
        @SuppressWarnings("unchecked")
        Map<String, Object> inst = (Map<String, Object>) ((List<?>) c.get("items")).getFirst();
        @SuppressWarnings("unchecked")
        Map<String, String> md = (Map<String, String>) inst.get("metadata");
        assertEquals("******", md.get("token"));
        assertEquals("1.0", md.get("version"));
        // 值里的 URL 凭据也不返回
        assertFalse(md.get("url").contains("pw"), md.get("url"));
        assertEquals("10.0.0.1", inst.get("ip"));
        assertEquals(8080, inst.get("port"));
        assertEquals("DEFAULT", inst.get("cluster"));
        assertEquals("DEFAULT_GROUP", api.lastGroup);
    }

    @Test
    void bigInstanceListCutToMaxResultBytes() throws Exception {
        NacosApi many = new StubApi() {
            @Override
            public List<InstanceItem> listInstances(String service, String group) {
                List<InstanceItem> out = new ArrayList<>();
                for (int i = 0; i < 5000; i++) {
                    out.add(new InstanceItem("10.0." + i / 256 + "." + i % 256, 8080, 1.0, true, true, true, "DEFAULT",
                            Map.of("k", "v".repeat(50))));
                }
                return out;
            }
        };
        GuardPolicy policy = GuardPolicy.resolve(new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, MAX_RESULT,
                List.of(), 8L * 1024 * 1024, null), GuardOverrides.none(), Env.TEST, "nacos");
        ToolResult r = new NacosHandle(many, () -> { }, policy, List.of(), new SecretRedactor(List.of()))
                .listInstances("s", null);
        assertTrue(JSON.writeValueAsString(r.content()).getBytes(StandardCharsets.UTF_8).length <= MAX_RESULT);
        assertTrue(r.rowCount() < 5000);
        assertFalse(r.warnings().isEmpty());
    }

    @Test
    void groupSeparatorInServiceOrGroupRejectedBeforeAnyRequest() {
        // Nacos 2.x 会从服务名里的 group@@ 前缀取分组，忽略 groupName 参数
        for (List<String> allowed : List.of(List.of("DEFAULT_GROUP"), List.<String>of())) {
            NacosHandle h = handle(allowed);
            api.lastGroup = "unset";
            ToolUserException e = assertThrows(ToolUserException.class,
                    () -> h.listInstances("OTHER_GROUP@@secret-svc", null));
            assertTrue(e.getMessage().contains("@@"), e.getMessage());
            assertThrows(ToolUserException.class, () -> h.listInstances("svc", "DEFAULT_GROUP@@x"));
            assertThrows(ToolUserException.class, () -> h.listServices("DEFAULT_GROUP@@x", null, null));
            assertThrows(ToolUserException.class, () -> h.getConfig("a", "DEFAULT_GROUP@@x"));
            assertThrows(ToolUserException.class, () -> h.listConfigs(null, "DEFAULT_GROUP@@x", null, null));
            assertEquals("unset", api.lastGroup);
        }
    }

    @Test
    void truncatedConfigDropsIncompleteLastLineBeforeRedaction() {
        // 1 MB 截断点落在 URL 凭据的 @ 之前时，这一行无法识别为凭据，整行丢掉
        api.truncated = true;
        api.content = "a=1\nurl=mysql://u:p4ss";
        ToolResult r = handle(List.of()).getConfig("a", null);
        Map<String, Object> c = content(r);
        assertEquals("a=1\n", c.get("content"));
        assertEquals(true, c.get("truncated"));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("最后一行")), r.warnings().toString());
        // 没有换行时整段都是不完整的一行
        api.content = "url=mysql://u:p4ss";
        assertEquals("", content(handle(List.of()).getConfig("a", null)).get("content"));
        // 未截断时最后一行照常保留
        api.truncated = false;
        api.content = "a=1\nb=2";
        assertEquals("a=1\nb=2", content(handle(List.of()).getConfig("a", null)).get("content"));
    }

    @Test
    void truncatedAtNewlineKeepsLastLineWithoutNotice() {
        // 截断点正好落在换行处时最后一行是完整的，不丢行也不提示
        api.truncated = true;
        api.content = "a=1\nb=2\n";
        ToolResult r = handle(List.of()).getConfig("a", null);
        Map<String, Object> c = content(r);
        assertEquals("a=1\nb=2\n", c.get("content"));
        assertEquals(true, c.get("truncated"));
        assertFalse(r.warnings().stream().anyMatch(w -> w.contains("最后一行")), r.warnings().toString());
    }

    @Test
    void dataIdPrefixesFilterListAndDenyBeforeQuery() {
        api.configs = List.of(new ConfigItem("order-service.yaml", "DEFAULT_GROUP", "yaml", null));
        NacosHandle h = handle(List.of());
        java.util.Set<String> order = java.util.Set.of("order-");
        // 不填条件且只有一个前缀：按前缀开头查，不是包含匹配；返回的都在范围内时照常返回 total
        ToolResult r = h.listConfigs(null, "DEFAULT_GROUP", 1, 10, order);
        assertEquals("order-*", api.lastLike);
        assertEquals(1, ((List<?>) content(r).get("items")).size());
        assertEquals(1L, content(r).get("total"));
        h.listConfigs("order-serv", "DEFAULT_GROUP", 1, 10, order);
        assertEquals("order-serv*", api.lastLike);
        h.listConfigs(" order-*.yaml ", "DEFAULT_GROUP", 1, 10, order);
        assertEquals("order-*.yaml", api.lastLike);
        // 条件不以可查前缀开头（含以 * 开头、大小写不同）在查询之前拒绝
        for (String like : List.of("secret*", "*order-", "Order-", "se")) {
            api.lastLike = "unset";
            assertEquals("CONFIG_DENIED", assertThrows(GuardRejectedException.class,
                    () -> h.listConfigs(like, "DEFAULT_GROUP", 1, 10, order)).rule(), like);
            assertEquals("unset", api.lastLike);
        }
        // 有多个前缀又没给条件，要调用方指定
        assertThrows(ToolUserException.class,
                () -> h.listConfigs(null, "DEFAULT_GROUP", 1, 10, java.util.Set.of("order-", "pay-")));
        // 2.x 把 _ 当通配符：条件含 _ 时在查询之前拒绝
        api.lastLike = "unset";
        assertEquals("CONFIG_DENIED", assertThrows(GuardRejectedException.class,
                () -> h.listConfigs(null, "DEFAULT_GROUP", 1, 10, java.util.Set.of("order_"))).rule());
        assertEquals("CONFIG_DENIED", assertThrows(GuardRejectedException.class,
                () -> h.listConfigs("order-a_b", "DEFAULT_GROUP", 1, 10, order)).rule());
        assertEquals("unset", api.lastLike);
        // 3.x 会转义 _；万一带出了范围外的行（如名字相近的分组），过滤掉，这一页不返回 total 和过滤条数
        api.underscoreLiteral = true;
        api.configs = List.of(new ConfigItem("order_a.yaml", "DEFAULT_GROUP", "yaml", null),
                new ConfigItem("orderXa.yaml", "DEFAULT_GROUP", "yaml", null));
        ToolResult wild = h.listConfigs(null, "DEFAULT_GROUP", 1, 10, java.util.Set.of("order_"));
        assertEquals("order_*", api.lastLike);
        api.underscoreLiteral = false;
        assertEquals(1, ((List<?>) content(wild).get("items")).size());
        assertNull(content(wild).get("total"));
        assertFalse(wild.warnings().stream().anyMatch(w -> w.contains("已过滤 ")), wild.warnings().toString());
        // 不设前缀时照常包含匹配
        api.configs = List.of(new ConfigItem("order-service.yaml", "DEFAULT_GROUP", "yaml", null),
                new ConfigItem("user-service.yaml", "DEFAULT_GROUP", "yaml", null));
        assertEquals(2, ((List<?>) content(h.listConfigs(null, "DEFAULT_GROUP", 1, 10, java.util.Set.of())).get("items"))
                .size());
        // 范围外的配置在查询 Nacos 之前就拒绝，连存不存在都看不出来；前缀区分大小写
        api.lastGroup = "unset";
        GuardRejectedException e = assertThrows(GuardRejectedException.class,
                () -> h.getConfig("user-service.yaml", null, java.util.Set.of("order-")));
        assertEquals("CONFIG_DENIED", e.rule());
        assertEquals("unset", api.lastGroup);
        assertEquals("CONFIG_DENIED", assertThrows(GuardRejectedException.class,
                () -> h.getConfig("missing", null, java.util.Set.of("order-"))).rule());
        assertEquals("CONFIG_DENIED", assertThrows(GuardRejectedException.class,
                () -> h.getConfig("Order-service.yaml", null, java.util.Set.of("order-"))).rule());
        assertEquals("order-service.yaml",
                content(h.getConfig(" order-service.yaml ", null, java.util.Set.of("order-", "pay-"))).get("dataId"));
    }

    @Test
    void internalGroupNeedsExplicitAllow() {
        NacosHandle open = handle(List.of());
        for (Runnable call : List.<Runnable>of(() -> open.getConfig("x", "nacos_internal"),
                () -> open.listConfigs(null, "nacos_internal", 1, 10), () -> open.listServices("nacos_internal", 1, 10),
                () -> open.listInstances("s", " nacos_internal "))) {
            assertEquals("GROUP_DENIED", assertThrows(GuardRejectedException.class, call::run).rule());
        }
        // 不限分组列出全部时也不带内部分组的条目
        api.configs = List.of(new ConfigItem("a", "DEFAULT_GROUP", "text", null),
                new ConfigItem("mcp-server.json", "nacos_internal", "json", null));
        ToolResult all = open.listConfigs(null, null, 1, 10);
        assertEquals(1, ((List<?>) content(all).get("items")).size());
        // 已知局限：总数照服务端返回，过滤掉的内部配置按「已过滤」提示
        assertEquals(2L, content(all).get("total"));
        assertFalse(all.warnings().isEmpty());
        // 通配分组也拿不到内部配置的名字
        api.configs = List.of(new ConfigItem("m1", "nacos_internal", "json", null));
        assertEquals(List.of(), content(open.listConfigs("*", "nacos*", 1, 10)).get("items"));
        // 写进允许访问的分组后可以访问；大小写不同的是别的分组，不受影响
        handle(List.of("nacos_internal")).getConfig("x", "nacos_internal");
        assertEquals("nacos_internal", api.lastGroup);
        open.getConfig("x", "NACOS_INTERNAL");
        assertEquals("NACOS_INTERNAL", api.lastGroup);
    }

    @Test
    void toolsPassCallerPrefixes() {
        NacosHandle h = handle(List.of());
        var tool = new NacosToolProvider().tools().stream().filter(t -> t.name().equals("nacos_get_config"))
                .findFirst().orElseThrow();
        var mine = new com.mcphub.core.DataPermission(java.util.Set.of(), java.util.Set.of("order-"), java.util.Set.of(),
                false);
        var allowed = new com.mcphub.core.ToolInvocation(new com.mcphub.core.Caller(1, "u"), null, h, null,
                Map.of("datasource", "c", "dataId", "order-service.yaml"), mine);
        assertEquals("order-service.yaml", content(tool.call(allowed)).get("dataId"));
        var denied = new com.mcphub.core.ToolInvocation(new com.mcphub.core.Caller(1, "u"), null, h, null,
                Map.of("datasource", "c", "dataId", "user-service.yaml"), mine);
        assertEquals("CONFIG_DENIED", assertThrows(GuardRejectedException.class, () -> tool.call(denied)).rule());
    }
}
