package com.mcphub.rocketmq;

import static com.mcphub.rocketmq.RocketMQTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

import com.mcphub.core.BrokerAddress;
import com.mcphub.core.DataPermission;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.rocketmq.acl.common.AclClientRPCHook;
import org.apache.rocketmq.acl.common.SessionCredentials;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.remoting.protocol.RemotingCommand;
import org.apache.rocketmq.remoting.protocol.RemotingSerializable;
import org.apache.rocketmq.remoting.protocol.RequestCode;
import org.apache.rocketmq.remoting.protocol.ResponseCode;
import org.apache.rocketmq.remoting.protocol.admin.TopicOffset;
import org.apache.rocketmq.remoting.protocol.admin.TopicStatsTable;
import org.apache.rocketmq.remoting.protocol.body.ClusterInfo;
import org.apache.rocketmq.remoting.protocol.body.TopicList;
import org.apache.rocketmq.remoting.protocol.route.BrokerData;
import org.apache.rocketmq.remoting.protocol.route.TopicRouteData;
import org.junit.jupiter.api.Test;

class RocketMQClientTest {
    private static ServerSocket server() throws Exception {
        var server = new ServerSocket(0, 5, InetAddress.ofLiteral("127.0.0.1"));
        server.setSoTimeout(5000);
        return server;
    }

    private static FutureTask<RemotingCommand> reply(ServerSocket server, int code) {
        var task = new FutureTask<>(() -> {
            try (var socket = server.accept()) {
                socket.setSoTimeout(5000);
                var input = new DataInputStream(socket.getInputStream());
                var request = RemotingCommand.decode(input.readNBytes(input.readInt()));
                var response = RemotingCommand.createResponseCommand(code, "sensitive upstream address and credentials");
                response.setOpaque(request.getOpaque());
                var topics = new TopicList();
                topics.setTopicList(Set.of("pay_order_created"));
                response.setBody(topics.encode());
                socket.getOutputStream().write(response.encode().array());
                return request;
            }
        });
        Thread.startVirtualThread(task);
        return task;
    }

    @Test
    void partialMappingSkipsUnverifiedTopicsAndStopsAtPageLimit() throws Exception {
        var routes = new ArrayList<String>();
        var result = listTopics(1, routes, List.of("broker-a"), "pay_order_b_trace", "pay_order_a_trace",
                "pay_order_mixed", "pay_order_one", "pay_order_two", "pay_order_z", "outside");
        assertEquals(Map.of("items", List.of(Map.of("topic", "pay_order_one")), "truncated", true), result.content());
        assertEquals(List.of("pay_order_b_trace", "pay_order_mixed", "pay_order_one"), routes);
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("未核验") && w.contains("可能")));
    }

    @Test
    void fullPageDoesNotScanAnInvisibleTail() throws Exception {
        var names = new String[1001];
        names[0] = "pay_order_a";
        for (int i = 1; i < names.length; i++) {
            names[i] = "pay_order_hidden_" + i;
        }
        var routes = new ArrayList<String>();
        var result = listTopics(1, routes, List.of("broker-a"), names);
        assertEquals(1, routes.size());
        assertEquals(List.of("pay_order_a"), routes);
        assertEquals(Map.of("items", List.of(Map.of("topic", "pay_order_a")), "truncated", true), result.content());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("未核验")));
        assertFalse(result.warnings().toString().contains("pay_order_hidden"));
    }

    @Test
    void partialMappingStopsBeforeAnotherRouteWhenEvenTheSmallestTopicCannotFit() throws Exception {
        var first = Map.of("topic", "pay_order_a");
        var items = List.of(first, Map.of("topic", "z"));
        int one = JSON.writeValueAsBytes(Map.of("items", List.of(first), "truncated", false)).length;
        int two = JSON.writeValueAsBytes(Map.of("items", items, "truncated", false)).length;
        for (int budget : List.of(one, two - 1)) {
            var routes = new ArrayList<String>();
            var result = listWithByteLimit(budget, routes, "pay_order_a", "pay_order_hidden_0", "z");
            assertEquals(List.of("pay_order_a"), routes);
            assertEquals(Map.of("items", List.of(first), "truncated", true), result.content());
            assertTrue(result.warnings().stream().anyMatch(w -> w.contains("未核验")));
        }
        var routes = new ArrayList<String>();
        var result = listWithByteLimit(two, routes, "pay_order_a", "pay_order_hidden_0", "z");
        assertEquals(List.of("pay_order_a", "pay_order_hidden_0", "z"), routes);
        assertEquals(Map.of("items", items, "truncated", false), result.content());
        assertTrue(result.warnings().isEmpty());
        assertEquals(Map.of("items", List.of(first), "truncated", false),
                listWithByteLimit(one, new ArrayList<>(), "pay_order_a").content());
        assertEquals(1, listWithByteLimit(one, new ArrayList<>(), "pay_order_a", "pay_order_unavailable").rowCount());
        assertThrows(ToolUserException.class, () -> listWithByteLimit(one - 1, new ArrayList<>(), "pay_order_a"));
        assertThrows(IllegalStateException.class, () -> listWithByteLimit(two, new ArrayList<>(),
                "pay_order_a", "pay_order_unavailable", "z"));
    }

    private static ToolResult listWithByteLimit(int bytes, List<String> routes, String... names) throws Exception {
        try (var server = server()) {
            var task = serveTopics(server, routes, names);
            String address = "127.0.0.1:" + server.getLocalPort();
            var ds = def(address, false, Map.of("brokerAddresses", "broker-a=" + address, "allowedTopicPrefixes", "pay_,z"));
            var guard = new GuardPolicy(2, 2, POLICY.timeoutSeconds(), POLICY.precheck(), 1000, 1000, 2000, bytes, true, List.of());
            try (var handle = new RocketMQConnector().open(ds, guard)) {
                return handle.call(RocketMQToolProvider.Operation.LIST_TOPICS, Map.of(), DataPermission.grantedOnly());
            } finally {
                task.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void partialMappingRequiresRegisteredBrokersWithMastersForEveryReturnedTopic() throws Exception {
        var routes = new ArrayList<String>();
        var result = listTopics(1, routes, List.of("broker-a", "broker-c"),
                "pay_order_empty", "pay_order_missing", "pay_order_replica", "pay_order_unregistered");
        assertEquals(List.of("pay_order_empty", "pay_order_missing", "pay_order_replica", "pay_order_unregistered"), routes);
        assertEquals(Map.of("items", List.of(), "truncated", false), result.content());
        assertTrue(result.warnings().isEmpty());
    }

    @Test
    void inconsistentBrokerNamesCannotBypassTheSystemTopicCheck() throws Exception {
        try (var server = server()) {
            String address = "127.0.0.1:" + server.getLocalPort();
            var cluster = new ClusterInfo();
            // 表键匹配映射，但记录自报的是另一台 Broker。不能跳过系统主题查询后仅凭表键放行路由。
            cluster.setBrokerAddrTable(Map.of(
                    "broker-a", new BrokerData("test", "broker-x", new HashMap<>(Map.of(0L, address))),
                    "broker-b", new BrokerData("test", "broker-b", new HashMap<>(Map.of(0L, address)))));
            var route = new TopicRouteData();
            route.setBrokerDatas(List.of(new BrokerData("test", "broker-a", new HashMap<>(Map.of(0L, address)))));
            var task = serve(server, request -> switch (request.getCode()) {
                case RequestCode.GET_ALL_TOPIC_LIST_FROM_NAMESERVER, RequestCode.GET_SYSTEM_TOPIC_LIST_FROM_BROKER ->
                        topics("pay_order_private_trace");
                case RequestCode.GET_SYSTEM_TOPIC_LIST_FROM_NS -> topics();
                case RequestCode.GET_BROKER_CLUSTER_INFO -> cluster;
                case RequestCode.GET_ROUTEINFO_BY_TOPIC -> route;
                default -> throw new AssertionError(request.getCode());
            });
            var ds = def(address, false, Map.of("brokerAddresses", "broker-a=" + address));
            var error = assertThrows(ToolUserException.class, () -> call(ds, "list_topics", Map.of(), GRANT));
            assertFalse(error.getMessage().contains("broker-x"));
            task.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void actualGuardLimitStopsRouteChecksWhenRequestedLimitIsLarger() throws Exception {
        var names = new String[101];
        for (int i = 0; i < 100; i++) {
            names[i] = "pay_order_ok_" + i;
        }
        names[100] = "pay_order_unavailable";
        var routes = new ArrayList<String>();
        var result = listTopics(200, routes, List.of("broker-a"), names);
        assertEquals(100, result.rowCount());
        assertEquals(100, routes.size());
        assertTrue(JSON.valueToTree(result.content()).get("truncated").asBoolean());
        assertTrue(result.warnings().stream().anyMatch(w -> w.contains("未核验")));
    }

    @Test
    void partialMappingScansUntilTheLastCandidateAndDoesNotCountFilteredNames() throws Exception {
        var names = new ArrayList<>(List.of("pay_order_a_trace", "pay_order_one", "pay_order_z_trace", "pay_refund", "outside"));
        for (int i = 0; i < 64; i++) {
            names.add("pay_order_hidden_" + i);
        }
        for (int limit : List.of(1, 2)) {
            var routes = new ArrayList<String>();
            var result = listTopics(limit, routes, List.of("broker-a"), names.toArray(String[]::new));
            assertEquals(65, routes.size());
            assertEquals("pay_order_one", routes.getLast());
            assertEquals(Map.of("items", List.of(Map.of("topic", "pay_order_one")), "truncated", false), result.content());
            assertTrue(result.warnings().isEmpty());
        }
    }

    @Test
    void unreachableRouteFailsOnlyWhenNeededToFillThePage() throws Exception {
        var routes = new ArrayList<String>();
        var result = listTopics(1, routes, List.of("broker-a"), "pay_order_a", "pay_order_unavailable");
        assertEquals(List.of("pay_order_a"), routes);
        assertEquals(Map.of("items", List.of(Map.of("topic", "pay_order_a")), "truncated", true), result.content());
        assertThrows(IllegalStateException.class,
                () -> listTopics(1, new ArrayList<>(), List.of("broker-a"), "pay_order_unavailable"));
        assertThrows(IllegalStateException.class,
                () -> listTopics(2, new ArrayList<>(), List.of("broker-a"), "pay_order_a", "pay_order_unavailable"));
    }

    @Test
    void noMappingAndFullMappingKnowWhetherMoreVisibleTopicsExistWithoutCheckingRoutes() throws Exception {
        for (var mapped : List.of(List.<String>of(), List.of("broker-a", "broker-b"))) {
            var routes = new ArrayList<String>();
            var exact = listTopics(1, routes, mapped, "pay_order_one", "pay_order_z_trace", "pay_refund");
            assertEquals(Map.of("items", List.of(Map.of("topic", "pay_order_one")), "truncated", false), exact.content());
            assertTrue(exact.warnings().isEmpty());
            var more = listTopics(1, routes, mapped, "pay_order_one", "pay_order_two");
            assertEquals(Map.of("items", List.of(Map.of("topic", "pay_order_one")), "truncated", true), more.content());
            assertFalse(more.warnings().stream().anyMatch(w -> w.contains("未核验")));
            assertTrue(routes.isEmpty());
        }
    }

    @Test
    void windowWithoutAWholeMillisecondChecksTheTopicButSkipsTheMessageRpc() throws Exception {
        try (var server = server()) {
            var requests = new ArrayList<String>();
            String topic = "pay_order_one";
            var task = serveTopics(server, requests, topic);
            String address = "127.0.0.1:" + server.getLocalPort();
            var ds = def(address, true, Map.of("brokerAddresses", "broker-a=" + address));
            var result = assertDoesNotThrow(() -> call(ds, "query_messages", Map.of("topic", topic, "key", "order",
                    "start", "2026-05-20T00:00:00.000001Z", "end", "2026-05-20T00:00:00.000999Z"), GRANT));
            task.get(5, TimeUnit.SECONDS);
            assertEquals(List.of(topic), requests);
            assertEquals(Map.of("topic", topic, "items", List.of(), "truncated", false), result.content());
        }
    }

    @Test
    void pingReusesTheFirstVisibleTopicRouteAndStillChecksItsQueues() throws Exception {
        try (var server = server()) {
            var requests = new ArrayList<String>();
            var task = serveTopics(server, requests, "pay_order_hidden_0", "pay_order_one", "pay_order_unavailable");
            String address = "127.0.0.1:" + server.getLocalPort();
            var ds = def(address, false, Map.of("brokerAddresses", "broker-a=" + address));
            try (var handle = new RocketMQConnector().open(ds, POLICY)) {
                handle.ping();
            }
            task.get(5, TimeUnit.SECONDS);
            assertEquals(List.of("pay_order_hidden_0", "pay_order_one", "queues:pay_order_one"), requests);
        }
    }

    private static ToolResult listTopics(int limit, List<String> routes, List<String> mapped, String... names) throws Exception {
        try (var server = server()) {
            var task = serveTopics(server, routes, names);
            String address = "127.0.0.1:" + server.getLocalPort();
            String mapping = mapped.stream().map(name -> name + "=" + address).collect(Collectors.joining(","));
            var ds = def(address, false, mapped.isEmpty() ? Map.of() : Map.of("brokerAddresses", mapping));
            try {
                return call(ds, "list_topics", Map.of("limit", limit), GRANT);
            } finally {
                task.get(5, TimeUnit.SECONDS);
            }
        }
    }

    private static FutureTask<Void> serveTopics(ServerSocket server, List<String> requests, String... names) {
        String address = "127.0.0.1:" + server.getLocalPort();
        var a = new BrokerData("test", "broker-a", new HashMap<>(Map.of(0L, address)));
        var b = new BrokerData("test", "broker-b", new HashMap<>(Map.of(0L, address)));
        var cluster = new ClusterInfo();
        cluster.setBrokerAddrTable(Map.of("broker-a", a, "broker-b", b));
        return serve(server, request -> switch (request.getCode()) {
            case RequestCode.GET_ALL_TOPIC_LIST_FROM_NAMESERVER -> topics(names);
            case RequestCode.GET_SYSTEM_TOPIC_LIST_FROM_NS -> topics("pay_order_z_trace");
            case RequestCode.GET_BROKER_CLUSTER_INFO -> cluster;
            case RequestCode.GET_SYSTEM_TOPIC_LIST_FROM_BROKER -> topics("pay_order_a_trace");
            case RequestCode.GET_TOPIC_STATS_INFO -> {
                requests.add("queues:" + request.getExtFields().get("topic"));
                yield new TopicStatsTable();
            }
            case RequestCode.GET_ROUTEINFO_BY_TOPIC -> {
                String topic = request.getExtFields().get("topic");
                requests.add(topic);
                if ("pay_order_unavailable".equals(topic)) {
                    yield null;
                }
                var route = new TopicRouteData();
                route.setBrokerDatas(switch (topic) {
                    case "pay_order_b_trace" -> List.of(b);
                    case "pay_order_empty" -> List.of();
                    case "pay_order_missing" -> List.of(new BrokerData("test", "broker-a", new HashMap<>()));
                    case "pay_order_mixed" -> List.of(a, b);
                    case "pay_order_replica" -> List.of(new BrokerData("test", "broker-a", new HashMap<>(Map.of(1L, address))));
                    case "pay_order_unregistered" -> List.of(new BrokerData("test", "broker-c", new HashMap<>(Map.of(0L, address))));
                    default -> topic.startsWith("pay_order_hidden_") ? List.of(b) : List.of(a);
                });
                yield route;
            }
            default -> throw new AssertionError(request.getCode());
        });
    }

    private static TopicList topics(String... names) {
        var result = new TopicList();
        result.setTopicList(Set.of(names));
        return result;
    }

    // 在同一条回环连接上模拟 NameServer 和映射后的 Broker，直到查询主动结束。
    private static FutureTask<Void> serve(ServerSocket server, Function<RemotingCommand, RemotingSerializable> handler) {
        var task = new FutureTask<Void>(() -> {
            try (var socket = server.accept()) {
                socket.setSoTimeout(5000);
                var input = new DataInputStream(socket.getInputStream());
                while (true) {
                    int size;
                    try {
                        size = input.readInt();
                    } catch (EOFException end) {
                        return null;
                    }
                    var request = RemotingCommand.decode(input.readNBytes(size));
                    var body = handler.apply(request);
                    if (body == null) {
                        return null; // 模拟上游未回复即断开连接。
                    }
                    var response = RemotingCommand.createResponseCommand(ResponseCode.SUCCESS, null);
                    response.setOpaque(request.getOpaque());
                    response.setBody(body.encode());
                    socket.getOutputStream().write(response.encode().array());
                }
            }
        });
        Thread.startVirtualThread(task);
        return task;
    }

    @Test
    void aNameServerThatOnlySendsTheLengthDoesNotExhaustTheFailoverBudget() throws Exception {
        try (var slow = server(); var healthy = server()) {
            var stalled = new FutureTask<>(() -> {
                try (var socket = slow.accept()) {
                    socket.setSoTimeout(5000);
                    var input = new DataInputStream(socket.getInputStream());
                    input.readNBytes(input.readInt());
                    new DataOutputStream(socket.getOutputStream()).writeInt(100);
                    return input.read();
                }
            });
            Thread.startVirtualThread(stalled);
            var response = reply(healthy, ResponseCode.SUCCESS);
            var servers = BrokerAddress.parseList("127.0.0.1:" + slow.getLocalPort() + ",127.0.0.1:" + healthy.getLocalPort());
            try (var client = new RocketMQClient(servers, Map.of(), false, null, 2); var session = client.session()) {
                assertEquals(Set.of("pay_order_created"), session.topics(false));
            }
            assertEquals(-1, stalled.get(5, TimeUnit.SECONDS));
            assertEquals(RequestCode.GET_ALL_TOPIC_LIST_FROM_NAMESERVER, response.get(5, TimeUnit.SECONDS).getCode());
        }
    }

    @Test
    void aMappingPointingAtAnotherLiveBrokerIsNotAnEmptyOrSuccessfulQuery() throws Exception {
        try (var server = server()) {
            String topic = "pay_order_created";
            var stats = new TopicStatsTable();
            stats.getOffsetTable().put(new MessageQueue(topic, "broker-b", 0), new TopicOffset());
            var task = serve(server, request -> stats);
            var address = BrokerAddress.parse("127.0.0.1:" + server.getLocalPort());
            try (var client = new RocketMQClient(List.of(address), Map.of("broker-a", address), false, null, 5);
                 var session = client.session()) {
                var broker = new RocketMQClient.Broker("broker-a", address);
                var error = assertThrows(ToolUserException.class, () -> session.queues(broker, topic));
                assertTrue(error.getMessage().contains("映射"));
                assertFalse(error.getMessage().contains("broker-b"));
            }
            task.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void mappingWithNoRegisteredBrokerDoesNotPassTheConnectionTest() throws Exception {
        var cluster = new ClusterInfo();
        cluster.setBrokerAddrTable(Map.of("broker-b", new BrokerData("test", "broker-b",
                new HashMap<>(Map.of(0L, "127.0.0.1:2")))));
        try (var server = server()) {
            var task = serve(server, request -> switch (request.getCode()) {
                case RequestCode.GET_ALL_TOPIC_LIST_FROM_NAMESERVER -> topics("pay_order_created");
                case RequestCode.GET_SYSTEM_TOPIC_LIST_FROM_NS -> topics();
                case RequestCode.GET_BROKER_CLUSTER_INFO -> cluster;
                case RequestCode.GET_ROUTEINFO_BY_TOPIC -> {
                    var route = new TopicRouteData();
                    route.setBrokerDatas(List.copyOf(cluster.getBrokerAddrTable().values()));
                    yield route;
                }
                default -> throw new AssertionError(request.getCode());
            });
            var ds = def("127.0.0.1:" + server.getLocalPort(), false, Map.of("brokerAddresses", "broker-a=127.0.0.1:1"));
            try (var handle = new RocketMQConnector().open(ds, POLICY)) {
                assertThrows(IllegalStateException.class, handle::ping);
            }
            task.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void aclSignsRequestsWithoutSendingTheSecretAndTriesAnotherNameServer() throws Exception {
        try (var server = server()) {
            var result = reply(server, ResponseCode.SUCCESS);
            var ds = def("127.0.0.1:1,127.0.0.1:" + server.getLocalPort(), false);
            var hook = new AclClientRPCHook(new SessionCredentials("reader", "test-only-secret"));
            try (var client = new RocketMQClient(BrokerAddress.parseList(ds.config().get("namesrvAddr")),
                    Map.of(), false, hook, 5); var session = client.session()) {
                assertEquals(Set.of("pay_order_created"), session.topics(false));
            }
            RemotingCommand request = result.get(5, TimeUnit.SECONDS);
            assertEquals(RequestCode.GET_ALL_TOPIC_LIST_FROM_NAMESERVER, request.getCode());
            assertEquals("reader", request.getExtFields().get("AccessKey"));
            assertFalse(request.getExtFields().get("Signature").isBlank());
            assertFalse(request.toString().contains("test-only-secret"));
        }
    }

    @Test
    void hostileRemarksAndOversizedFramesAreNotForwarded() throws Exception {
        try (var server = server()) {
            var response = reply(server, ResponseCode.NO_PERMISSION);
            var ds = def("127.0.0.1:" + server.getLocalPort(), false);
            var ex = assertThrows(ToolUserException.class, () -> call(ds, "list_topics", Map.of(), GRANT));
            assertFalse(ex.getMessage().contains("sensitive"));
            assertNull(ex.getCause());
            response.get(5, TimeUnit.SECONDS);
            var task = new FutureTask<>(() -> {
                try (var socket = server.accept()) {
                    new DataOutputStream(socket.getOutputStream()).writeInt(Integer.MAX_VALUE);
                    return true;
                }
            });
            Thread.startVirtualThread(task);
            assertThrows(IllegalStateException.class, () -> call(ds, "list_topics", Map.of(), GRANT));
            assertTrue(task.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void tlsDoesNotFallBackToPlaintextAndCloseIsIdempotent() throws Exception {
        try (var server = server()) {
            var hello = new FutureTask<>(() -> {
                try (var socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    return socket.getInputStream().read();
                }
            });
            Thread.startVirtualThread(hello);
            var ds = def("127.0.0.1:" + server.getLocalPort(), false, Map.of("useTls", "true"));
            var handle = new RocketMQConnector().open(ds, POLICY);
            var failure = assertThrows(IllegalStateException.class, handle::ping);
            assertFalse(failure.getMessage().contains("127.0.0.1"));
            assertEquals(22, hello.get(5, TimeUnit.SECONDS)); // TLS Handshake
            handle.close();
            handle.close();
            assertThrows(IllegalStateException.class, handle::ping);
        }
    }
}
