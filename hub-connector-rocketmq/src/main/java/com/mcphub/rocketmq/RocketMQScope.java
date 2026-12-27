package com.mcphub.rocketmq;

import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.PrefixRule;
import com.mcphub.core.ToolUserException;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.rocketmq.common.MixAll;
import org.apache.rocketmq.common.topic.TopicValidator;

/** 主题取数据源及个人授权的交集。系统主题、重试队列和死信队列始终不可查。 */
record RocketMQScope(Set<String> topics, Set<String> personal, Set<String> groups) {
    private static final Pattern RESERVED = Pattern.compile("^rmq_sys_|^__|%RETRY%|%DLQ%", Pattern.CASE_INSENSITIVE);
    static final PrefixRule TOPIC_PREFIX = new PrefixRule(
            Pattern.compile("(?!.*_" + MixAll.REPLY_TOPIC_POSTFIX + "$)[a-zA-Z0-9_%|-]{1,127}"),
            RESERVED, TopicValidator.getSystemTopicSet(),
            "RocketMQ 主题前缀限 1 至 127 个英文字母、数字、短横线、下划线、% 和 |，不能使用系统、回复、重试或死信主题");

    static boolean validPrefix(String name) {
        return TOPIC_PREFIX.accepts(name) && !TopicValidator.isSystemTopic(name);
    }

    static boolean validGroup(String name) {
        return name != null && !name.isEmpty() && name.length() <= 120 && !TopicValidator.isTopicOrGroupIllegal(name)
                && !RESERVED.matcher(name).find() && !MixAll.isSysConsumerGroup(name) && !MixAll.isPredefinedGroup(name);
    }

    private static boolean matches(String name, Set<String> prefixes) {
        return prefixes.isEmpty() || prefixes.stream().anyMatch(name::startsWith);
    }

    boolean allowsTopic(String name) {
        return validPrefix(name) && matches(name, topics) && matches(name, personal);
    }

    boolean allowsGroup(String group) {
        return validGroup(group) && matches(group, groups);
    }

    void checkTopic(String name) {
        if (!name.isEmpty() && (name.length() > 127 || TopicValidator.isTopicOrGroupIllegal(name))) {
            throw new ToolUserException("无效的 RocketMQ 主题名");
        }
        if (!allowsTopic(name)) {
            throw forbiddenTopic();
        }
    }

    static GuardRejectedException forbiddenTopic() {
        return new GuardRejectedException("ROCKETMQ_TOPIC_SCOPE", "不允许查询系统主题、重试或死信队列以及授权范围外的主题");
    }

    void checkGroup(String group) {
        if (!allowsGroup(group)) {
            throw new GuardRejectedException("ROCKETMQ_GROUP_SCOPE", "消费组不在允许的范围内");
        }
    }
}
