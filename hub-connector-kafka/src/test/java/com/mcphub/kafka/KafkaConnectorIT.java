package com.mcphub.kafka;

import static com.mcphub.kafka.KafkaTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.ConnectorContractTest;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.ToolUserException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.JsonNode;

@Testcontainers
class KafkaConnectorIT extends ConnectorContractTest {
    private static final String TOPIC = "pay.order.new";
    private static final String GROUP = "worker-orders";
    private static final TopicPartition PARTITION = new TopicPartition(TOPIC, 0);
    private static final long START = Instant.now().minusSeconds(120).toEpochMilli();

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:4.4.0")
            .withEnv("KAFKA_TRANSACTION_STATE_LOG_REPLICATION_FACTOR", "1")
            .withEnv("KAFKA_TRANSACTION_STATE_LOG_MIN_ISR", "1");

    private static Map<String, Object> client() {
        return Map.of("bootstrap.servers", KAFKA.getBootstrapServers(), "default.api.timeout.ms", 30000);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // 生产和设置消费位点仅用于准备容器中的测试数据。
    @BeforeAll
    static void seed() throws Exception {
        try (Admin admin = Admin.create(client());
             var writer = new KafkaProducer<>(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()),
                     new ByteArraySerializer(), new ByteArraySerializer())) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 2, (short) 1), new NewTopic("pay.other", 1, (short) 1),
                    new NewTopic("outside", 1, (short) 1))).all().get(30, TimeUnit.SECONDS);
            byte[][] data = {bytes("已付款"), bytes("{\"inner\":[{\"token\":\"hidden\",\"phone\":\"13212345678\",\"name\":\"可见\"}]}"),
                    new byte[]{(byte) 0xc0, (byte) 0x80}, null, bytes("Authorization: Bearer hidden")};
            // 前两条只差 1ms，末条时间回退，按时间定位首个位点后仍要按位点读取它。
            long[] timestamps = {START, START + 1, START + 2000, START + 3000, START};
            for (int i = 0; i < data.length; i++) {
                var record = new ProducerRecord<>(TOPIC, 0, timestamps[i], bytes("k" + i % 2), data[i]);
                record.headers().add("trace", bytes("hidden"));
                writer.send(record).get(20, TimeUnit.SECONDS);
            }
            var offsets = Map.of(PARTITION, new OffsetAndMetadata(2), new TopicPartition("pay.other", 0), new OffsetAndMetadata(0));
            admin.alterConsumerGroupOffsets(GROUP, offsets).all().get(20, TimeUnit.SECONDS);
            admin.alterConsumerGroupOffsets("private", offsets).all().get(20, TimeUnit.SECONDS);
        }
    }

    @Override
    protected KafkaConnector connector() {
        return new KafkaConnector();
    }

    @Override
    protected DatasourceDef reachableDef() {
        return def(KAFKA.getBootstrapServers(), true);
    }

    @Override
    protected DatasourceDef unreachableDef() {
        return def("127.0.0.1:1", false);
    }

    private JsonNode query(String name, Map<String, Object> args) {
        var result = call(reachableDef(), name, args, GRANT);
        JsonNode value = JSON.valueToTree(result.content());
        assertEquals(result.rowCount(), value.get("items").size());
        assertFalse(value.toString().contains("hidden"));
        return value;
    }

    @Test
    void intersectsTopicScopesAndReportsPartitionHealthWithoutBrokerAddresses() {
        JsonNode topics = query("list_topics", Map.of()).get("items");
        assertEquals(1, topics.size());
        assertEquals(TOPIC, topics.get(0).get("topic").asString());
        assertEquals(2, call(reachableDef(), "list_topics", Map.of(), DataPermission.grantedOnly()).rowCount());
        assertEquals(0, query("list_topics", Map.of("prefix", "pay.other")).get("items").size());
        var result = query("describe_topic", Map.of("topic", TOPIC));
        assertFalse(result.toString().contains(KAFKA.getHost()));
        JsonNode partitions = result.get("items");
        assertEquals(2, partitions.size());
        assertEquals(1, partitions.get(0).get("isr").size());
        assertEquals(5, partitions.get(0).get("endOffset").asLong());
        assertEquals(0, partitions.get(1).get("endOffset").asLong());
    }

    @Test
    void lagOmitsOtherTopicsAndDistinguishesUncommittedPartitions() {
        var groups = query("list_consumer_groups", Map.of()).get("items");
        assertEquals(1, groups.size());
        assertEquals(GROUP, groups.get(0).get("groupId").asString());
        var lag = query("consumer_group_lag", Map.of("groupId", GROUP));
        assertFalse(lag.toString().contains("pay.other"));
        var first = lag.get("items").get(0);
        assertEquals(2, first.get("committedOffset").asLong());
        assertEquals(3, first.get("lag").asLong());
        var explicit = query("consumer_group_lag", Map.of("groupId", GROUP, "topic", TOPIC));
        assertEquals(2, explicit.get("items").size());
        assertTrue(explicit.get("items").get(1).get("lag").isNull());
        assertTrue(explicit.get("items").get(1).get("committedOffset").isNull());
    }

    @Test
    void samplesWithoutJoiningAGroupOrChangingOffsets() throws Exception {
        try (var admin = Admin.create(client())) {
            var before = admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS);
            var page = query("read_messages", Map.of("topic", TOPIC, "partition", 0, "offset", "0", "limit", 2));
            assertTrue(page.get("truncated").asBoolean());
            assertEquals(2, page.get("nextOffset").asLong());
            var samples = page.get("items");
            assertEquals("已付款", samples.get(0).get("value").asString());
            assertEquals("k0", samples.get(0).get("key").asString());
            assertTrue(samples.get(1).toString().contains("可见"));
            assertFalse(samples.get(1).toString().contains("13212345678"));
            var tail = query("read_messages", Map.of("topic", TOPIC, "partition", 0, "limit", 3));
            assertEquals(2, tail.get("items").get(0).get("offset").asLong());
            assertTrue(tail.get("items").get(0).get("value").asString().contains("2"));
            assertTrue(tail.get("items").get(1).get("value").isNull());
            assertEquals("******", tail.get("items").get(2).get("value").asString());
            assertEquals(before, admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS));
            var group = admin.describeConsumerGroups(List.of(GROUP)).all().get(10, TimeUnit.SECONDS).get(GROUP);
            assertTrue(group.members().isEmpty());
            assertEquals(Set.of(GROUP, "private"), admin.listGroups().all().get(10, TimeUnit.SECONDS).stream()
                    .map(g -> g.groupId()).collect(java.util.stream.Collectors.toSet()));
        }
    }

    @Test
    void fractionalStartSelectsTheNextOffsetAndPreservesLaterOffsetsWithOlderTimestamps() {
        var start = Instant.ofEpochMilli(START);
        var exact = query("read_messages", Map.of("topic", TOPIC, "partition", 0, "start", start.toString()));
        assertEquals(0, exact.get("startOffset").asLong());
        var page = query("read_messages", Map.of("topic", TOPIC, "partition", 0, "start", start.plusNanos(500_000).toString()));
        assertEquals(1, page.get("startOffset").asLong());
        var items = page.get("items");
        assertEquals(4, items.size());
        assertEquals(1, items.get(0).get("offset").asLong());
        assertEquals(4, items.get(3).get("offset").asLong());
        assertEquals(start.toString(), items.get(3).get("timestamp").asString());
    }

    @Test
    void supportsTimestampAndExactKeyWithoutWaitingForNewData() {
        var page = query("read_messages", Map.of("topic", TOPIC, "partition", 0, "start", START + 2000, "key", "k1"));
        assertEquals(1, page.get("items").size());
        assertEquals(3, page.get("items").get(0).get("offset").asLong());
        assertEquals(0, query("read_messages", Map.of("topic", TOPIC, "partition", 0, "start", "now")).get("items").size());
        assertEquals(0, query("read_messages", Map.of("topic", TOPIC, "partition", 1)).get("items").size());
        assertThrows(ToolUserException.class, () -> query("read_messages", Map.of("topic", TOPIC, "partition", 2)));
    }

    @Test
    void snapshotsSkipAbortedTransactionsAndAdvancePastControlRecords() throws Exception {
        var config = Map.<String, Object>of("bootstrap.servers", KAFKA.getBootstrapServers(), "transactional.id", "fixture");
        try (var writer = new KafkaProducer<>(config, new ByteArraySerializer(), new ByteArraySerializer())) {
            writer.initTransactions();
            writer.beginTransaction();
            writer.send(new ProducerRecord<>("pay.other", 0, null, bytes("aborted"))).get(10, TimeUnit.SECONDS);
            writer.abortTransaction();
            writer.beginTransaction();
            writer.send(new ProducerRecord<>("pay.other", 0, null, bytes("visible"))).get(10, TimeUnit.SECONDS);
            writer.commitTransaction();
        }
        var params = Map.<String, Object>of("topic", "pay.other", "partition", 0, "offset", 0);
        var page = call(reachableDef(), "read_messages", params, DataPermission.grantedOnly());
        assertEquals(1, page.rowCount());
        assertTrue(page.content().toString().contains("visible"));
        assertFalse(page.content().toString().contains("aborted"));
        JsonNode content = JSON.valueToTree(page.content());
        assertEquals(content.get("endOffset"), content.get("nextOffset"));
        var control = call(reachableDef(), "read_messages", Map.of("topic", "pay.other", "partition", 0, "limit", 1),
                DataPermission.grantedOnly());
        assertEquals(0, control.rowCount());
    }

    @Test
    void rejectsPastEndOffsetsAndKeepsPerCallerRangesOnSharedHandle() {
        assertThrows(ToolUserException.class, () -> query("read_messages",
                Map.of("topic", TOPIC, "partition", 0, "offset", 10)));
        var ds = reachableDef();
        try (var h = connector().open(ds, POLICY)) {
            assertEquals(2, h.call(KafkaToolProvider.Operation.LIST_TOPICS, Map.of(), DataPermission.grantedOnly()).rowCount());
            assertEquals(1, h.call(KafkaToolProvider.Operation.LIST_TOPICS, Map.of(), GRANT).rowCount());
            var disjoint = new DataPermission(Set.of(), Set.of("outside"), Set.of(), false);
            assertEquals(0, h.call(KafkaToolProvider.Operation.LIST_TOPICS, Map.of(), disjoint).rowCount());
            assertEquals(1, h.call(KafkaToolProvider.Operation.LIST_TOPICS, Map.of(), GRANT).rowCount());
        }
    }

    @Test
    void missingTopicIsNeverCreated() throws Exception {
        String missing = "pay.order.missing";
        assertThrows(ToolUserException.class, () -> query("read_messages", Map.of("topic", missing, "partition", 0)));
        try (var admin = Admin.create(client())) {
            assertFalse(admin.listTopics().names().get(10, TimeUnit.SECONDS).contains(missing));
        }
    }
}
