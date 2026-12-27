package com.mcphub.rocketmq;

import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DataPermission;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ResultPage;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import com.mcphub.core.ValueShaper;
import com.mcphub.rocketmq.RocketMQClient.Broker;
import com.mcphub.rocketmq.RocketMQClient.Session;
import com.mcphub.rocketmq.RocketMQClient.TopicRemainder;
import com.mcphub.rocketmq.RocketMQToolProvider.Operation;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.apache.rocketmq.common.message.MessageQueue;

public final class RocketMQHandle implements ConnectorHandle {
    // 合法主题名至少含一个 ASCII 字符。预算连最小的一行也放不下时，无需再请求路由。
    private static final int MIN_TOPIC_BYTES = ResultPage.jsonBytes(Map.of("topic", "a"));
    private final RocketMQClient client;
    private final GuardPolicy policy;
    private final Set<String> topics;
    private final Set<String> groups;
    private final boolean messages;

    RocketMQHandle(RocketMQClient client, GuardPolicy policy, Set<String> topics, Set<String> groups, boolean messages) {
        this.client = client;
        this.policy = policy;
        this.topics = topics;
        this.groups = groups;
        this.messages = messages;
    }

    @Override
    public void ping() {
        try (var session = client.session()) {
            // NameServer 可用不代表 Broker 可达。仅在当前数据源允许的范围内选取一个主题验证路由与凭据。
            var scope = new RocketMQScope(topics, Set.of(), groups);
            session.visitVisibleTopics(scope, "", (topic, route) -> {
                for (var broker : session.brokers(topic, route)) {
                    session.queues(broker, topic);
                }
                return false;
            });
        } catch (RuntimeException e) {
            throw new IllegalStateException("RocketMQ 连接测试失败，请检查 NameServer、Broker 地址映射、TLS、凭据和主题查询权限");
        }
    }

    @Override
    public void close() {
        client.close();
    }

    ToolResult call(Operation op, Map<String, Object> args, DataPermission permission) {
        var scope = new RocketMQScope(topics, permission.readSchemas(), groups);
        int limit = ResultPage.requested(args.get("limit"), policy);
        String prefix = args.containsKey("prefix") ? required(args, "prefix") : "";
        try (var session = client.session()) {
            if (op == Operation.LIST_TOPICS) {
                var page = new ResultPage(policy, limit, Map.of());
                var remaining = session.visitVisibleTopics(scope, prefix,
                        (topic, _) -> page.add(Map.of("topic", topic)) && page.nextItemByteLimit() >= MIN_TOPIC_BYTES);
                if (remaining != TopicRemainder.NONE) {
                    page.truncate();
                }
                if (remaining == TopicRemainder.UNVERIFIED) {
                    page.warn("剩余候选主题的路由尚未核验，可能还有可见主题");
                }
                return page.finish();
            }
            String topic = required(args, "topic");
            scope.checkTopic(topic);
            String group = null;
            if (op == Operation.CONSUMER_GROUP_LAG) {
                group = required(args, "groupId");
                scope.checkGroup(group);
            }
            var page = new ResultPage(policy, limit, group == null ? Map.of("topic", topic) : Map.of("topic", topic, "groupId", group));
            if (op == Operation.QUERY_MESSAGES) {
                if (!messages) {
                    throw new GuardRejectedException("ROCKETMQ_MESSAGE_READ", "该数据源未开启消息读取");
                }
                var query = RocketMQMessages.parse(topic, args, policy, page);
                for (var broker : session.brokers(topic)) {
                    if (page.full()) {
                        page.truncate();
                        break;
                    }
                    query.query(session, broker);
                }
                return page.finish();
            }
            var brokers = session.brokers(topic);
            if (op == Operation.LIST_CONSUMER_GROUPS) {
                var names = new TreeSet<String>();
                for (var broker : brokers) {
                    session.groups(broker, topic).stream().filter(scope::allowsGroup)
                            .filter(name -> name.startsWith(prefix)).forEach(names::add);
                }
                for (String name : names) {
                    if (!page.add(Map.of("groupId", name))) {
                        break;
                    }
                }
            } else {
                queues(session, brokers, page, topic, group);
            }
            return page.finish();
        } catch (GuardRejectedException | ToolUserException e) {
            throw e;
        } catch (RuntimeException e) {
            // 上游异常可能包含地址、签名、消息键或原始响应。
            throw new IllegalStateException("RocketMQ 查询失败，请检查连接、服务版本及查询范围");
        }
    }

    private void queues(Session session, List<Broker> brokers, ResultPage page, String topic, String group) {
        if (group != null && brokers.stream().noneMatch(broker -> session.groups(broker, topic).contains(group))) {
            throw new ToolUserException("没有找到该主题关联的消费组，请先查询消费组列表");
        }
        for (var broker : brokers) {
            if (page.full()) {
                page.truncate();
                return;
            }
            var offsets = session.queues(broker, topic);
            var queues = offsets.keySet().stream()
                    .sorted(Comparator.comparingInt(MessageQueue::getQueueId)).toList();
            for (var queue : queues) {
                if (page.full()) {
                    page.truncate();
                    return;
                }
                var offset = offsets.get(queue);
                long min = offset.getMinOffset();
                long max = offset.getMaxOffset();
                var row = new LinkedHashMap<String, Object>();
                row.put("brokerName", broker.name());
                row.put("queueId", queue.getQueueId());
                row.put("minOffset", number(min));
                row.put("maxOffset", number(max));
                row.put("lastUpdateTimestamp", offset.getLastUpdateTimestamp() > 0 ? offset.getLastUpdateTimestamp() : null);
                if (group != null) {
                    Long committed = session.committed(broker, topic, queue.getQueueId(), group);
                    row.put("committedOffset", committed == null ? null : number(committed));
                    row.put("lag", committed == null ? null : number(max - committed));
                    if (committed != null && (committed < min || committed > max)) {
                        page.warn("部分提交位点在当前可用范围之外，积压差值不代表实际可读消息数");
                    }
                }
                if (!page.add(row)) {
                    return;
                }
            }
        }
    }

    private Object number(long value) {
        return ValueShaper.shape(value, policy.maxValueChars());
    }

    private static String required(Map<String, Object> args, String key) {
        if (!(args.get(key) instanceof String s) || s.isBlank() || s.length() > 255) {
            throw new ToolUserException(key + " 必须为 1 至 255 个字符的非空字符串");
        }
        return s;
    }
}
