package com.mcphub.rocketmq;

import static com.mcphub.rocketmq.RocketMQTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.DataPermission;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolUserException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.rocketmq.common.topic.TopicValidator;
import org.junit.jupiter.api.Test;

class RocketMQConnectorTest {
    private static final String TOPIC = "pay_order_created";
    private static final String UNREACHABLE = "127.0.0.1:1";
    private final RocketMQConnector connector = new RocketMQConnector();

    @Test
    void onlyAcceptsExplicitHostsAndPairedCredentials() {
        var cfg = Map.of("namesrvAddr", "namesrv-1:9876,[::1]:9876", "useTls", "true",
                "brokerAddresses", "broker-a=broker-a:10911,broker-b=[::1]:10911", "accessKey", "reader");
        connector.validateConfig(cfg);
        connector.validateConfig(Map.of("namesrvAddr", "ns-a:9876;ns-b:9876"));
        connector.validateSecrets(cfg, Map.of("secretKey", "test-only"));
        assertThrows(IllegalArgumentException.class, () -> connector.validateSecrets(cfg, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> connector.validateSecrets(Map.of(), Map.of("secretKey", "test-only")));
        assertThrows(IllegalArgumentException.class, () -> connector.validateSecrets(cfg, Map.of("secretKey", "test\nonly")));
        for (String addr : List.of("", "rmq:0", "x:65536", "[1:2]:9876", "a:1,,b:2", "private@broker:9876",
                "https://private:9876", "localhost", "host:9876/path", "host:9876?foo")) {
            var ex = assertThrows(IllegalArgumentException.class, () -> connector.validateConfig(Map.of("namesrvAddr", addr)));
            assertFalse(ex.getMessage().contains("private"));
        }
        for (var entry : Map.of("brokerAddresses", "a=one:10911,a=two:10911", "allowMessageRead", "yes",
                "useTls", "1", "allowedGroupPrefixes", "all*", "allowedTopicPrefixes", "pay.*",
                "accessKey", "reader\nkey").entrySet()) {
            var bad = new HashMap<>(cfg);
            bad.put(entry.getKey(), entry.getValue());
            assertThrows(IllegalArgumentException.class, () -> connector.validateConfig(bad), entry.getKey());
        }
    }

    @Test
    void namesAndPrefixesMatchRocketMQAndExcludeInternalResources() {
        // 管理端收到的字符规则需要与当前客户端库保持一致。
        for (char ch = 0; ch < 128; ch++) {
            String name = "a" + ch + "b";
            assertEquals(!TopicValidator.isTopicOrGroupIllegal(name), connector.prefixRule().accepts(name),
                    "字符编码 " + (int) ch);
        }
        for (String bad : List.of("", "a".repeat(128), "foo.bar", "a b", "pay*", "%RETRY%pay", "%DLQ%dead",
                "ns%%DLQ%dead", "rmq_sys_topic", "RMQ_SYS_TRACE_TOPIC", "__private", "TBW102", "SCHEDULE_TOPIC_XXXX")) {
            assertNotNull(connector.invalidPrefixReason(bad), bad);
        }
        assertNull(connector.invalidPrefixReason("a".repeat(127)));
        assertEquals(Set.of("ns%pay_", "worker-"), connector.allowedKeyPrefixes(Map.of("allowedTopicPrefixes", "ns%pay_, worker-")));
        var unrestricted = new RocketMQScope(Set.of(), Set.of(), Set.of());
        assertFalse(unrestricted.allowsGroup("CID_RMQ_SYS_TEST"));
        assertFalse(unrestricted.allowsGroup("TOOLS_CONSUMER"));
        assertFalse(unrestricted.allowsGroup("a".repeat(121)));
        assertTrue(unrestricted.allowsGroup("a".repeat(120)));
    }

    @Test
    void rejectsOutOfScopeAndDisabledReadsBeforeConnecting() {
        var ds = def(UNREACHABLE, true);
        for (String topic : List.of("pay_other", "PAY_order_new", "%DLQ%group", "%RETRY%queue", "rmq_sys_test")) {
            for (String name : List.of("describe_topic", "list_consumer_groups", "consumer_group_lag", "query_messages")) {
                var args = new HashMap<String, Object>();
                args.put("topic", topic);
                if (name.equals("query_messages")) args.put("key", "private");
                if (name.equals("consumer_group_lag")) args.put("groupId", "worker-test");
                var ex = assertThrows(GuardRejectedException.class, () -> call(ds, name, args, GRANT));
                assertEquals("ROCKETMQ_TOPIC_SCOPE", ex.rule());
            }
        }
        assertThrows(GuardRejectedException.class, () -> call(ds, "describe_topic",
                Map.of("topic", "other"), DataPermission.grantedOnly()));
        assertEquals("ROCKETMQ_GROUP_SCOPE", assertThrows(GuardRejectedException.class, () -> call(ds,
                "consumer_group_lag", Map.of("topic", TOPIC, "groupId", "other"), GRANT)).rule());
        assertEquals("ROCKETMQ_MESSAGE_READ", assertThrows(GuardRejectedException.class, () -> call(def(UNREACHABLE, false),
                "query_messages", Map.of("topic", TOPIC, "key", "private"), GRANT)).rule());
        assertThrows(IllegalStateException.class, () -> call(ds, "list_topics", Map.of(), null));
    }

    @Test
    void messageSearchIsBoundedAndRequiresOneExactSelector() {
        var ds = def(UNREACHABLE, true);
        for (var options : List.<Map<String, Object>>of(Map.of(), Map.of("key", "a b"), Map.of("key", "a\nb"),
                Map.of("key", "a".repeat(256)), Map.of("key", "k", "messageId", "a".repeat(32)),
                Map.of("messageId", "anything:10911"), Map.of("key", "k", "start", "now-25h"),
                Map.of("key", "k", "start", "now", "end", "now-5m"), Map.of("key", "k", "start", "bad"),
                Map.of("key", "k", "limit", 0), Map.of("key", "k", "brokerAddr", "localhost:10911"))) {
            var args = new HashMap<>(options);
            args.put("topic", TOPIC);
            assertThrows(ToolUserException.class, () -> call(ds, "query_messages", args, GRANT), options.toString());
        }
    }

    @Test
    void schemasAndAuditsDoNotPermitRawCredentialsOrMessageFilters() {
        assertEquals(5, new RocketMQToolProvider().tools().size());
        for (var tool : new RocketMQToolProvider().tools()) {
            assertEquals("rocketmq", tool.toolGroup());
            assertEquals(false, tool.inputSchema().get("additionalProperties"));
            assertFalse(tool.auditText(Map.of("topic", "private", "groupId", "private", "messageId", "private",
                    "key", "private", "unknown", "private", "limit", "private", "start", "private")).contains("private"));
        }
        assertEquals(List.of("datasource", "topic", "groupId"), tool("consumer_group_lag").inputSchema().get("required"));
        assertEquals(List.of("datasource", "topic"), tool("list_consumer_groups").inputSchema().get("required"));
    }
}
