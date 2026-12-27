package com.mcphub.kafka;

import static com.mcphub.kafka.KafkaTestSupport.GRANT;
import static com.mcphub.kafka.KafkaTestSupport.POLICY;
import static com.mcphub.kafka.KafkaTestSupport.call;
import static com.mcphub.kafka.KafkaTestSupport.def;
import static com.mcphub.kafka.KafkaTestSupport.tool;
import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.DataPermission;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolUserException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.common.config.types.Password;
import org.apache.kafka.common.security.JaasContext;
import org.junit.jupiter.api.Test;

class KafkaConnectorTest {
    private final KafkaConnector connector = new KafkaConnector();

    @Test
    void metadataOnlyByDefaultWithStrictBrokerAndPrefixValidation() {
        var fields = connector.configFields();
        assertEquals("false", fields.stream().filter(f -> f.key().equals("allowMessageRead")).findFirst().orElseThrow().defaultValue());
        assertEquals(Set.of("allowMessageRead", "allowedGroupPrefixes"), fields.stream().filter(f -> f.exposed())
                .map(f -> f.key()).collect(java.util.stream.Collectors.toSet()));
        assertEquals("topic", connector.prefixTarget());
        assertFalse(connector.supportsWrite());
        connector.validateConfig(Map.of("bootstrapServers", "b1:9092, b2.example:29092,[::1]:9093"));
        for (String raw : List.of("", "host", "tcp://broker:9092", "user:private@server:9092", "b:0", "b:65536",
                "a:/path", "a:1,,b:2", "a:2,", "[bad]:9", "a:4\nb:5")) {
            var ex = assertThrows(IllegalArgumentException.class,
                    () -> connector.validateConfig(Map.of("bootstrapServers", raw)), raw);
            assertFalse(ex.getMessage().contains("private"));
        }
        for (String value : List.of("x*", "a b", "__internal", "a,,b", " ", "/a", "x".repeat(250))) {
            assertThrows(IllegalArgumentException.class, () -> connector.validateConfig(Map.of(
                    "bootstrapServers", "host:9092", "allowedTopicPrefixes", value)), value);
        }
        assertEquals(Set.of("pay.", "PAY."), connector.allowedKeyPrefixes(Map.of("allowedTopicPrefixes", " pay.,PAY.,pay.")));
        assertNotNull(connector.invalidPrefixReason("__"));
        assertNull(connector.invalidPrefixReason("a_b-3."));
        assertThrows(IllegalArgumentException.class, () -> connector.validateConfig(Map.of(
                "bootstrapServers", "b:9", "allowMessageRead", "yes")));
    }

    @Test
    void credentialsRequireExplicitSaslAndCannotChangeLoginModule() {
        var cfg = new HashMap<>(Map.of("bootstrapServers", "host:9093", "securityProtocol", "SASL_SSL"));
        assertThrows(IllegalArgumentException.class, () -> connector.validateConfig(cfg));
        cfg.put("username", "reader");
        assertThrows(IllegalArgumentException.class, () -> connector.validateSecrets(cfg, Map.of()));
        String secret = "p\\\"; other required x=\"abc";
        for (String mechanism : List.of("PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512")) {
            cfg.put("saslMechanism", mechanism);
            var settings = connector.clientConfig(cfg, Map.of("password", secret), POLICY);
            assertFalse(settings.toString().contains("abc"));
            assertInstanceOf(Password.class, settings.get("sasl.jaas.config"));
            var entries = JaasContext.loadClientContext(settings).configurationEntries();
            assertEquals(1, entries.size());
            assertEquals(secret, entries.getFirst().getOptions().get("password"));
            assertTrue(entries.getFirst().getLoginModuleName().endsWith(
                    mechanism.equals("PLAIN") ? "PlainLoginModule" : "ScramLoginModule"));
            assertEquals("https", settings.get("ssl.endpoint.identification.algorithm"));
        }
        cfg.put("saslMechanism", "OTHER");
        assertThrows(IllegalArgumentException.class, () -> connector.validateConfig(cfg));
        assertThrows(IllegalArgumentException.class, () -> connector.validateSecrets(Map.of(), Map.of("password", "abc")));
        assertThrows(IllegalArgumentException.class, () -> connector.validateConfig(Map.of(
                "bootstrapServers", "b:2", "securityProtocol", "CUSTOM")));
    }

    @Test
    void rejectsOutOfScopeBeforeAnyNetworkOperation() {
        var ds = def("127.0.0.1:1", true);
        for (String topic : List.of("pay.refund", "PAY.order.x", "__consumer_offsets")) {
            var ex = assertThrows(GuardRejectedException.class,
                    () -> call(ds, "describe_topic", Map.of("topic", topic), GRANT));
            assertEquals("KAFKA_TOPIC_SCOPE", ex.rule());
        }
        var broad = DataPermission.grantedOnly();
        assertThrows(GuardRejectedException.class, () -> call(ds, "read_messages",
                Map.of("topic", "other", "partition", 0), broad));
        assertThrows(GuardRejectedException.class, () -> call(ds, "consumer_group_lag", Map.of("groupId", "forbidden"), broad));
        assertThrows(GuardRejectedException.class, () -> call(ds, "consumer_group_lag",
                Map.of("groupId", "worker-admin", "topic", "pay.other"), GRANT));
        assertEquals("KAFKA_MESSAGE_READ", assertThrows(GuardRejectedException.class, () -> call(def("127.0.0.1:1", false),
                "read_messages", Map.of("topic", "pay.order.new", "partition", 0), GRANT)).rule());
        assertThrows(IllegalStateException.class, () -> call(ds, "list_topics", Map.of(), null));
    }

    @Test
    void noWritesOrInjectedOptionsAndNoKeysInAudit() {
        var tools = new KafkaToolProvider().tools();
        assertEquals(5, tools.size());
        for (var tool : tools) {
            assertTrue(tool.readOnly());
            assertEquals("kafka", tool.toolGroup());
            assertEquals(false, tool.inputSchema().get("additionalProperties"));
            assertThrows(ToolUserException.class,
                    () -> call(def("127.0.0.1:1", true), tool.name().substring(6), Map.of("bootstrapServers", "other"), GRANT));
        }
        String audit = tool("read_messages").auditText(Map.of("key", "private-id", "offset", 0, "partition", 2,
                "topic", "private-topic", "username", "private-user", "start", "private-string"));
        assertFalse(audit.contains("private"));
        assertTrue(audit.contains("partition"));
    }

    @Test
    void timestampCeilingRejectsOverflowAndStillRejectsInstantsBeforeTheEpoch() {
        var last = Instant.ofEpochMilli(Long.MAX_VALUE);
        assertDoesNotThrow(() -> KafkaMessages.parse("pay.order.new", Map.of(
                "partition", 0, "start", last.toString()), POLICY, 1));
        for (var invalid : List.of(last.plusNanos(1), last.plusMillis(1), Instant.EPOCH.minusNanos(1))) {
            assertThrows(ToolUserException.class, () -> KafkaMessages.parse("pay.order.new", Map.of(
                    "partition", 0, "start", invalid.toString()), POLICY, 1), invalid.toString());
        }
    }

    @Test
    void rejectsInvalidPartitionTimeOffsetAndLimit() {
        var ds = def("127.0.0.1:1", true);
        for (var options : List.of(Map.of("partition", -1), Map.of("partition", 1.3), Map.of("offset", -1),
                Map.of("offset", "9223372036854775808"), Map.of("offset", 1, "start", "now-1h"),
                Map.of("limit", 0), Map.of("start", "yesterday"), Map.of("key", "k".repeat(5000)))) {
            Map<String, Object> args = new HashMap<>();
            args.put("topic", "pay.order.created");
            args.put("partition", 0);
            args.putAll(options);
            assertThrows(ToolUserException.class, () -> call(ds, "read_messages", args, GRANT), options.toString());
        }
    }
}
