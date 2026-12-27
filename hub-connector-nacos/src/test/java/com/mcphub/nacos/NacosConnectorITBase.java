package com.mcphub.nacos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Caller;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardDefaults;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.HubTool;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * 2.x、3.x 共用的集成测试，子类给出服务端版本。
 */
abstract class NacosConnectorITBase {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    protected abstract TestNacos.Server server(boolean auth);

    // 通过工具调用，走和平台一样的路径
    private ToolResult call(DatasourceDef def, GuardPolicy policy, String tool, Map<String, Object> args) {
        HubTool t = new NacosToolProvider().tools().stream().filter(x -> x.name().equals(tool)).findFirst()
                .orElseThrow();
        Map<String, Object> all = new HashMap<>(args);
        all.put("datasource", def.code());
        try (NacosHandle h = (NacosHandle) new NacosConnector().open(def, policy)) {
            return t.call(new ToolInvocation(new Caller(1, "u"), def, h, policy, all, DataPermission.readOnly()));
        }
    }

    private ToolResult call(DatasourceDef def, String tool, Map<String, Object> args) {
        return call(def, TestNacos.policy(def), tool, args);
    }

    private ToolResult call(String tool, Map<String, Object> args) {
        return call(server(true).def(Map.of()), tool, args);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(ToolResult r) {
        return (List<Map<String, Object>>) map(r.content()).get("items");
    }

    @Test
    void listConfigsWithoutContent() {
        ToolResult r = call("nacos_list_configs", Map.of("dataId", "app.", "group", "DEFAULT_GROUP"));
        List<Map<String, Object>> items = items(r);
        assertEquals(List.of("app.json", "app.properties", "app.yaml"),
                items.stream().map(i -> (String) i.get("dataId")).sorted().toList());
        Map<String, Object> props = items.stream().filter(i -> i.get("dataId").equals("app.properties"))
                .findFirst().orElseThrow();
        assertEquals("DEFAULT_GROUP", props.get("group"));
        assertEquals("properties", props.get("type"));
        assertFalse(props.containsKey("content"));
        String json = JSON.writeValueAsString(r.content());
        assertFalse(json.contains("Secret"), json);
        assertFalse(json.contains("\"content\""), json);
        assertEquals(3L, ((Number) map(r.content()).get("total")).longValue());
        assertEquals(1, map(r.content()).get("page"));
        assertEquals(50, map(r.content()).get("size"));
        // 不传分组列出全部分组，分页参数生效
        ToolResult all = call("nacos_list_configs", Map.of("dataId", "x.prop", "page", 1, "size", 1));
        assertEquals("OTHER_GROUP", items(all).getFirst().get("group"));
    }

    @Test
    void b6PublicNamespaceMeansTheDefaultNamespace() {
        // 命名空间填 public 时，2.x、3.x 都应看到默认命名空间里的配置
        DatasourceDef def = server(true).def(Map.of("namespace", "public"));
        ToolResult r = call(def, "nacos_list_configs", Map.of("dataId", "app.", "group", "DEFAULT_GROUP"));
        assertEquals(3, items(r).size(), String.valueOf(r.content()));
        Map<String, Object> p = map(call(def, "nacos_get_config", Map.of("dataId", "app.properties")).content());
        assertEquals("properties", p.get("type"));
    }

    @Test
    void getConfigRedacted() {
        Map<String, Object> p = map(call("nacos_get_config", Map.of("dataId", "app.properties")).content());
        assertEquals("db.url=jdbc:mysql://db:3306/app\ndb.username=app\ndb.password=******\n", p.get("content"));
        assertEquals(1, p.get("redactedCount"));
        assertEquals(false, p.get("truncated"));
        assertEquals("properties", p.get("type"));
        assertEquals("DEFAULT_GROUP", p.get("group"));

        Map<String, Object> y = map(call("nacos_get_config", Map.of("dataId", "app.yaml", "group", "DEFAULT_GROUP"))
                .content());
        assertEquals("spring:\n  datasource:\n    url: jdbc:mysql://db/app\n    password: ******\n"
                + "  redis:\n    host: redis-1\n", y.get("content"));
        assertEquals(1, y.get("redactedCount"));
        assertEquals("yaml", y.get("type"));

        Map<String, Object> j = map(call("nacos_get_config", Map.of("dataId", "app.json")).content());
        assertEquals("{\"db\":{\"user\":\"app\",\"auth\":{\"secret\":\"******\"}},\"list\":[1,2]}", j.get("content"));
        assertEquals(1, j.get("redactedCount"));
        assertEquals("json", j.get("type"));
    }

    @Test
    void bigConfigTruncated() {
        DatasourceDef def = server(true).def(Map.of());
        GuardPolicy policy = TestNacos.policy(def);
        ToolResult r = call(def, policy, "nacos_get_config", Map.of("dataId", TestNacos.BIG_DATA_ID));
        Map<String, Object> c = map(r.content());
        assertEquals(true, c.get("truncated"));
        assertTrue(JSON.writeValueAsBytes(c).length <= policy.maxResultBytes(),
                String.valueOf(JSON.writeValueAsBytes(c).length));
        assertTrue(((String) c.get("content")).startsWith("line-0-abc"));
        assertFalse(r.warnings().isEmpty());

        // 返回上限放宽到 4 MB 时，读取仍在 1 MB 处停止
        GuardPolicy wide = GuardPolicy.resolve(new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000,
                4 * 1024 * 1024, List.of(), 8L * 1024 * 1024, null), GuardOverrides.none(), def.env(), "nacos");
        Map<String, Object> w = map(call(def, wide, "nacos_get_config", Map.of("dataId", TestNacos.BIG_DATA_ID))
                .content());
        assertEquals(true, w.get("truncated"));
        int len = ((String) w.get("content")).length();
        // 2.x 直接返回内容，读到整 1 MB；3.x 的内容包在 JSON 里，1 MB 里含字段名和换行转义，内容略少
        assertTrue(len <= NacosHttp.CONFIG_LIMIT && len > NacosHttp.CONFIG_LIMIT * 9 / 10, String.valueOf(len));
        assertEquals("text", w.get("type"));
    }

    @Test
    void allowedGroupsEnforced() {
        DatasourceDef def = server(true).def(Map.of("allowedGroups", "DEFAULT_GROUP, SOME_GROUP"));
        GuardRejectedException e = assertThrows(GuardRejectedException.class, () -> call(def, "nacos_get_config",
                Map.of("dataId", "x.properties", "group", "OTHER_GROUP")));
        assertEquals("GROUP_DENIED", e.rule());
        assertEquals("GROUP_DENIED", assertThrows(GuardRejectedException.class, () -> call(def, "nacos_get_config",
                Map.of("dataId", "app.properties", "group", "default_group"))).rule());
        assertEquals("GROUP_DENIED", assertThrows(GuardRejectedException.class, () -> call(def, "nacos_list_configs",
                Map.of("group", "OTHER_GROUP"))).rule());
        assertEquals("GROUP_DENIED", assertThrows(GuardRejectedException.class, () -> call(def, "nacos_list_services",
                Map.of("group", "OTHER_GROUP"))).rule());
        assertEquals("GROUP_DENIED", assertThrows(GuardRejectedException.class, () -> call(def,
                "nacos_list_instances", Map.of("service", "order-service", "group", "OTHER_GROUP"))).rule());
        // 首尾空格去掉后放行
        assertEquals(1, call(def, "nacos_get_config", Map.of("dataId", "app.properties", "group", " DEFAULT_GROUP "))
                .content() instanceof Map<?, ?> m ? ((Number) m.get("redactedCount")).intValue() : -1);
        // 不传分组按 DEFAULT_GROUP 放行；列表不会列出其他分组
        call(def, "nacos_get_config", Map.of("dataId", "app.properties"));
        List<Map<String, Object>> listed = items(call(def, "nacos_list_configs", Map.of("size", 100)));
        assertFalse(listed.isEmpty());
        assertTrue(listed.stream().allMatch(i -> i.get("group").equals("DEFAULT_GROUP")), listed.toString());
    }

    @Test
    void listServicesAndInstances() {
        List<Map<String, Object>> services = items(call("nacos_list_services", Map.of()));
        assertTrue(services.contains(Map.of("name", "order-service", "group", "DEFAULT_GROUP")), services.toString());
        List<Map<String, Object>> inst = items(call("nacos_list_instances", Map.of("service", "order-service")));
        assertEquals(2, inst.size());
        Map<String, Object> a = inst.stream().filter(i -> i.get("port").equals(8848)).findFirst().orElseThrow();
        Map<String, Object> b = inst.stream().filter(i -> i.get("port").equals(1)).findFirst().orElseThrow();
        assertEquals("127.0.0.1", a.get("ip"));
        assertEquals(true, a.get("healthy"));
        assertEquals(false, b.get("healthy"));
        assertEquals(1.0, ((Number) a.get("weight")).doubleValue());
        assertEquals(2.0, ((Number) b.get("weight")).doubleValue());
        assertEquals(true, a.get("enabled"));
        assertEquals(false, a.get("ephemeral"));
        assertEquals("DEFAULT", a.get("cluster"));
        assertEquals(Map.of("version", "1.0", "token", "******"), a.get("metadata"));
        assertEquals(Map.of("zone", "z1", "token", "******"), b.get("metadata"));
        assertFalse(JSON.writeValueAsString(inst).contains("Inst-Token"));
    }

    @Test
    void missingConfigIsClearMessage() {
        ToolUserException e = assertThrows(ToolUserException.class,
                () -> call("nacos_get_config", Map.of("dataId", "nope.properties")));
        assertEquals("配置 nope.properties（分组 DEFAULT_GROUP）不存在", e.getMessage());
        ToolUserException s = assertThrows(ToolUserException.class,
                () -> call("nacos_list_instances", Map.of("service", "nope-service")));
        assertEquals("服务 nope-service（分组 DEFAULT_GROUP）不存在", s.getMessage());
    }

    @Test
    void wrongPasswordIsGenericError() {
        DatasourceDef def = server(true).def(Map.of(), "wrong-password");
        RuntimeException e = assertThrows(RuntimeException.class,
                () -> call(def, "nacos_list_configs", Map.of()));
        assertFalse(e instanceof ToolUserException, e.toString());
        assertFalse(e instanceof GuardRejectedException, e.toString());
        String msg = String.valueOf(e.getMessage());
        assertFalse(msg.contains(server(true).container.getHost()), msg);
        assertFalse(msg.contains(String.valueOf(server(true).container.getMappedPort(8848))), msg);
        assertFalse(msg.contains(TestNacos.READER), msg);
        assertFalse(msg.contains("wrong-password"), msg);
    }

    @Test
    void worksWithoutAuth() {
        DatasourceDef def = server(false).def(Map.of());
        assertFalse(def.config().containsKey("username"));
        assertEquals(1, items(call(def, "nacos_list_configs", Map.of("dataId", "app.prop"))).size());
        assertEquals("******", ((String) map(call(def, "nacos_get_config", Map.of("dataId", "app.properties"))
                .content()).get("content")).lines().filter(l -> l.startsWith("db.password=")).findFirst()
                .orElseThrow().substring("db.password=".length()));
        assertTrue(items(call(def, "nacos_list_services", Map.of("group", "DEFAULT_GROUP")))
                .contains(Map.of("name", "order-service", "group", "DEFAULT_GROUP")));
        assertEquals(2, items(call(def, "nacos_list_instances", Map.of("service", "order-service"))).size());
    }

    @Test
    void pingChecksCredentials() {
        DatasourceDef ok = server(true).def(Map.of());
        try (NacosHandle h = (NacosHandle) new NacosConnector().open(ok, TestNacos.policy(ok))) {
            h.ping();
        }
        DatasourceDef bad = server(true).def(Map.of(), "wrong-password");
        try (NacosHandle h = (NacosHandle) new NacosConnector().open(bad, TestNacos.policy(bad))) {
            RuntimeException e = assertThrows(RuntimeException.class, h::ping);
            assertFalse(e instanceof ToolUserException, e.toString());
        }
    }

    @Test
    void groupCannotBeSteeredThroughOtherParameters() {
        DatasourceDef def = server(true).def(Map.of("allowedGroups", "DEFAULT_GROUP"));
        // 服务名带 group@@ 前缀：2.x 会按前缀取分组，必须在发请求前拒绝
        ToolUserException at = assertThrows(ToolUserException.class, () -> call(def, "nacos_list_instances",
                Map.of("service", "OTHER_GROUP@@secret-svc")));
        assertTrue(at.getMessage().contains("@@"), at.getMessage());
        assertThrows(ToolUserException.class, () -> call(def, "nacos_list_instances",
                Map.of("service", "OTHER_GROUP@@secret-svc", "group", "DEFAULT_GROUP")));
        assertEquals("GROUP_DENIED", assertThrows(GuardRejectedException.class, () -> call(def,
                "nacos_list_instances", Map.of("service", "secret-svc", "group", "OTHER_GROUP"))).rule());
        assertEquals("服务 secret-svc（分组 DEFAULT_GROUP）不存在", assertThrows(ToolUserException.class,
                () -> call(def, "nacos_list_instances", Map.of("service", "secret-svc"))).getMessage());
        // 不限分组的数据源同样拒绝 @@
        assertThrows(ToolUserException.class, () -> call(server(true).def(Map.of()), "nacos_list_instances",
                Map.of("service", "OTHER_GROUP@@secret-svc")));
        // 分组参数里的 @@、通配符和 + 都不能换到别的分组
        for (String g : List.of("DEFAULT_GROUP@@x", "OTHER_GROUP@@secret-svc")) {
            assertThrows(ToolUserException.class, () -> call(def, "nacos_list_services", Map.of("group", g)));
            assertThrows(ToolUserException.class, () -> call(def, "nacos_list_configs", Map.of("group", g)));
            assertThrows(ToolUserException.class, () -> call(def, "nacos_get_config",
                    Map.of("dataId", "x.properties", "group", g)));
        }
        for (String g : List.of("*", "OTHER*", "%", "DEFAULT+GROUP", "OTHER_GROUP")) {
            assertEquals("GROUP_DENIED", assertThrows(GuardRejectedException.class,
                    () -> call(def, "nacos_list_configs", Map.of("group", g))).rule(), g);
            assertEquals("GROUP_DENIED", assertThrows(GuardRejectedException.class,
                    () -> call(def, "nacos_list_services", Map.of("group", g))).rule(), g);
        }
        // dataId 里的 +、通配符不会取到其他分组的配置：Nacos 两版都把这些字符当非法参数拒绝（HTTP 400）
        for (String id : List.of("x.properties+OTHER_GROUP", "x.properties+OTHER_GROUP+", "x.*", "*")) {
            String msg = assertThrows(ToolUserException.class, () -> call(def, "nacos_get_config",
                    Map.of("dataId", id))).getMessage();
            assertTrue(msg.startsWith("Nacos 拒绝了请求：") && msg.contains("illegal"), id + " " + msg);
            assertFalse(msg.contains("other.value"), msg);
        }
        for (String id : List.of("x.properties", "*", "x.properties+OTHER_GROUP", "%")) {
            List<Map<String, Object>> listed = items(call(def, "nacos_list_configs", Map.of("dataId", id, "size", 100)));
            assertTrue(listed.stream().allMatch(i -> i.get("group").equals("DEFAULT_GROUP")), id + " " + listed);
            assertTrue(listed.stream().noneMatch(i -> i.get("dataId").equals("x.properties")), id + " " + listed);
        }
        // 服务列表只有所查分组的服务
        List<Map<String, Object>> services = items(call(def, "nacos_list_services", Map.of("size", 100)));
        assertTrue(services.stream().noneMatch(s -> s.get("name").toString().contains("secret")), services.toString());
    }
}
