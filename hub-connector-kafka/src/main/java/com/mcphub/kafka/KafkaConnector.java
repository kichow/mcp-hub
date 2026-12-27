package com.mcphub.kafka;

import com.mcphub.core.BrokerAddress;
import com.mcphub.core.Connector;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.PrefixRule;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.common.config.types.Password;
import org.apache.kafka.common.security.plain.PlainLoginModule;
import org.apache.kafka.common.security.scram.ScramLoginModule;

/** 只接受固定类型的连接参数，不透传 Kafka 客户端属性或自定义 JAAS 配置。 */
public final class KafkaConnector implements Connector {
    private static final List<String> PROTOCOLS = List.of("PLAINTEXT", "SSL", "SASL_SSL", "SASL_PLAINTEXT");
    private static final List<String> MECHANISMS = List.of("PLAIN", "SCRAM-SHA-256", "SCRAM-SHA-512");
    private static final Set<String> OVERRIDES = Collections.unmodifiableSequencedSet(new LinkedHashSet<>(
            List.of("defaultRows", "maxRows", "timeoutSeconds", "masking", "extraMaskRules")));

    @Override
    public String type() {
        return "kafka";
    }

    @Override
    public String displayName() {
        return "Kafka";
    }

    @Override
    public String toolGroup() {
        return type();
    }

    @Override
    public String notice() {
        return "只读查询主题、分区和消费积压。消费组名称由数据源的消费组前缀控制。"
                + "默认不读消息，开启后所有获授权者都能读取允许主题的消息，不加入消费组、不提交位点。请按业务隔离账号。";
    }

    @Override
    public List<FieldSpec> configFields() {
        return List.of(
                new FieldSpec("bootstrapServers", "Broker 地址", FieldType.LIST, true, false, null, null,
                        "例如 kafka-1:9092,kafka-2:9092。平台还需能访问集群公布的各 Broker 地址", true, false),
                new FieldSpec("securityProtocol", "安全协议", FieldType.SELECT, false, false, "PLAINTEXT", PROTOCOLS,
                        "生产环境建议 SSL 或 SASL_SSL，使用 JVM 信任库校验证书和主机名。明文协议不加密传输", true, false),
                new FieldSpec("saslMechanism", "SASL 机制", FieldType.SELECT, false, false, "PLAIN", MECHANISMS,
                        "仅 SASL 协议生效，PLAIN 请搭配 SASL_SSL 使用", true, false),
                new FieldSpec("username", "SASL 用户名", FieldType.STRING, false, false, null, null,
                        "使用 SASL 时必填", true, false),
                new FieldSpec("password", "SASL 密码", FieldType.STRING, false, true, null, null,
                        "使用 SASL 时必填", false, false),
                new FieldSpec("allowedTopicPrefixes", "允许的主题前缀", FieldType.LIST, false, false, null, null,
                        "区分大小写，如 pay.,order.。留空允许所有非内部主题，可在数据权限中进一步收窄", false, false),
                new FieldSpec("allowedGroupPrefixes", "允许的消费组前缀", FieldType.LIST, false, false, null, null,
                        "区分大小写，如 pay-worker-。留空允许查看所有可见消费组的名称及状态", false, true),
                new FieldSpec("allowMessageRead", "允许读取消息", FieldType.BOOLEAN, false, false, "false", null,
                        "仅在可以向授权人员披露消息键和正文时开启，脱敏无法识别所有敏感数据", false, true));
    }

    @Override
    public Set<String> guardOverrideKeys() {
        return OVERRIDES;
    }

    @Override
    public String prefixTarget() {
        return "topic";
    }

    @Override
    public Set<String> allowedKeyPrefixes(Map<String, String> config) {
        return prefixes(config.get("allowedTopicPrefixes"), true);
    }

    @Override
    public PrefixRule prefixRule() {
        return KafkaScope.TOPIC_PREFIX;
    }

    private static Set<String> prefixes(String raw, boolean topic) {
        if (raw == null) {
            return Set.of();
        }
        var values = new LinkedHashSet<String>();
        for (String s : raw.split(",", -1)) {
            String prefix = s.strip();
            if (topic ? !KafkaScope.validPrefix(prefix) : !KafkaScope.validGroup(prefix)) {
                throw new IllegalArgumentException(topic ? "请检查主题前缀，不能使用通配符或内部主题" : "请检查消费组前缀，不能为空或含控制字符、通配符");
            }
            values.add(prefix);
        }
        return Set.copyOf(values);
    }

    private static List<String> servers(String raw) {
        return BrokerAddress.parseList(raw).stream().map(BrokerAddress::authority).toList();
    }

    @Override
    public void validateConfig(Map<String, String> config) {
        servers(config.get("bootstrapServers"));
        var protocol = config.getOrDefault("securityProtocol", "PLAINTEXT");
        if (!PROTOCOLS.contains(protocol) || !MECHANISMS.contains(config.getOrDefault("saslMechanism", "PLAIN"))) {
            throw new IllegalArgumentException("不支持的 Kafka 安全协议或 SASL 机制");
        }
        String user = config.get("username");
        if (protocol.startsWith("SASL_")) {
            if (user == null || user.isBlank() || user.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("请填写有效的 SASL 用户名");
            }
        } else if (user != null) {
            throw new IllegalArgumentException("填写用户名时请选择 SASL 协议");
        }
        if (!Set.of("true", "false").contains(config.getOrDefault("allowMessageRead", "false"))) {
            throw new IllegalArgumentException("允许读取消息必须为 true 或 false");
        }
        allowedKeyPrefixes(config);
        prefixes(config.get("allowedGroupPrefixes"), false);
    }

    @Override
    public void validateSecrets(Map<String, String> config, Map<String, String> secrets) {
        String password = secrets.get("password");
        if (config.getOrDefault("securityProtocol", "PLAINTEXT").startsWith("SASL_")) {
            if (password == null || password.isBlank() || password.chars().anyMatch(Character::isISOControl)) {
                throw new IllegalArgumentException("SASL 密码不能为空或含控制字符");
            }
        } else if (password != null) {
            throw new IllegalArgumentException("填写密码时请选择 SASL 协议");
        }
    }

    Map<String, Object> clientConfig(Map<String, String> config, Map<String, String> secrets, GuardPolicy policy) {
        validateConfig(config);
        validateSecrets(config, secrets);
        var props = new HashMap<String, Object>();
        props.put("bootstrap.servers", servers(config.get("bootstrapServers")));
        String protocol = config.getOrDefault("securityProtocol", "PLAINTEXT");
        props.put("security.protocol", protocol);
        props.put("ssl.endpoint.identification.algorithm", "https");
        props.put("enable.metrics.push", false);
        int timeout = Math.toIntExact(Math.min(Integer.MAX_VALUE, policy.timeoutSeconds() * 1000L));
        props.put("request.timeout.ms", timeout);
        props.put("default.api.timeout.ms", timeout);
        if (protocol.startsWith("SASL_")) {
            String mechanism = config.getOrDefault("saslMechanism", "PLAIN");
            Class<?> module = mechanism.equals("PLAIN") ? PlainLoginModule.class : ScramLoginModule.class;
            props.put("sasl.mechanism", mechanism);
            props.put("sasl.jaas.config", new Password(module.getName() + " required username="
                    + quote(config.get("username")) + " password=" + quote(secrets.get("password")) + ";"));
        }
        return Map.copyOf(props);
    }

    private static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    @Override
    public KafkaHandle open(DatasourceDef def, GuardPolicy policy) {
        var cfg = def.config();
        var props = clientConfig(cfg, def.secrets() == null ? Map.of() : def.secrets(), policy);
        return new KafkaHandle(props, policy, allowedKeyPrefixes(cfg), prefixes(cfg.get("allowedGroupPrefixes"), false),
                Boolean.parseBoolean(cfg.get("allowMessageRead")));
    }
}
