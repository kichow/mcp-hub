package com.mcphub.redis;

import com.mcphub.core.Connector;
import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import com.mcphub.core.GuardPolicy;
import io.lettuce.core.AbstractRedisClient;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.SslOptions;
import io.lettuce.core.SslVerifyMode;
import io.lettuce.core.api.StatefulConnection;
import io.lettuce.core.cluster.ClusterClientOptions;
import io.lettuce.core.cluster.ClusterTopologyRefreshOptions;
import io.lettuce.core.cluster.RedisClusterClient;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.protocol.CommandHandler;
import io.lettuce.core.protocol.ProtocolVersion;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import io.lettuce.core.resource.NettyCustomizer;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.TrustManagerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Redis 连接器，支持单机和集群。
 */
public class RedisConnector implements Connector {

    private static final Logger LOG = LoggerFactory.getLogger(RedisConnector.class);

    // 配置项：允许访问的 key 前缀
    static final String ALLOWED_KEY_PREFIXES = "allowedKeyPrefixes";

    // PEM 里的一段证书，正文的换行可能被单行输入框换成了空格
    private static final Pattern PEM_CERT =
            Pattern.compile("-----BEGIN CERTIFICATE-----([A-Za-z0-9+/=\\s]*?)-----END CERTIFICATE-----");

    // 所有句柄共用的线程池等资源，为 null 时每个客户端自建并随客户端关闭
    private final ClientResources resources;

    /**
     * 不共享资源的连接器，每个句柄自建线程池，供测试使用。
     */
    public RedisConnector() {
        this(null);
    }

    /**
     * 所有句柄共用一套 ClientResources，由调用方负责关闭。
     *
     * @param resources 共享资源，可为 null
     */
    public RedisConnector(ClientResources resources) {
        this.resources = resources;
    }

    /**
     * 共享的 ClientResources。
     *
     * @return 共享资源，未共享时为 null
     */
    ClientResources resources() {
        return resources;
    }

    @Override
    public String type() {
        return "redis";
    }

    @Override
    public String displayName() {
        return "Redis";
    }

    @Override
    public String toolGroup() {
        return "redis";
    }

    @Override
    public List<FieldSpec> configFields() {
        // 部署模式、节点、账号和 TLS 相关字段属于连接地址，改了要重新填写密码：模式和 TLS 会改变连接方式，
        // CA 证书和主机名校验决定信任哪个服务端
        return List.of(
                new FieldSpec("mode", "部署模式", FieldType.SELECT, false, false, "standalone",
                        List.of("standalone", "cluster"), null, true, false),
                new FieldSpec("nodes", "节点地址", FieldType.LIST, true, false, null, null,
                        "host:port，多个用逗号分隔；单机模式只用第一个，集群填若干个种子节点", true, false),
                new FieldSpec("username", "账号", FieldType.STRING, false, false, null, null,
                        "Redis 6 以上的 ACL 账号，没有可不填", true, false),
                new FieldSpec("password", "密码", FieldType.STRING, false, true, null, null, null, false, false),
                new FieldSpec("database", "库编号", FieldType.INT, false, false, "0", null, "仅单机模式有效",
                        false, false),
                new FieldSpec("tls", "启用 TLS", FieldType.BOOLEAN, false, false, "false", null, null, true, false),
                new FieldSpec("tlsCaCert", "TLS CA 证书", FieldType.STRING, false, false, null, null,
                        "服务端证书由私有 CA 签发时粘贴 PEM 格式的 CA 证书（可多段），留空使用 JVM 默认信任库；不支持关闭证书校验",
                        true, false),
                new FieldSpec("tlsVerifyHostname", "校验主机名", FieldType.BOOLEAN, false, false, "true", null,
                        "证书里的主机名或 IP 必须与节点地址一致；关闭后仍校验证书链", true, false),
                // 不直接返回给工具使用者：list_datasources 返回按人算好的 permission.readKeyPrefixes
                new FieldSpec(ALLOWED_KEY_PREFIXES, "允许访问的 key 前缀", FieldType.LIST, false, false, null, null,
                        "逗号分隔，如 cache:,order:；区分大小写，两端空白会去掉，二进制、空格、逗号写成 \\xNN；不填则不限。"
                        + "设了以后 SCAN 只返回这些前缀下的 key，SLOWLOG GET 拒绝；按人还能在数据权限里再缩小",
                        false, false));
    }

    @Override
    public String prefixTarget() {
        return "key";
    }

    /**
     * 与护栏一致：两个前缀都按 key 参数的规则解码（\xNN 还原成字节）后按字节比较。
     */
    @Override
    public boolean keyPrefixWithin(String prefix, String outer) {
        return KeyScope.startsWith(RedisBytes.decodeKey(prefix), RedisBytes.decodeKey(outer));
    }

    @Override
    public BiPredicate<String, String> keyPrefixMatcher() {
        Map<String, byte[]> bytes = new HashMap<>();
        return (prefix, outer) -> KeyScope.startsWith(bytes.computeIfAbsent(prefix, RedisBytes::decodeKey),
                bytes.computeIfAbsent(outer, RedisBytes::decodeKey));
    }

    /**
     * 「允许访问的 key 前缀」按逗号拆开，去掉两端空白和空项。
     */
    @Override
    public Set<String> allowedKeyPrefixes(Map<String, String> config) {
        String list = config.get(ALLOWED_KEY_PREFIXES);
        Set<String> out = new LinkedHashSet<>();
        if (list != null) {
            Arrays.stream(list.split(",")).map(String::trim).filter(p -> !p.isEmpty()).forEach(out::add);
        }
        return out;
    }

    @Override
    public ConnectorHandle open(DatasourceDef def, GuardPolicy policy) {
        boolean cluster = "cluster".equalsIgnoreCase(def.config().getOrDefault("mode", "standalone"));
        // 升级前保存的「启用 TLS、关闭主机名校验、不填 CA」的数据源照常打开，只告警；保存时才拒绝
        if (hostnameOffWithoutCa(def.config())) {
            LOG.warn("数据源 {} 启用了 TLS 并关闭主机名校验，但没有填写 CA 证书：任何公共 CA 签发的证书都会被接受，请补填 CA 证书",
                    def.code());
        }
        List<RedisURI> uris = uris(def, policy, cluster);
        // 不启用 TLS 时 CA 证书字段不起作用，也不解析
        SslOptions ssl = Boolean.parseBoolean(def.config().get("tls")) ? sslOptions(def.config().get("tlsCaCert"))
                : null;
        // 没有共享资源时自建一套，随句柄关闭
        ClientResources base = resources != null ? resources : DefaultClientResources.create();
        List<ClientResources> owned = new ArrayList<>();
        if (resources == null) {
            owned.add(base);
        }
        // 连接上的读取上限按数据源区分：派生一份只换了 nettyCustomizer 的资源，线程池等组件仍用共享的那套
        ClientResources handleResources = base;
        long hardLimit = hardReadLimit(policy.redisMaxReadBytes());
        if (hardLimit > 0) {
            handleResources = derive(base, new ReadLimitCustomizer(hardLimit));
            // 派生资源的组件都是显式传入的，关闭它不会关闭共享组件，句柄关闭时先关它
            owned.addFirst(handleResources);
        }
        AbstractRedisClient client = null;
        StatefulConnection<byte[], byte[]> conn = null;
        try {
            if (cluster) {
                RedisClusterClient c = RedisClusterClient.create(handleResources, uris);
                client = c;
                // 协议固定 RESP2，回复形态在各 Redis 版本上一致
                // 拓扑定期刷新，遇到重定向、重连失败等情况时也立即刷新，主节点切换后能找到新的主节点
                ClusterClientOptions.Builder o = ClusterClientOptions.builder().protocolVersion(ProtocolVersion.RESP2)
                        .topologyRefreshOptions(ClusterTopologyRefreshOptions.builder()
                                .enablePeriodicRefresh(Duration.ofSeconds(60))
                                .enableAllAdaptiveRefreshTriggers()
                                .build());
                if (ssl != null) {
                    o.sslOptions(ssl);
                }
                c.setOptions(o.build());
                conn = c.connect(ByteArrayCodec.INSTANCE);
            } else {
                RedisClient c = RedisClient.create(handleResources);
                client = c;
                ClientOptions.Builder o = ClientOptions.builder().protocolVersion(ProtocolVersion.RESP2);
                if (ssl != null) {
                    o.sslOptions(ssl);
                }
                c.setOptions(o.build());
                conn = c.connect(ByteArrayCodec.INSTANCE, uris.getFirst());
            }
            return new RedisHandle(client, conn, policy, def.code(), def.config().get("username"), owned,
                    allowedKeyPrefixes(def.config()));
        } catch (RuntimeException e) {
            // 打开失败时不能泄漏连接和线程池
            if (conn != null) {
                conn.close();
            }
            if (client != null) {
                client.shutdown(0, 2, TimeUnit.SECONDS);
            }
            for (ClientResources r : owned) {
                r.shutdown(0, 2, TimeUnit.SECONDS);
            }
            throw e;
        }
    }

    /**
     * 在共享资源上派生一份带自己 nettyCustomizer 的资源。不用 mutate()：它会沿用原资源的「组件归自己所有」标记，
     * 原资源自建的线程池在派生资源看来也归它所有，关闭派生资源就会连带关闭共享线程池；它也不带 EventLoopGroupProvider，
     * 会另建一套 Netty 线程。这里用 builder 显式传入每个组件，Lettuce 把显式传入的组件视为共享，关闭派生资源时不碰它们。
     *
     * @param base       共享资源
     * @param customizer 这份资源的 Netty 定制
     * @return 派生资源
     */
    static ClientResources derive(ClientResources base, NettyCustomizer customizer) {
        return DefaultClientResources.builder()
                .eventLoopGroupProvider(base.eventLoopGroupProvider())
                .eventExecutorGroup(base.eventExecutorGroup())
                .timer(base.timer())
                .eventBus(base.eventBus())
                .commandLatencyRecorder(base.commandLatencyRecorder())
                .commandLatencyPublisherOptions(base.commandLatencyPublisherOptions())
                .reconnectDelay(base::reconnectDelay)
                .addressResolverGroup(base.addressResolverGroup())
                .tracing(base.tracing())
                .socketAddressResolver(base.socketAddressResolver())
                .nettyCustomizer(customizer)
                .build();
    }

    // 启用 TLS、关闭了主机名校验、却没有填 CA 证书
    private static boolean hostnameOffWithoutCa(Map<String, String> config) {
        String ca = config.get("tlsCaCert");
        return Boolean.parseBoolean(trim(config.get("tls")))
                && "false".equalsIgnoreCase(trim(config.get("tlsVerifyHostname"))) && (ca == null || ca.isBlank());
    }

    /**
     * 连接上的读取上限：在读取上限之上留 25% 余量，执行前的估算本来就该先拦下，这里只兜住低估和并发修改。
     *
     * @param readLimit hub.guard.redis-max-read-bytes，不大于 0 表示不限
     * @return 单次回复允许的 bulk 字节数，0 表示不装上限；加余量溢出时取 Long.MAX_VALUE，不会变成负数
     */
    static long hardReadLimit(long readLimit) {
        if (readLimit <= 0) {
            return 0;
        }
        // 饱和加法：平台启动时已限定读取上限不超过 1 GB，这里再防一次直接构造的超大值
        long sum = readLimit + readLimit / 4;
        return sum < readLimit ? Long.MAX_VALUE : sum;
    }

    // 在每个新连接的 Lettuce 命令处理器之前装上读取上限（TLS 时在解密之后）
    private record ReadLimitCustomizer(long limit) implements NettyCustomizer {

        @Override
        public void afterChannelInitialized(Channel channel) {
            ChannelHandlerContext ctx = channel.pipeline().context(CommandHandler.class);
            if (ctx != null) {
                channel.pipeline().addBefore(ctx.name(), "mcphub-read-limit", new ReadLimitHandler(limit));
            } else {
                // Lettuce 内部结构变了才会走到这里，读取上限只剩执行前的估算
                LOG.warn("Redis 连接里没有找到 Lettuce 的 CommandHandler，连接层读取上限未生效");
            }
        }
    }

    // 按配置构造连接地址，账号密码、超时和 TLS 都放在 URI 上
    private static List<RedisURI> uris(DatasourceDef def, GuardPolicy policy, boolean cluster) {
        String nodes = def.config().get("nodes");
        if (nodes == null || nodes.isBlank()) {
            throw new IllegalArgumentException("Redis 数据源缺少 nodes 配置");
        }
        String username = def.config().get("username");
        String password = def.secrets() == null ? null : def.secrets().get("password");
        boolean tls = Boolean.parseBoolean(def.config().get("tls"));
        // 默认校验主机名，只有明确填 false 才只校验证书链；证书校验本身不能关闭
        boolean verifyHost = !"false".equalsIgnoreCase(trim(def.config().get("tlsVerifyHostname")));
        int database = parseDatabase(def.config().get("database"));
        List<RedisURI> out = new ArrayList<>();
        for (String node : nodes.split(",")) {
            String n = node.trim();
            if (n.isEmpty()) {
                continue;
            }
            int sep = n.lastIndexOf(':');
            if (sep <= 0) {
                throw new IllegalArgumentException("Redis 节点地址格式应为 host:port");
            }
            RedisURI.Builder b = RedisURI.Builder.redis(n.substring(0, sep), parsePort(n.substring(sep + 1)))
                    .withTimeout(Duration.ofSeconds(policy.timeoutSeconds()))
                    .withSsl(tls);
            if (tls) {
                b.withVerifyPeer(verifyHost ? SslVerifyMode.FULL : SslVerifyMode.CA);
            }
            // 库编号只对单机有效
            if (!cluster && database > 0) {
                b.withDatabase(database);
            }
            if (username != null && !username.isBlank()) {
                // 填了 ACL 账号就始终以它认证，密码为空时发空串（nopass 账号），不能退回 default 用户
                b.withAuthentication(username, password == null ? "" : password);
            } else if (password != null && !password.isEmpty()) {
                b.withPassword(password);
            }
            out.add(b.build());
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("Redis 数据源缺少 nodes 配置");
        }
        return out;
    }

    /**
     * 启用 TLS 时：关闭主机名校验必须同时填写 CA 证书（否则任何公共 CA 签发的证书都会被接受），CA 证书必须能解析。
     *
     * @param config 非密文配置
     * @throws IllegalArgumentException 配置不合理
     */
    @Override
    public void validateConfig(Map<String, String> config) {
        if (!Boolean.parseBoolean(trim(config.get("tls")))) {
            return;
        }
        if (hostnameOffWithoutCa(config)) {
            throw new IllegalArgumentException("关闭主机名校验时必须填写 TLS CA 证书，否则任何公共 CA 签发的证书都会被接受");
        }
        sslOptions(config.get("tlsCaCert"));
    }

    /**
     * 按填写的 CA 证书构造 TLS 选项，只信任这些 CA；未填写时返回 null，使用 JVM 默认信任库。
     *
     * @param pem PEM 格式的 CA 证书，可多段，换行可以被替换成空格
     * @return TLS 选项，未填写时为 null
     * @throws IllegalArgumentException 不是有效的 PEM 证书
     */
    static SslOptions sslOptions(String pem) {
        if (pem == null || pem.isBlank()) {
            return null;
        }
        try {
            KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
            ks.load(null, null);
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            Matcher m = PEM_CERT.matcher(pem);
            int n = 0;
            while (m.find()) {
                byte[] der = Base64.getMimeDecoder().decode(m.group(1).replaceAll("\\s", ""));
                ks.setCertificateEntry("ca-" + n++, cf.generateCertificate(new ByteArrayInputStream(der)));
            }
            if (n == 0) {
                throw new IllegalArgumentException("TLS CA 证书不是有效的 PEM 格式，应包含 -----BEGIN CERTIFICATE----- 段");
            }
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tmf.init(ks);
            return SslOptions.builder().jdkSslProvider().trustManager(tmf).build();
        } catch (GeneralSecurityException | IOException | IllegalArgumentException e) {
            if (e instanceof IllegalArgumentException iae && iae.getMessage() != null
                    && iae.getMessage().startsWith("TLS CA 证书")) {
                throw iae;
            }
            throw new IllegalArgumentException("TLS CA 证书无法解析，请粘贴 PEM 格式的 CA 证书");
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static int parsePort(String s) {
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Redis 节点端口必须是数字");
        }
    }

    private static int parseDatabase(String s) {
        if (s == null || s.isBlank()) {
            return 0;
        }
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Redis 库编号必须是数字");
        }
    }

    @Override
    public Set<String> guardOverrideKeys() {
        // 行数、预检是 SQL 数据源的护栏；Redis 有超时和值的脱敏（hash 字段名、JSON 属性名）
        return Collections.unmodifiableSequencedSet(new LinkedHashSet<>(List.of("timeoutSeconds", "masking",
                "extraMaskRules")));
    }
}
