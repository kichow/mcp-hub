package com.mcphub.rocketmq;

import static com.mcphub.rocketmq.RocketMQTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.ConnectorContractTest;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolUserException;
import com.mcphub.rocketmq.RocketMQToolProvider.Operation;
import java.io.DataInputStream;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.rocketmq.common.MQVersion;
import org.apache.rocketmq.remoting.protocol.RemotingCommand;
import org.apache.rocketmq.remoting.protocol.RemotingSerializable;
import org.apache.rocketmq.remoting.protocol.RequestCode;
import org.apache.rocketmq.remoting.protocol.ResponseCode;
import org.apache.rocketmq.remoting.protocol.header.QueryConsumerOffsetRequestHeader;
import org.apache.rocketmq.remoting.protocol.header.UpdateConsumerOffsetRequestHeader;
import org.apache.rocketmq.remoting.protocol.subscription.SubscriptionGroupConfig;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;

@Testcontainers
class RocketMQConnectorIT extends ConnectorContractTest {
    private static final String TOPIC = "pay_order_created";
    private static final String GROUP = "worker-orders";
    private static final String KEY = "order-0927";
    private static String messageId;

    @Container
    static final GenericContainer<?> MQ = new GenericContainer<>("apache/rocketmq:5.3.3")
            .withExposedPorts(9876, 10911)
            .withEnv("NAMESRV_ADDR", "127.0.0.1:9876")
            .withEnv("JAVA_OPT_EXT", "-Xms128m -Xmx256m -Xmn64m -XX:MaxDirectMemorySize=256m -XX:ActiveProcessorCount=2")
            .withCommand("bash", "-ec", """
                    cat >/tmp/hub-broker.conf <<'CONF'
                    brokerClusterName=HubTestCluster
                    brokerName=broker-a
                    brokerId=0
                    brokerIP1=127.0.0.1
                    listenPort=10911
                    autoCreateTopicEnable=false
                    autoCreateSubscriptionGroup=false
                    traceTopicEnable=true
                    msgTraceTopicName=pay_order_trace
                    mappedFileSizeCommitLog=16777216
                    maxIndexNum=100000
                    maxHashSlotNum=50000
                    CONF
                    sh mqnamesrv &
                    until (echo >/dev/tcp/127.0.0.1/9876) 2>/dev/null; do sleep 0.2; done
                    exec sh mqbroker -n 127.0.0.1:9876 -c /tmp/hub-broker.conf
                    """)
            .waitingFor(Wait.forLogMessage(".*The broker.*boot success.*\\n", 1).withStartupTimeout(Duration.ofSeconds(90)));

    private static String admin(String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("env", "_JAVA_OPTIONS=-Xms64m -Xmx192m -Xmn32m", "sh", "mqadmin"));
        command.addAll(List.of(args));
        var result = MQ.execInContainer(command.toArray(String[]::new));
        assertEquals(0, result.getExitCode(), result.getStderr());
        return result.getStdout();
    }

    @BeforeAll
    static void seed() throws Exception {
        for (String topic : List.of(TOPIC, "pay_other", "outside")) {
            var output = admin("updateTopic", "-b", "127.0.0.1:10911", "-t", topic, "-r", "2", "-w", "2");
            assertTrue(output.toLowerCase().contains("success"), output);
        }
        for (String body : List.of("{\"token\":\"private\",\"phone\":\"13212345678\",\"status\":\"paid\"}", "second")) {
            var output = admin("sendMessage", "-t", TOPIC, "-b", "broker-a", "-i", "0", "-k", KEY,
                    "-c", "created", "-p", body);
            var match = Pattern.compile("SEND_OK\\s+([a-fA-F0-9]{32,56})").matcher(output);
            assertTrue(match.find(), output);
            if (messageId == null) {
                messageId = match.group(1);
            }
        }
        for (String group : List.of(GROUP, "outside-group")) {
            var subscription = new SubscriptionGroupConfig();
            subscription.setGroupName(group);
            var create = RemotingCommand.createRequestCommand(RequestCode.UPDATE_AND_CREATE_SUBSCRIPTIONGROUP, null);
            create.setBody(RemotingSerializable.encode(subscription));
            raw(create);
            var header = new UpdateConsumerOffsetRequestHeader();
            header.setTopic(TOPIC);
            header.setConsumerGroup(group);
            header.setQueueId(0);
            header.setCommitOffset(group.equals(GROUP) ? 1L : 0L);
            header.setBrokerName("broker-a");
            raw(RemotingCommand.createRequestCommand(RequestCode.UPDATE_CONSUMER_OFFSET, header));
        }
    }

    // 仅测试夹具写入临时 Broker，独立读取原始位点，避免用被测工具为自身作证。
    private static RemotingCommand raw(RemotingCommand request) throws Exception {
        try (var socket = new Socket(MQ.getHost(), MQ.getMappedPort(10911))) {
            socket.setSoTimeout(5000);
            request.setVersion(MQVersion.CURRENT_VERSION);
            socket.getOutputStream().write(request.encode().array());
            var input = new DataInputStream(socket.getInputStream());
            var response = RemotingCommand.decode(input.readNBytes(input.readInt()));
            assertEquals(ResponseCode.SUCCESS, response.getCode(), response.getRemark());
            return response;
        }
    }

    private static String offset() throws Exception {
        var header = new QueryConsumerOffsetRequestHeader();
        header.setTopic(TOPIC);
        header.setConsumerGroup(GROUP);
        header.setQueueId(0);
        header.setSetZeroIfNotFound(false);
        return raw(RemotingCommand.createRequestCommand(RequestCode.QUERY_CONSUMER_OFFSET, header)).getExtFields().get("offset");
    }

    @Override
    protected RocketMQConnector connector() {
        return new RocketMQConnector();
    }

    @Override
    protected DatasourceDef reachableDef() {
        return def(MQ.getHost() + ":" + MQ.getMappedPort(9876), true,
                Map.of("brokerAddresses", "broker-a=" + MQ.getHost() + ":" + MQ.getMappedPort(10911)));
    }

    @Override
    protected DatasourceDef unreachableDef() {
        return def("127.0.0.1:1", false);
    }

    private JsonNode query(String name, Map<String, Object> args) {
        var result = JSON.valueToTree(call(reachableDef(), name, args, GRANT).content());
        assertFalse(result.toString().contains("127.0.0.1"));
        assertFalse(result.toString().contains("private"));
        assertFalse(result.toString().contains("13212345678"));
        return result;
    }

    @Test
    void listsOnlyAuthorizedTopicsAndExcludesDynamicSystemTopics() {
        var topics = query("list_topics", Map.of()).get("items");
        assertEquals(1, topics.size(), topics.toString());
        assertEquals(TOPIC, topics.get(0).get("topic").asString());
        assertEquals(0, query("list_topics", Map.of("prefix", "other")).get("items").size());
        var all = def(MQ.getHost() + ":" + MQ.getMappedPort(9876), false, Map.of("allowedTopicPrefixes", "Hub"));
        assertEquals(0, call(all, "list_topics", Map.of(), DataPermission.grantedOnly()).rowCount());
        assertThrows(GuardRejectedException.class, () -> call(all, "describe_topic",
                Map.of("topic", "HubTestCluster"), DataPermission.grantedOnly()));
    }

    @Test
    void brokerDefinedTraceTopicIsHiddenEvenWithAnAuthorizedBusinessPrefix() {
        var visible = query("list_topics", Map.of("prefix", "pay_order_trace")).get("items");
        assertEquals(0, visible.size());
        assertThrows(GuardRejectedException.class, () -> query("describe_topic", Map.of("topic", "pay_order_trace")));
        assertThrows(GuardRejectedException.class, () -> query("query_messages", Map.of("topic", "pay_order_trace", "key", KEY)));
    }

    @Test
    void pingChecksABrokerForVisibleTopicsButDoesNotRequireAMatchingTopic() {
        String ns = MQ.getHost() + ":" + MQ.getMappedPort(9876);
        var badBroker = def(ns, false, Map.of("allowedTopicPrefixes", "pay_order_", "brokerAddresses", "broker-a=127.0.0.1:1"));
        try (var handle = connector().open(badBroker, POLICY)) {
            assertThrows(IllegalStateException.class, handle::ping);
        }
        var empty = def(ns, false, Map.of("allowedTopicPrefixes", "empty_", "brokerAddresses", "broker-a=127.0.0.1:1"));
        try (var handle = connector().open(empty, POLICY)) {
            assertDoesNotThrow(handle::ping);
        }
    }

    @Test
    void describesQueuesAndRequiresAllRoutesToBeMappedWhenPinned() {
        var queues = query("describe_topic", Map.of("topic", TOPIC)).get("items");
        assertEquals(2, queues.size());
        assertEquals("broker-a", queues.get(0).get("brokerName").asString());
        assertEquals(2, queues.get(0).get("maxOffset").asLong());
        assertEquals(0, queues.get(0).get("minOffset").asLong());
        assertTrue(query("describe_topic", Map.of("topic", TOPIC, "limit", 1)).get("truncated").asBoolean());
        var bad = def(MQ.getHost() + ":" + MQ.getMappedPort(9876), true,
                Map.of("brokerAddresses", "other=127.0.0.1:1"));
        assertThrows(ToolUserException.class, () -> call(bad, "describe_topic", Map.of("topic", TOPIC), GRANT));
    }

    @Test
    void reusingADatasourceDoesNotReuseThePreviousCallersTopicGrant() {
        var ds = reachableDef();
        var other = new DataPermission(Set.of(), Set.of("pay_other"), Set.of(), false);
        try (var handle = connector().open(ds, POLICY)) {
            for (var grant : List.of(GRANT, other, GRANT)) {
                var page = JSON.valueToTree(handle.call(Operation.LIST_TOPICS, Map.of(), grant).content());
                assertEquals(1, page.get("items").size());
                assertEquals(grant == other ? "pay_other" : TOPIC, page.get("items").get(0).get("topic").asString());
            }
            assertThrows(GuardRejectedException.class, () -> handle.call(Operation.QUERY_MESSAGES,
                    Map.of("topic", TOPIC, "key", KEY), other));
        }
    }

    @Test
    void filtersGroupsAndDistinguishesMissingOffsetsFromZero() throws Exception {
        assertEquals("1", offset());
        var groups = query("list_consumer_groups", Map.of("topic", TOPIC)).get("items");
        assertEquals(1, groups.size(), groups.toString());
        assertEquals(GROUP, groups.get(0).get("groupId").asString());
        var lag = query("consumer_group_lag", Map.of("topic", TOPIC, "groupId", GROUP)).get("items");
        assertEquals(2, lag.size());
        assertEquals(1, lag.get(0).get("committedOffset").asLong());
        assertEquals(1, lag.get(0).get("lag").asLong());
        assertTrue(lag.get(1).get("committedOffset").isNull());
        assertTrue(lag.get(1).get("lag").isNull());
        var zeroGroup = def(MQ.getHost() + ":" + MQ.getMappedPort(9876), false, Map.of(
                "brokerAddresses", "broker-a=" + MQ.getHost() + ":" + MQ.getMappedPort(10911),
                "allowedGroupPrefixes", "outside-"));
        var zero = JSON.valueToTree(call(zeroGroup, "consumer_group_lag",
                Map.of("topic", TOPIC, "groupId", "outside-group"), GRANT).content()).get("items").get(0);
        assertEquals(0, zero.get("committedOffset").asLong());
        assertEquals(2, zero.get("lag").asLong());
        assertThrows(ToolUserException.class, () -> query("consumer_group_lag", Map.of("topic", TOPIC, "groupId", "worker-none")));
        assertEquals("1", offset());
    }

    @Test
    void storeTimeWindowIncludesOnlyMillisecondsInsideBothBounds() {
        var messages = query("query_messages", Map.of("topic", TOPIC, "key", KEY)).get("items");
        assertEquals(2, messages.size());
        long a = messages.get(0).get("storeTimestamp").asLong();
        long b = messages.get(1).get("storeTimestamp").asLong();
        var first = Instant.ofEpochMilli(Math.min(a, b));
        long last = Math.max(a, b);
        String afterFirst = first.plusNanos(500_000).toString();
        var window = query("query_messages", Map.of("topic", TOPIC, "key", KEY, "start", afterFirst, "end", last));
        assertEquals(1, window.get("items").size());
        assertEquals(last, window.get("items").get(0).get("storeTimestamp").asLong());
        var exact = query("query_messages", Map.of("topic", TOPIC, "key", KEY, "start", last,
                "end", Instant.ofEpochMilli(last).plusNanos(1).toString()));
        assertEquals(1, exact.get("items").size());
        var empty = query("query_messages", Map.of("topic", TOPIC, "key", KEY, "start", afterFirst,
                "end", first.plusNanos(999_999).toString()));
        assertTrue(empty.get("items").isEmpty());
        assertFalse(empty.get("truncated").asBoolean());
    }

    @Test
    void queriesByKeyAndClientIdWithoutJoiningOrAdvancingTheGroup() throws Exception {
        assertEquals("1", offset());
        var messages = query("query_messages", Map.of("topic", TOPIC, "key", KEY)).get("items");
        assertEquals(2, messages.size(), messages.toString());
        var result = query("query_messages", Map.of("topic", TOPIC, "messageId", messageId)).get("items");
        assertEquals(1, result.size());
        assertEquals(messageId, result.get(0).get("messageId").asString());
        assertEquals("paid", result.get(0).get("body").get("status").asString());
        assertEquals("created", result.get(0).get("tags").asString());
        assertEquals(0, query("query_messages", Map.of("topic", TOPIC, "key", "absent")).get("items").size());
        assertTrue(query("query_messages", Map.of("topic", TOPIC, "key", KEY, "limit", 1)).get("truncated").asBoolean());
        assertEquals("1", offset());
    }
}
