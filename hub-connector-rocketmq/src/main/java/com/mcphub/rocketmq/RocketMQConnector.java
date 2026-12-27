package com.mcphub.rocketmq;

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
import org.apache.rocketmq.acl.common.AclClientRPCHook;
import org.apache.rocketmq.acl.common.SessionCredentials;

public final class RocketMQConnector implements Connector {
    private static final Set<String> OVERRIDES = Collections.unmodifiableSequencedSet(new LinkedHashSet<>(
            List.of("defaultRows", "maxRows", "timeoutSeconds", "masking", "extraMaskRules")));

    @Override
    public String type() {
        return "rocketmq";
    }

    @Override
    public String displayName() {
        return "RocketMQ";
    }

    @Override
    public String toolGroup() {
        return type();
    }

    @Override
    public String notice() {
        return "只读查询主题、队列、关联消费组及积压。默认不读消息，开启后所有获授权者都可以按 Key 或客户端消息 ID 查询允许主题的消息。"
                + "请使用只读账号，不要授予发送消息或修改消费进度的权限。";
    }

    @Override
    public List<FieldSpec> configFields() {
        return List.of(
                new FieldSpec("namesrvAddr", "NameServer 地址", FieldType.LIST, true, false, null, null,
                        "例如 ns1:9876,ns2:9876。也支持分号分隔，需能访问 NameServer 和 Broker 的 Remoting 端口", true, false),
                new FieldSpec("brokerAddresses", "Broker 地址映射", FieldType.LIST, false, false, null, null,
                        "默认使用集群公布的主节点地址。跨网段可填 broker-a=mq1:10911,broker-b=mq2:10911，填写后仅连接列出的 Broker", true, false),
                new FieldSpec("useTls", "启用 TLS", FieldType.BOOLEAN, false, false, "false", null,
                        "同时校验 NameServer 和 Broker 的证书与主机名，使用 JVM 信任库。关闭时明文传输", true, false),
                new FieldSpec("accessKey", "AccessKey", FieldType.STRING, false, false, null, null,
                        "使用 ACL 签名时与 SecretKey 一起填写", true, false),
                new FieldSpec("secretKey", "SecretKey", FieldType.STRING, false, true, null, null,
                        "使用 ACL 签名时必填", false, false),
                new FieldSpec("allowedTopicPrefixes", "允许的主题前缀", FieldType.LIST, false, false, null, null,
                        "区分大小写，如 pay_,order_。留空允许所有业务主题，可在数据权限中进一步收窄", false, false),
                new FieldSpec("allowedGroupPrefixes", "允许的消费组前缀", FieldType.LIST, false, false, null, null,
                        "区分大小写，如 worker-。留空允许查询授权主题关联的所有业务消费组", false, true),
                new FieldSpec("allowMessageRead", "允许读取消息", FieldType.BOOLEAN, false, false, "false", null,
                        "仅在可以披露消息内容时开启。查询时间跨度最长 24 小时，脱敏无法识别所有敏感数据", false, true));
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
        return RocketMQScope.TOPIC_PREFIX;
    }

    private static Set<String> prefixes(String raw, boolean topic) {
        if (raw == null) {
            return Set.of();
        }
        var values = new LinkedHashSet<String>();
        for (String entry : raw.split(",", -1)) {
            String prefix = entry.strip();
            if (topic ? !RocketMQScope.validPrefix(prefix) : !RocketMQScope.validGroup(prefix)) {
                throw new IllegalArgumentException(topic ? "请检查 RocketMQ 主题前缀" : "请检查 RocketMQ 消费组前缀");
            }
            values.add(prefix);
        }
        return Set.copyOf(values);
    }

    private static Map<String, BrokerAddress> mappings(String raw) {
        if (raw == null) {
            return Map.of();
        }
        var result = new HashMap<String, BrokerAddress>();
        for (String entry : raw.split(",", -1)) {
            var parts = entry.split("=", 2);
            if (parts.length != 2 || !parts[0].strip().matches("[a-zA-Z0-9._-]{1,255}")
                    || result.putIfAbsent(parts[0].strip(), BrokerAddress.parse(parts[1])) != null) {
                throw new IllegalArgumentException("Broker 映射格式为 name=host:port，名称不能重复");
            }
        }
        return Map.copyOf(result);
    }

    @Override
    public void validateConfig(Map<String, String> config) {
        nameServers(config);
        mappings(config.get("brokerAddresses"));
        for (String key : List.of("allowMessageRead", "useTls")) {
            if (!Set.of("true", "false").contains(config.getOrDefault(key, "false"))) {
                throw new IllegalArgumentException(key + " 必须为 true 或 false");
            }
        }
        if (config.containsKey("accessKey") && invalidCredential(config.get("accessKey"))) {
            throw new IllegalArgumentException("AccessKey 不能为空或包含控制字符");
        }
        allowedKeyPrefixes(config);
        prefixes(config.get("allowedGroupPrefixes"), false);
    }

    private static List<BrokerAddress> nameServers(Map<String, String> config) {
        return BrokerAddress.parseList(config.getOrDefault("namesrvAddr", "").replace(';', ','));
    }

    private static boolean invalidCredential(String value) {
        return value.isBlank() || value.chars().anyMatch(Character::isISOControl);
    }

    @Override
    public void validateSecrets(Map<String, String> config, Map<String, String> secrets) {
        String secret = secrets.get("secretKey");
        if (config.containsKey("accessKey") != (secret != null) || secret != null && invalidCredential(secret)) {
            throw new IllegalArgumentException("请同时填写有效的 AccessKey 和 SecretKey，或同时留空");
        }
    }

    @Override
    public RocketMQHandle open(DatasourceDef def, GuardPolicy policy) {
        var cfg = def.config();
        Map<String, String> secrets = def.secrets() == null ? Map.of() : def.secrets();
        validateConfig(cfg);
        validateSecrets(cfg, secrets);
        var acl = cfg.containsKey("accessKey")
                ? new AclClientRPCHook(new SessionCredentials(cfg.get("accessKey"), secrets.get("secretKey"))) : null;
        var client = new RocketMQClient(nameServers(cfg), mappings(cfg.get("brokerAddresses")),
                Boolean.parseBoolean(cfg.get("useTls")), acl, policy.timeoutSeconds());
        return new RocketMQHandle(client, policy, allowedKeyPrefixes(cfg), prefixes(cfg.get("allowedGroupPrefixes"), false),
                Boolean.parseBoolean(cfg.get("allowMessageRead")));
    }
}
