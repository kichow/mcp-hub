package com.mcphub.rocketmq;

import com.mcphub.core.BrokerAddress;
import com.mcphub.core.ToolUserException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiPredicate;
import org.apache.rocketmq.acl.common.AclClientRPCHook;
import org.apache.rocketmq.common.MixAll;
import org.apache.rocketmq.common.message.MessageQueue;
import org.apache.rocketmq.remoting.CommandCustomHeader;
import org.apache.rocketmq.remoting.protocol.RemotingCommand;
import org.apache.rocketmq.remoting.protocol.RemotingSerializable;
import org.apache.rocketmq.remoting.protocol.RequestCode;
import org.apache.rocketmq.remoting.protocol.ResponseCode;
import org.apache.rocketmq.remoting.protocol.admin.TopicOffset;
import org.apache.rocketmq.remoting.protocol.admin.TopicStatsTable;
import org.apache.rocketmq.remoting.protocol.body.ClusterInfo;
import org.apache.rocketmq.remoting.protocol.body.GroupList;
import org.apache.rocketmq.remoting.protocol.body.TopicList;
import org.apache.rocketmq.remoting.protocol.header.GetTopicStatsInfoRequestHeader;
import org.apache.rocketmq.remoting.protocol.header.QueryConsumerOffsetRequestHeader;
import org.apache.rocketmq.remoting.protocol.header.QueryMessageRequestHeader;
import org.apache.rocketmq.remoting.protocol.header.QueryTopicConsumeByWhoRequestHeader;
import org.apache.rocketmq.remoting.protocol.header.namesrv.GetRouteInfoRequestHeader;
import org.apache.rocketmq.remoting.protocol.route.BrokerData;
import org.apache.rocketmq.remoting.protocol.route.TopicRouteData;

/** 仅提供查询 RPC。消息 ID 只用作索引条件，不能指定或推导要连接的地址。 */
final class RocketMQClient implements AutoCloseable {
    record Broker(String name, BrokerAddress address) {}

    enum TopicRemainder { NONE, VISIBLE, UNVERIFIED }

    private final List<BrokerAddress> servers;
    private final Map<String, BrokerAddress> mappings;
    private final RocketMQTransport transport;

    RocketMQClient(List<BrokerAddress> servers, Map<String, BrokerAddress> mappings, boolean tls,
                   AclClientRPCHook acl, int timeoutSeconds) {
        this.servers = servers;
        this.mappings = mappings;
        this.transport = new RocketMQTransport(tls, acl, timeoutSeconds);
    }

    Session session() {
        return new Session();
    }

    @Override
    public void close() {
        transport.close();
    }

    final class Session implements AutoCloseable {
        private final RocketMQTransport.Connection connection = transport.new Connection();
        private int preferred;
        private final Map<Broker, Set<String>> brokerSystemTopics = new HashMap<>();
        private Set<String> systemTopics;

        @Override
        public void close() {
            connection.close();
        }

        Set<String> topics(boolean system) {
            if (!system) {
                return nameServer(RequestCode.GET_ALL_TOPIC_LIST_FROM_NAMESERVER, null, TopicList.class).getTopicList();
            }
            if (systemTopics == null) {
                systemTopics = nameServer(RequestCode.GET_SYSTEM_TOPIC_LIST_FROM_NS, null, TopicList.class).getTopicList();
            }
            return systemTopics;
        }

        /**
         * 按名称访问可见主题。部分映射时将已核验的路由交给连接测试复用，其他情况路由为 null。
         * 回调返回 false 时停止，只根据本地候选判断是否还有结果。
         */
        TopicRemainder visitVisibleTopics(RocketMQScope scope, String prefix, BiPredicate<String, TopicRouteData> visitor) {
            var candidates = new TreeSet<String>();
            topics(false).stream().filter(scope::allowsTopic).filter(name -> name.startsWith(prefix)).forEach(candidates::add);
            candidates.removeAll(topics(true));
            if (candidates.isEmpty()) {
                return TopicRemainder.NONE;
            }
            // 自定义轨迹主题可能使用业务前缀，只有 Broker 知道这些系统主题的实际名称。
            var cluster = nameServer(RequestCode.GET_BROKER_CLUSTER_INFO, null, ClusterInfo.class);
            var brokers = cluster.getBrokerAddrTable();
            if (brokers.isEmpty() || !mappings.isEmpty() && Collections.disjoint(mappings.keySet(), brokers.keySet())) {
                throw new ToolUserException("集群没有匹配的 Broker，请检查集群状态和地址映射");
            }
            for (var entry : brokers.entrySet()) {
                var data = entry.getValue();
                // 系统主题查询和路由核验必须使用同一个 Broker 名称，避免按表键放行未核验的节点。
                if (!entry.getKey().equals(data.getBrokerName())) {
                    throw new ToolUserException("集群返回的 Broker 名称不一致，请检查集群状态");
                }
                if (mappings.isEmpty() || mappings.containsKey(entry.getKey())) {
                    candidates.removeAll(systemTopicsOf(target(data)));
                }
            }
            // 部分映射时无法核实其他 Broker 的系统主题。满页后只检查本地迭代器，避免为判断截断继续查路由。
            boolean partialMapping = !mappings.isEmpty() && !mappings.keySet().containsAll(brokers.keySet());
            var names = candidates.iterator();
            while (names.hasNext()) {
                String topic = names.next();
                var route = partialMapping ? route(topic) : null;
                if (partialMapping && !hasMappedRoute(route, brokers.keySet())) {
                    continue;
                }
                if (!visitor.test(topic, route)) {
                    break;
                }
            }
            if (!names.hasNext()) {
                return TopicRemainder.NONE;
            }
            return partialMapping ? TopicRemainder.UNVERIFIED : TopicRemainder.VISIBLE;
        }

        private boolean hasMappedRoute(TopicRouteData route, Set<String> registered) {
            var brokers = route.getBrokerDatas();
            return !brokers.isEmpty() && brokers.stream().allMatch(data -> mappings.containsKey(data.getBrokerName())
                    && registered.contains(data.getBrokerName()) && data.getBrokerAddrs().get(MixAll.MASTER_ID) != null);
        }

        private Set<String> systemTopicsOf(Broker broker) {
            return brokerSystemTopics.computeIfAbsent(broker, b -> {
                var reply = broker(b, RequestCode.GET_SYSTEM_TOPIC_LIST_FROM_BROKER, null, false);
                return RemotingSerializable.decode(reply.getBody(), TopicList.class).getTopicList();
            });
        }

        private TopicRouteData route(String topic) {
            var header = new GetRouteInfoRequestHeader();
            header.setTopic(topic);
            return nameServer(RequestCode.GET_ROUTEINFO_BY_TOPIC, header, TopicRouteData.class);
        }

        List<Broker> brokers(String topic) {
            return brokers(topic, null);
        }

        List<Broker> brokers(String topic, TopicRouteData verifiedRoute) {
            if (topics(true).contains(topic)) {
                throw RocketMQScope.forbiddenTopic();
            }
            var route = verifiedRoute == null ? route(topic) : verifiedRoute;
            if (route.getTopicQueueMappingByBroker() != null && !route.getTopicQueueMappingByBroker().isEmpty()) {
                throw new ToolUserException("暂不支持静态主题的逻辑队列映射");
            }
            if (route.getBrokerDatas().isEmpty()) {
                throw new ToolUserException("该主题没有可用的 Broker");
            }
            var targets = route.getBrokerDatas().stream().map(this::target).sorted(Comparator.comparing(Broker::name)).toList();
            for (var broker : targets) {
                if (systemTopicsOf(broker).contains(topic)) {
                    throw RocketMQScope.forbiddenTopic();
                }
            }
            return targets;
        }

        private Broker target(BrokerData data) {
            String name = data.getBrokerName();
            if (!name.matches("[a-zA-Z0-9._-]{1,255}")) {
                throw new ToolUserException("Broker 名称格式不受支持");
            }
            String master = data.getBrokerAddrs().get(MixAll.MASTER_ID);
            if (master == null) {
                throw new ToolUserException("主题的部分 Broker 没有可用主节点");
            }
            var address = mappings.isEmpty() ? BrokerAddress.parse(master) : mappings.get(name);
            if (address == null) {
                throw new ToolUserException("该主题缺少部分 Broker 地址映射，请联系管理员补齐");
            }
            return new Broker(name, address);
        }

        Set<String> groups(Broker broker, String topic) {
            var header = new QueryTopicConsumeByWhoRequestHeader();
            header.setTopic(topic);
            header.setBrokerName(broker.name());
            var reply = broker(broker, RequestCode.QUERY_TOPIC_CONSUME_BY_WHO, header, false);
            return RemotingSerializable.decode(reply.getBody(), GroupList.class).getGroupList();
        }

        Map<MessageQueue, TopicOffset> queues(Broker broker, String topic) {
            var header = new GetTopicStatsInfoRequestHeader();
            header.setTopic(topic);
            header.setBrokerName(broker.name());
            var reply = broker(broker, RequestCode.GET_TOPIC_STATS_INFO, header, false);
            var offsets = RemotingSerializable.decode(reply.getBody(), TopicStatsTable.class).getOffsetTable();
            // 映射错指到另一台在线 Broker 时，连接测试和业务查询都不能把错配当成成功的空响应。
            if (offsets.keySet().stream().anyMatch(q -> !topic.equals(q.getTopic()) || !broker.name().equals(q.getBrokerName()))) {
                throw new ToolUserException("返回的队列与主题路由不一致，请检查 Broker 地址映射");
            }
            return offsets;
        }

        Long committed(Broker broker, String topic, int queueId, String group) {
            var header = new QueryConsumerOffsetRequestHeader();
            header.setTopic(topic);
            header.setConsumerGroup(group);
            header.setBrokerName(broker.name());
            header.setQueueId(queueId);
            // GET_CONSUME_STATS 会把未提交的位点改写成 0，按队列查询保留这一差别。
            header.setSetZeroIfNotFound(false);
            var reply = broker(broker, RequestCode.QUERY_CONSUMER_OFFSET, header, false);
            return reply.getCode() == ResponseCode.QUERY_NOT_FOUND ? null : Long.valueOf(reply.getExtFields().get("offset"));
        }

        byte[] messages(Broker broker, QueryMessageRequestHeader header, boolean byId) {
            header.setBrokerName(broker.name());
            var reply = broker(broker, RequestCode.QUERY_MESSAGE, header, byId);
            return reply.getCode() == ResponseCode.QUERY_NOT_FOUND ? new byte[0] : reply.getBody();
        }

        private <T> T nameServer(int code, CommandCustomHeader header, Class<T> type) {
            for (int i = 0; i < servers.size(); i++) {
                int index = (preferred + i) % servers.size();
                try {
                    var request = RemotingCommand.createRequestCommand(code, header);
                    var response = connection.exchange(servers.get(index), request, servers.size() - i);
                    check(response, code);
                    preferred = index;
                    return RemotingSerializable.decode(response.getBody(), type);
                } catch (IOException e) {
                    if (i + 1 == servers.size()) {
                        throw failure(e);
                    }
                }
            }
            throw new IllegalStateException("未配置 NameServer");
        }

        private RemotingCommand broker(Broker broker, int code, CommandCustomHeader header, boolean byId) {
            var request = RemotingCommand.createRequestCommand(code, header);
            if (byId) {
                request.addExtField(MixAll.UNIQUE_MSG_QUERY_FLAG, "true");
            }
            try {
                var response = connection.exchange(broker.address(), request, 1);
                check(response, code);
                return response;
            } catch (IOException e) {
                throw failure(e);
            }
        }
    }

    private static void check(RemotingCommand response, int code) {
        switch (response.getCode()) {
            case ResponseCode.SUCCESS -> {}
            case ResponseCode.QUERY_NOT_FOUND -> {
                if (code != RequestCode.QUERY_MESSAGE && code != RequestCode.QUERY_CONSUMER_OFFSET) {
                    throw new ToolUserException("未找到指定的 RocketMQ 资源");
                }
            }
            case ResponseCode.TOPIC_NOT_EXIST -> throw new ToolUserException("主题不存在，请先查询主题列表");
            case ResponseCode.NO_PERMISSION -> throw new ToolUserException("RocketMQ 账号缺少所需的查询权限");
            default -> throw new IllegalStateException("RocketMQ 请求失败，请检查服务版本、网络和账号权限");
        }
    }

    private static IllegalStateException failure(IOException e) {
        return new IllegalStateException(e instanceof SocketTimeoutException ? "RocketMQ 查询超时，请缩小范围或检查连接"
                : "RocketMQ 连接失败，请检查 NameServer、Broker 地址、TLS 和网络");
    }
}
