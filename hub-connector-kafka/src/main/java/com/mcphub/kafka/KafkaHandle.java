package com.mcphub.kafka;

import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DataPermission;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ResultPage;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import com.mcphub.core.ValueShaper;
import com.mcphub.kafka.KafkaToolProvider.Operation;
import java.time.Duration;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.GroupListing;
import org.apache.kafka.clients.admin.ListConsumerGroupOffsetsSpec;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicListing;
import org.apache.kafka.common.GroupType;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.errors.AuthorizationException;
import org.apache.kafka.common.errors.GroupIdNotFoundException;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;

/** Admin 客户端在数据源内复用。授权范围、超时和消息游标均为单次调用状态。 */
public final class KafkaHandle implements ConnectorHandle {
    private final Map<String, Object> props;
    private final GuardPolicy policy;
    private final Set<String> topics;
    private final Set<String> groups;
    private final boolean messages;
    private Admin admin;
    private boolean closed;

    KafkaHandle(Map<String, Object> props, GuardPolicy policy, Set<String> topics, Set<String> groups, boolean messages) {
        this.props = props;
        this.policy = policy;
        this.topics = topics;
        this.groups = groups;
        this.messages = messages;
    }

    // 授权和入参校验完成后才建连。
    private synchronized Admin admin() {
        if (closed) {
            throw new IllegalStateException("Kafka 连接已关闭");
        }
        if (admin == null) {
            admin = Admin.create(props);
        }
        return admin;
    }

    @Override
    public void ping() {
        try {
            new KafkaDeadline(policy.timeoutSeconds()).await(admin().listTopics().names());
        } catch (KafkaException e) {
            throw failure(e);
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (admin != null) {
            admin.close(Duration.ZERO);
            admin = null;
        }
    }

    ToolResult call(Operation op, Map<String, Object> args, DataPermission permission) {
        var scope = new KafkaScope(topics, permission.readSchemas(), groups);
        var deadline = new KafkaDeadline(policy.timeoutSeconds());
        int limit = ResultPage.requested(args.get("limit"), policy);
        try {
            return switch (op) {
                case LIST_TOPICS, LIST_CONSUMER_GROUPS -> list(op, scope, deadline, args, limit);
                case DESCRIBE_TOPIC -> describe(scope, deadline, required(args, "topic"), limit);
                case CONSUMER_GROUP_LAG -> lag(scope, deadline, args, limit);
                case READ_MESSAGES -> {
                    if (!messages) {
                        throw new GuardRejectedException("KAFKA_MESSAGE_READ", "该数据源未开启消息读取");
                    }
                    String topic = required(args, "topic");
                    scope.checkTopic(topic);
                    var reader = KafkaMessages.parse(topic, args, policy, limit);
                    if (partitions(topic, deadline).stream().noneMatch(p -> p.partition() == reader.partition())) {
                        throw new ToolUserException("分区不存在，请先查询主题详情");
                    }
                    yield reader.read(props, deadline);
                }
            };
        } catch (UnknownTopicOrPartitionException | GroupIdNotFoundException e) {
            throw new ToolUserException("主题、分区或消费组不存在，请先查询列表");
        } catch (TimeoutException e) {
            throw new ToolUserException("Kafka 查询超时，请缩小范围或检查连接");
        } catch (AuthorizationException e) {
            throw new ToolUserException("Kafka 账号缺少所需的读取权限");
        } catch (KafkaException e) {
            throw failure(e);
        }
    }

    private static IllegalStateException failure(KafkaException e) {
        if (e instanceof InterruptException) {
            Thread.currentThread().interrupt();
        }
        // 不透传 broker 地址、认证信息或上游错误文本。
        return new IllegalStateException("Kafka 请求失败，请检查地址、协议、凭据和网络");
    }

    private static String required(Map<String, Object> args, String key) {
        if (!(args.get(key) instanceof String s) || s.isBlank() || s.length() > 255) {
            throw new ToolUserException(key + " 必须为 1 至 255 个字符的非空字符串");
        }
        return s;
    }

    private ToolResult list(Operation op, KafkaScope scope, KafkaDeadline deadline, Map<String, Object> args, int limit) {
        String prefix = args.containsKey("prefix") ? required(args, "prefix") : "";
        var page = new ResultPage(policy, limit, Map.of());
        if (op == Operation.LIST_TOPICS) {
            var names = deadline.await(admin().listTopics().listings()).stream()
                    .filter(t -> !t.isInternal()).map(TopicListing::name)
                    .filter(name -> name.startsWith(prefix) && scope.allowsTopic(name)).sorted();
            for (String name : names.limit((long) page.limit() + 1).toList()) {
                if (!page.add(Map.of("topic", name))) {
                    break;
                }
            }
        } else {
            var visible = deadline.await(admin().listGroups().all()).stream()
                    .filter(g -> g.type().orElse(null) == GroupType.CONSUMER || "consumer".equals(g.protocol())
                            || g.isSimpleConsumerGroup())
                    .filter(g -> g.groupId().startsWith(prefix) && scope.allowsGroup(g.groupId()))
                    .sorted(Comparator.comparing(GroupListing::groupId));
            for (var group : visible.limit((long) page.limit() + 1).toList()) {
                String state = group.groupState().map(Object::toString).orElse("Unknown");
                if (!page.add(Map.of("groupId", group.groupId(), "state", state))) {
                    break;
                }
            }
        }
        return page.finish();
    }

    private List<TopicPartitionInfo> partitions(String topic, KafkaDeadline deadline) {
        var description = deadline.await(admin().describeTopics(List.of(topic)).allTopicNames()).get(topic);
        if (description.isInternal()) {
            throw new GuardRejectedException("KAFKA_TOPIC_SCOPE", "不允许查询内部主题");
        }
        return description.partitions().stream().sorted(Comparator.comparingInt(TopicPartitionInfo::partition)).toList();
    }

    private ToolResult describe(KafkaScope scope, KafkaDeadline deadline, String topic, int limit) {
        scope.checkTopic(topic);
        var info = partitions(topic, deadline);
        var page = new ResultPage(policy, limit, Map.of("topic", topic, "partitionCount", info.size()));
        if (info.size() > page.limit()) {
            page.truncate();
        }
        var selected = info.stream().limit(page.limit()).map(p -> new TopicPartition(topic, p.partition())).toList();
        var first = offsets(selected, OffsetSpec.earliest(), deadline);
        var last = offsets(selected, OffsetSpec.latest(), deadline);
        for (int i = 0; i < selected.size(); i++) {
            var tp = selected.get(i);
            var part = info.get(i);
            var row = new LinkedHashMap<String, Object>();
            row.put("partition", tp.partition());
            row.put("leader", part.leader() == null ? null : part.leader().id());
            row.put("replicas", part.replicas().stream().map(Node::id).toList());
            row.put("isr", part.isr().stream().map(Node::id).toList());
            row.put("startOffset", number(first.get(tp)));
            row.put("endOffset", number(last.get(tp)));
            if (!page.add(row)) {
                break;
            }
        }
        return page.finish();
    }

    private ToolResult lag(KafkaScope scope, KafkaDeadline deadline, Map<String, Object> args, int limit) {
        String group = required(args, "groupId");
        scope.checkGroup(group);
        String topic = args.containsKey("topic") ? required(args, "topic") : null;
        var page = new ResultPage(policy, limit, Map.of("groupId", group));
        var spec = new ListConsumerGroupOffsetsSpec();
        List<TopicPartition> selected = null;
        if (topic != null) {
            scope.checkTopic(topic);
            var info = partitions(topic, deadline);
            if (info.size() > page.limit()) {
                page.truncate();
            }
            selected = info.stream().limit(page.limit()).map(p -> new TopicPartition(topic, p.partition())).toList();
            spec.topicPartitions(selected);
        }
        var committed = deadline.await(admin().listConsumerGroupOffsets(Map.of(group, spec))
                .partitionsToOffsetAndMetadata(group));
        if (selected == null) {
            var visible = committed.keySet().stream().filter(tp -> scope.allowsTopic(tp.topic()))
                    .sorted(Comparator.comparing(TopicPartition::topic).thenComparingInt(TopicPartition::partition))
                    .limit((long) page.limit() + 1).toList();
            if (visible.size() > page.limit()) {
                page.truncate();
            }
            selected = visible.subList(0, Math.min(page.limit(), visible.size()));
        }
        var first = offsets(selected, OffsetSpec.earliest(), deadline);
        var last = offsets(selected, OffsetSpec.latest(), deadline);
        for (var tp : selected) {
            var offset = committed.get(tp);
            long start = first.get(tp);
            long end = last.get(tp);
            var row = new LinkedHashMap<String, Object>();
            row.put("topic", tp.topic());
            row.put("partition", tp.partition());
            row.put("startOffset", number(start));
            row.put("endOffset", number(end));
            row.put("committedOffset", offset == null ? null : number(offset.offset()));
            row.put("lag", offset == null ? null : number(end - offset.offset()));
            if (offset != null && (offset.offset() < start || offset.offset() > end)) {
                page.warn("部分提交位点在当前可用范围之外，积压差值不代表实际可读消息数");
            }
            if (!page.add(row)) {
                break;
            }
        }
        return page.finish();
    }

    private Map<TopicPartition, Long> offsets(List<TopicPartition> partitions, OffsetSpec spec, KafkaDeadline deadline) {
        if (partitions.isEmpty()) {
            return Map.of();
        }
        var query = new HashMap<TopicPartition, OffsetSpec>();
        partitions.forEach(p -> query.put(p, spec));
        var offsets = new HashMap<TopicPartition, Long>();
        deadline.await(admin().listOffsets(query).all()).forEach((p, v) -> offsets.put(p, v.offset()));
        return offsets;
    }

    private Object number(long value) {
        return ValueShaper.shape(value, policy.maxValueChars());
    }
}
