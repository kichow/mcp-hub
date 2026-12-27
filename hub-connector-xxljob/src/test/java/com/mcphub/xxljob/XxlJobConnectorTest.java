package com.mcphub.xxljob;

import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.HubTool;
import com.mcphub.core.PrecheckMode;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolUserException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class XxlJobConnectorTest {
    private final XxlJobConnector connector = new XxlJobConnector();

    @Test
    void credentialsAreTiedToTheMysqlEndpointAndHiddenFromCallers() {
        assertFalse(connector.supportsWrite());
        assertEquals("appName", connector.prefixTarget());
        assertEquals(Set.of("defaultRows", "maxRows", "timeoutSeconds", "extraMaskRules"),
                connector.guardOverrideKeys());
        var fields = connector.configFields();
        assertEquals(List.of("host", "port", "database", "sslMode", "username"),
                fields.stream().filter(FieldSpec::endpoint).map(FieldSpec::key).toList());
        assertEquals(List.of("maxRangeHours", "allowHandleMessage"),
                fields.stream().filter(FieldSpec::exposed).map(FieldSpec::key).toList());
        assertEquals(List.of("password"), fields.stream().filter(FieldSpec::secret).map(FieldSpec::key).toList());
        assertEquals("false", fields.stream().filter(f -> "allowHandleMessage".equals(f.key())).findFirst().orElseThrow().defaultValue());
        assertThrows(IllegalArgumentException.class, () -> connector.validateSecrets(Map.of(), Map.of()));
    }

    @Test
    void cancellingTheFirstHandshakeLeavesNoPoolThreads() throws Exception {
        // 只接受本机 TCP 连接，不发送 MySQL 握手包，确保首次取连接仍在等待。
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(5000);
            var def = new DatasourceDef(1, "cancel-open", "test", "xxljob", Env.TEST, null,
                    Map.of("host", "127.0.0.1", "port", String.valueOf(server.getLocalPort()), "username", "viewer"),
                    Map.of("password", "unused"), GuardOverrides.none(), true, false, 1);
            var policy = new GuardPolicy(10, 10, 5, PrecheckMode.OFF, 0, 0, 100, 2048, true, List.of());
            var task = new FutureTask<>(() -> {
                assertThrows(IllegalStateException.class, () -> connector.open(def, policy));
                return Thread.currentThread().isInterrupted();
            });
            Thread caller = Thread.startVirtualThread(task);
            List<Thread> workers;
            try (var client = server.accept()) {
                workers = Thread.getAllStackTraces().keySet().stream()
                        .filter(t -> t.getName().startsWith("hub-xxljob-cancel-open:")).toList();
                assertTrue(workers.stream().anyMatch(t -> t.getName().endsWith("housekeeper")));
                caller.interrupt();
            }
            assertTrue(task.get(10, TimeUnit.SECONDS), "调用线程的中断标志丢失");
            for (Thread worker : workers) {
                assertTrue(worker.join(Duration.ofSeconds(2)), worker::getName);
            }
        }
    }

    @Test
    void rejectsAlteredAddressesInvalidScopesAndAmbiguousOptions() {
        var required = Map.of("host", "xxl-db", "username", "viewer");
        connector.validateConfig(required);
        for (var e : List.of(Map.entry("host", "http://private/"), Map.entry("host", "db:22"),
                Map.entry("host", "db,other"), Map.entry("host", "user@db"), Map.entry("port", "0"),
                Map.entry("port", "65536"), Map.entry("port", "3306?foo=private"), Map.entry("database", "xxl/other"),
                Map.entry("database", "xxl?allowMultiQueries=true"), Map.entry("sslMode", "PREFERRED"),
                Map.entry("timeZone", "private/Zone"), Map.entry("maxRangeHours", "745"), Map.entry("maxRangeHours", "0"),
                Map.entry("allowedAppNamePrefixes", "orders,,pay"), Map.entry("allowedAppNamePrefixes", "orders%"),
                Map.entry("allowHandleMessage", "1"))) {
            var config = new HashMap<>(required);
            config.put(e.getKey(), e.getValue());
            var error = assertThrows(IllegalArgumentException.class, () -> connector.validateConfig(config), e.toString());
            assertFalse(error.getMessage().contains("private"));
        }
        assertEquals(Set.of("order-", "Pay_"), connector.allowedKeyPrefixes(Map.of("allowedAppNamePrefixes", "order-, Pay_")));
        for (String invalid : List.of("", "*", "app%", "bad/name", "a".repeat(65))) {
            assertNotNull(connector.invalidPrefixReason(invalid));
        }
    }

    @Test
    void boundsTheCombinedPrefixListBeforeBuildingAnySql() {
        String prefixes = "a,".repeat(511) + "bc";
        assertEquals(Set.of("a", "bc"), connector.allowedKeyPrefixes(Map.of("allowedAppNamePrefixes", prefixes)));
        assertThrows(IllegalArgumentException.class, () -> connector.validateConfig(Map.of(
                "host", "db", "username", "viewer", "allowedAppNamePrefixes", prefixes + "d")));
    }

    @Test
    void acceptsOnlyStructuredReadOperationsAndAuditsNoSearchValues() {
        var tools = new XxlJobToolProvider().tools();
        assertEquals(List.of("xxljob_list_executors", "xxljob_list_jobs", "xxljob_get_job", "xxljob_list_logs",
                "xxljob_get_log", "xxljob_failed_jobs"), tools.stream().map(HubTool::name).toList());
        for (var tool : tools) {
            assertTrue(tool.readOnly());
            assertEquals("xxljob", tool.toolGroup());
            assertEquals(false, tool.inputSchema().get("additionalProperties"));
            var args = Map.<String, Object>of("appName", "private-app", "keyword", "private-task",
                    "jobId", 640021, "logId", "83052551604111373", "status", "private", "limit", 3,
                    "start", "private", "query", "private", "includeMessage", true);
            String safe = tool.auditText(args);
            assertFalse(safe.contains("private"));
            assertFalse(safe.contains("640021"));
            assertFalse(safe.contains("8305255"));
            assertTrue(safe.contains("limit"));
            assertTrue(safe.contains("\"includeMessage\":true"));
            assertFalse(safe.contains("queryChars"));
            assertEquals("{}", tool.auditText(Map.of("includeMessage", 1, "minDurationMs", 8, "time", "now",
                    "step", "10s", "match", List.of("private"))));
            assertThrows(IllegalStateException.class,
                    () -> tool.call(new ToolInvocation(null, null, null, null, args, null)));
            var ex = assertThrows(ToolUserException.class, () -> tool.call(
                    new ToolInvocation(null, null, null, null, args, DataPermission.grantedOnly())));
            assertEquals("包含当前 XXL-JOB 工具不支持的参数", ex.getMessage());
        }
    }
}
