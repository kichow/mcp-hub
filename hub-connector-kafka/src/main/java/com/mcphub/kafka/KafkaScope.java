package com.mcphub.kafka;

import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.PrefixRule;
import com.mcphub.core.ToolUserException;
import java.util.Set;
import java.util.regex.Pattern;

/** 数据源和调用人的主题范围必须同时满足。消费组名称另按数据源的消费组前缀限制。 */
record KafkaScope(Set<String> topics, Set<String> personal, Set<String> groups) {
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9._-]{1,249}");
    static final PrefixRule TOPIC_PREFIX = new PrefixRule(NAME, Pattern.compile("^__", Pattern.CASE_INSENSITIVE),
            Set.of(), "主题前缀仅限 1 至 249 个英文字母、数字、点、短横线和下划线，不能以 __ 开头");

    static boolean validPrefix(String name) {
        return TOPIC_PREFIX.accepts(name);
    }

    static boolean validGroup(String name) {
        return !name.isBlank() && name.length() <= 255 && !name.contains("*") && !name.contains("?")
                && name.chars().noneMatch(Character::isISOControl);
    }

    private static boolean matches(String name, Set<String> prefixes) {
        return prefixes.isEmpty() || prefixes.stream().anyMatch(name::startsWith);
    }

    boolean allowsTopic(String topic) {
        return validPrefix(topic) && matches(topic, topics) && matches(topic, personal);
    }

    boolean allowsGroup(String groupId) {
        return validGroup(groupId) && matches(groupId, groups);
    }

    void checkTopic(String topic) {
        if (!NAME.matcher(topic).matches() || ".".equals(topic) || "..".equals(topic)) {
            throw new ToolUserException("无效的 Kafka 主题名");
        }
        if (!allowsTopic(topic)) {
            throw new GuardRejectedException("KAFKA_TOPIC_SCOPE", "不允许查询内部主题或超出授权范围的主题");
        }
    }

    void checkGroup(String group) {
        if (!allowsGroup(group)) {
            throw new GuardRejectedException("KAFKA_GROUP_SCOPE", "消费组不在允许的范围内");
        }
    }
}
