package com.mcphub.redis;

import com.mcphub.core.ConnectorHandle;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import com.mcphub.core.ToolUserException;
import com.mcphub.core.ValueShaper;
import io.lettuce.core.AbstractRedisClient;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.api.StatefulConnection;
import io.lettuce.core.cluster.RedisClusterClient;
import io.lettuce.core.cluster.SlotHash;
import io.lettuce.core.cluster.api.StatefulRedisClusterConnection;
import io.lettuce.core.cluster.models.partitions.RedisClusterNode;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.output.CommandOutput;
import io.lettuce.core.output.IntegerOutput;
import io.lettuce.core.output.NestedMultiOutput;
import io.lettuce.core.output.StatusOutput;
import io.lettuce.core.output.ValueOutput;
import io.lettuce.core.protocol.AsyncCommand;
import io.lettuce.core.protocol.Command;
import io.lettuce.core.protocol.CommandArgs;
import io.lettuce.core.protocol.ProtocolKeyword;
import io.lettuce.core.resource.ClientResources;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Redis 连接句柄：所有命令先过 {@link RedisGuard}，再用 Lettuce 的底层 dispatch 发出，单机和集群共用。
 */
public final class RedisHandle implements ConnectorHandle {

    private static final Logger LOG = LoggerFactory.getLogger(RedisHandle.class);

    // 无权限时返回给客户端的固定文案，原始消息带 ACL 账号名
    static final String NO_PERM = "没有权限执行该命令或访问该 key，请联系管理员调整 Redis 账号权限";
    // 其他消息里出现账号名时的固定文案
    static final String HIDDEN = "Redis 服务端返回的错误信息含账号信息，已隐藏，请联系管理员查看服务端日志";

    // 返回过大被截断时追加的提示项
    static final String TRUNCATED = "…(结果过大，已截断)";

    // 判断值是不是 JSON 时读开头多少字节
    private static final int JSON_SNIFF_BYTES = 1024;

    // 护栏规则：key 不在能查的前缀里
    static final String KEY_DENIED = "KEY_DENIED";

    // 两次主动刷新集群拓扑的最小间隔
    private static final long REFRESH_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(2);

    private final AbstractRedisClient client;
    // 句柄自己的 ClientResources
    private final List<ClientResources> owned;
    private final StatefulConnection<byte[], byte[]> conn;
    private final GuardPolicy policy;
    private final RedisGuard guard = new RedisGuard();
    // 仅集群模式有值
    private final ClusterScanner clusterScanner;
    private final AtomicBoolean closed = new AtomicBoolean();
    // 读入量估算用的探测
    private final Probe probe = new Probe();
    // MEMORY USAGE 不可用（无权限或被禁用）时记下，之后不再尝试
    private volatile boolean memoryUsageUnavailable;
    // 上次请求刷新集群拓扑的时刻（System.nanoTime）
    private final AtomicLong lastRefresh = new AtomicLong(System.nanoTime() - REFRESH_INTERVAL_NANOS);
    // 当前线程这次工具调用的截止时刻（System.nanoTime），调用内的所有命令共用
    private final ThreadLocal<Long> deadline = new ThreadLocal<>();
    // 数据源编码，只用于日志
    private final String code;
    // 配置的账号，错误信息里出现时要隐藏
    private final String username;
    // 数据源允许访问的 key 前缀，为空表示不限
    private final List<String> allowedKeyPrefixes;
    // 值的脱敏，按护栏策略的脱敏开关和规则
    private final RedisMasking masking;

    /**
     * 创建句柄，接管客户端和连接的关闭。
     *
     * @param client 客户端
     * @param conn   单机连接或集群连接
     * @param policy 护栏策略
     * @param code   数据源编码
     * @param username 配置的账号，可为 null
     * @param owned    句柄自己的 ClientResources，关闭客户端后依次关闭（共享的线程池不在其中）
     * @param allowedKeyPrefixes 数据源允许访问的 key 前缀，为空表示不限
     */
    RedisHandle(AbstractRedisClient client, StatefulConnection<byte[], byte[]> conn, GuardPolicy policy,
                String code, String username, List<ClientResources> owned, Collection<String> allowedKeyPrefixes) {
        this.allowedKeyPrefixes = List.copyOf(allowedKeyPrefixes);
        this.masking = new RedisMasking(policy);
        this.client = client;
        this.owned = List.copyOf(owned);
        this.code = code;
        this.username = username;
        this.conn = conn;
        this.policy = policy;
        // 集群连接才需要跨节点扫描
        this.clusterScanner = conn instanceof StatefulRedisClusterConnection<byte[], byte[]> cluster
                ? new ClusterScanner(new ClusterNodes(cluster)) : null;
    }

    @Override
    public void ping() {
        // 探活的错误保持原样抛出，不当作用户错误
        within(() -> run(conn, "PING", ReplyShape.STATUS, List.of(), -1, false));
    }

    /**
     * 执行一条只读命令，调用方不另外限定 key 前缀（数据源的前缀照样生效）。
     *
     * @param command 命令名
     * @param args    命令参数，带子命令的命令把子命令放在第一位
     * @return 整理后的结果：字符串、整数、列表或 null
     */
    public Object execute(String command, List<String> args) {
        return execute(command, args, Set.of());
    }

    /**
     * 执行一条只读命令。
     *
     * @param command        命令名
     * @param args           命令参数，带子命令的命令把子命令放在第一位
     * @param readKeyPrefixes 调用方可查的 key 前缀，为空表示数据源允许的全部 key
     * @return 整理后的结果：字符串、整数、列表或 null
     */
    public Object execute(String command, List<String> args, Collection<String> readKeyPrefixes) {
        KeyScope scope = KeyScope.of(allowedKeyPrefixes, readKeyPrefixes);
        // 大小检查、读入量探测和命令本身共用一个总截止时间
        return within(() -> doExecute(command, args, scope));
    }

    private Object doExecute(String command, List<String> args, KeyScope scope) {
        List<String> in = args == null ? List.of() : args;
        CommandSpec spec = guard.resolve(command, in);
        // HVALS 的回复里没有字段名，开着脱敏时改按 HGETALL 取（大小检查和读入估算相同），按字段名脱敏后只返回值
        boolean valuesOnly = masking.enabled() && spec.name().equals("HVALS");
        if (valuesOnly) {
            spec = guard.resolve("HGETALL", in);
        }
        rejectSingleNodeInCluster(spec, clusterScanner != null);
        // key 范围在任何探测（元素个数、内存估算）之前检查，范围外的 key 连大小也探不到
        checkKeyScope(spec, in, scope);
        List<String> checked = guard.enforce(spec, in, this::sizeOf, policy);
        checkKeyScope(spec, checked, scope);
        // 预计读入过大的命令在发出前拒绝
        guard.checkReadBytes(spec, checked, probe, policy);
        // JSON 值的中间一段无法按属性名脱敏
        if (masking.enabled() && spec.name().equals("GETRANGE")) {
            rejectJsonSlice(checked);
        }
        // GET 只用 GETRANGE 读开头一段，不把整个大值读进内存
        if (spec.readSize() == ReadSize.BOUNDED && checked.size() == 1) {
            return boundedGet(checked.getFirst());
        }
        Object reply;
        if (clusterScanner != null && spec.name().equals("SCAN")) {
            // 集群的 SCAN 要逐个主节点扫描
            reply = clusterScan(checked);
        } else if (clusterScanner != null && (spec.name().equals("MGET") || spec.name().equals("EXISTS"))) {
            // 集群的多 key 命令按槽位拆开发送，再按原顺序合并
            reply = bySlot(spec, encode(spec, checked));
        } else {
            // 发给 Redis 的永远是白名单里的大写命令名，而不是调用方传入的原文
            String head = spec.name().split(" ")[0];
            List<Integer> keys = spec.keyIndexes(checked.size());
            // 集群按第一个 key 路由
            reply = run(conn, head, spec.shape(), encode(spec, checked), keys.isEmpty() ? -1 : keys.getFirst(), true);
        }
        // SCAN 只返回范围内的 key
        if (spec.name().equals("SCAN") && scope.restricted()) {
            reply = scanInScope(reply, scope);
        }
        reply = masking.apply(spec, checked, reply);
        if (valuesOnly) {
            reply = valuesOf(reply);
        }
        return shape(reply, spec);
    }

    // HGETALL 回复（字段、值交替）里的值
    private static Object valuesOf(Object reply) {
        if (!(reply instanceof List<?> list)) {
            return reply;
        }
        List<Object> out = new ArrayList<>(list.size() / 2);
        for (int i = 1; i < list.size(); i += 2) {
            out.add(list.get(i));
        }
        return out;
    }

    /**
     * 开着脱敏时，JSON 格式的值只能从开头读：GETRANGE 的起点不是 0 时先看值的第一个字节，是 { 或 [ 就拒绝。
     * 从开头读的一段照常按属性名脱敏，截断处不完整的一项丢掉。
     *
     * @param args GETRANGE 的参数：key、起点、终点
     */
    private void rejectJsonSlice(List<String> args) {
        // 参数不全时交给 Redis 报错
        if (args.size() < 3 || args.get(1).strip().equals("0")) {
            return;
        }
        // 开头可能有一段空白，多取一些字节判断
        Object head = run(conn, "GETRANGE", ReplyShape.BULK,
                List.of(RedisBytes.decodeKey(args.getFirst()), utf8("0"), utf8(String.valueOf(JSON_SNIFF_BYTES - 1))), 0,
                true);
        String text = head instanceof byte[] b ? RedisBytes.text(b, true) : null;
        if (text != null && RedisMasking.looksLikeJson(text)) {
            throw new GuardRejectedException("COMMAND_DENIED", "脱敏开启时，JSON 格式的值只能从开头读（GETRANGE 的起点为 0），"
                    + "中间一段无法按属性名脱敏；请用 GET 或 GETRANGE key 0 终点");
        }
    }

    /**
     * 有 key 范围时：每个 key 参数都要在范围内；慢日志里有其他客户端执行过的完整命令（含范围外的 key 和值），拒绝。
     *
     * @param spec  命令描述
     * @param args  参数
     * @param scope key 范围
     */
    private static void checkKeyScope(CommandSpec spec, List<String> args, KeyScope scope) {
        if (!scope.restricted()) {
            return;
        }
        if (spec.name().equals("SLOWLOG GET")) {
            throw new GuardRejectedException(KEY_DENIED, "你能查的 key 有限制，不能查看慢日志：里面有其他 key 的命令和值");
        }
        for (int i : spec.keyIndexes(args.size())) {
            if (!scope.allows(RedisBytes.decodeKey(args.get(i)))) {
                throw new GuardRejectedException(KEY_DENIED, "key " + args.get(i) + " 不在你能查的 key 前缀里；"
                        + "能查哪些前缀见 list_datasources 返回的 permission.readKeyPrefixes");
            }
        }
    }

    // SCAN 回复 [游标, [key...]]：单机模式的 key 是原始字节，集群模式已转义成文本，都按原始字节判断
    private static Object scanInScope(Object reply, KeyScope scope) {
        if (!(reply instanceof List<?> page) || page.size() != 2 || !(page.get(1) instanceof List<?> keys)) {
            return reply;
        }
        List<Object> kept = new ArrayList<>(keys.size());
        for (Object k : keys) {
            byte[] raw = k instanceof byte[] b ? b : RedisBytes.decodeKey(String.valueOf(k));
            if (scope.allows(raw)) {
                kept.add(k);
            }
        }
        return List.of(page.get(0), kept);
    }

    /**
     * 查看一个 key 的类型、过期时间、内存、大小和内容预览，调用方不另外限定 key 前缀。
     *
     * @param key key 名
     * @return key 概况
     */
    public KeyInfo keyInfo(String key) {
        return keyInfo(key, Set.of());
    }

    /**
     * 查看一个 key 的类型、过期时间、内存、大小和内容预览。
     *
     * @param key             key 名
     * @param readKeyPrefixes 调用方可查的 key 前缀，为空表示数据源允许的全部 key
     * @return key 概况
     */
    public KeyInfo keyInfo(String key, Collection<String> readKeyPrefixes) {
        KeyScope scope = KeyScope.of(allowedKeyPrefixes, readKeyPrefixes);
        // 内部的多条命令共用一个总截止时间
        return within(() -> doKeyInfo(key, scope));
    }

    // 内部的每条命令都按同一个范围检查
    private KeyInfo doKeyInfo(String key, KeyScope scope) {
        java.util.function.BiFunction<String, List<String>, Object> execute = (c, a) -> doExecute(c, a, scope);
        String type = (String) execute.apply("TYPE", List.of(key));
        // 不存在的 key 类型是 none
        if (type == null || type.equals("none")) {
            return new KeyInfo(key, false, null, null, null, null, null);
        }
        Long ttl = asLong(execute.apply("PTTL", List.of(key)));
        Long memory = asLong(execute.apply("MEMORY", List.of("USAGE", key)));
        Long size = null;
        Object preview = null;
        try {
            switch (type) {
                case "string" -> {
                    size = asLong(execute.apply("STRLEN", List.of(key)));
                    preview = stringPreview(key, size);
                }
                case "hash" -> {
                    size = asLong(execute.apply("HLEN", List.of(key)));
                    preview = scanItems(execute.apply("HSCAN", List.of(key, "0", "COUNT", "20")));
                }
                case "list" -> {
                    size = asLong(execute.apply("LLEN", List.of(key)));
                    preview = execute.apply("LRANGE", List.of(key, "0", "19"));
                }
                case "set" -> {
                    size = asLong(execute.apply("SCARD", List.of(key)));
                    preview = scanItems(execute.apply("SSCAN", List.of(key, "0", "COUNT", "20")));
                }
                case "zset" -> {
                    size = asLong(execute.apply("ZCARD", List.of(key)));
                    preview = execute.apply("ZRANGE", List.of(key, "0", "19", "WITHSCORES"));
                }
                case "stream" -> {
                    size = asLong(execute.apply("XLEN", List.of(key)));
                    preview = execute.apply("XRANGE", List.of(key, "-", "+", "COUNT", "5"));
                }
                // 模块类型等不取大小和预览
                default -> {
                }
            }
        } catch (GuardRejectedException | ReadLimitExceededException e) {
            // 大 key 的预览会读入过多数据（执行前估算拒绝，或连接层中止）：概况照常返回，预览换成原因说明
            preview = "预览已跳过：" + e.getMessage();
        }
        return new KeyInfo(key, true, type, ttl, memory, size, preview);
    }

    /**
     * 客户端使用的 ClientResources，测试用来确认句柄共享资源。
     *
     * @return 客户端的资源
     */
    ClientResources resources() {
        return client.getResources();
    }

    @Override
    public void close() {
        // 可重复调用，只关一次
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            conn.close();
        } finally {
            client.shutdown(0, 2, TimeUnit.SECONDS);
            for (ClientResources r : owned) {
                r.shutdown(0, 2, TimeUnit.SECONDS);
            }
        }
    }

    /**
     * 集群模式下拒绝没有 key 的统计类命令：它们只会发到一个节点，返回的数字不代表整个集群。
     *
     * @param spec    命令描述，是否只发到单个节点由描述表给出
     * @param cluster 是否为集群模式
     * @throws ToolUserException 集群模式下执行 DBSIZE、INFO、SLOWLOG GET、SLOWLOG LEN 等命令时
     */
    static void rejectSingleNodeInCluster(CommandSpec spec, boolean cluster) {
        if (cluster && spec.singleNode()) {
            throw new ToolUserException("集群模式下 " + spec.name() + " 只会返回单个节点的结果，暂不支持；请改用 SCAN 等命令");
        }
    }

    /**
     * 字符串的内容预览：只用 GETRANGE 取开头一段，不把整个大值读进内存。
     *
     * @param key  key 名
     * @param size STRLEN 得到的字节数，可为 null
     * @return 截断后的预览
     */
    private Object stringPreview(String key, Long size) {
        Object head = run(conn, "GETRANGE", ReplyShape.BULK,
                List.of(RedisBytes.decodeKey(key), utf8("0"), utf8(String.valueOf(headEnd()))), 0, true);
        return head instanceof byte[] b ? previewString(b, size) : null;
    }

    // UTF-8 一个字符最多 4 字节，读到这个下标一定够截出 maxValueChars 个字符
    private long headEnd() {
        return (long) policy.maxValueChars() * 4;
    }

    /**
     * GET 的受限读取：只用 GETRANGE 取开头一段，值更长时再用 STRLEN 取总长度。
     *
     * @param key 调用方传入的 key
     * @return 与 GET 一致的结果：不存在为 null，否则是整理后的文本或二进制说明
     */
    private Object boundedGet(String key) {
        byte[] k = RedisBytes.decodeKey(key);
        long end = headEnd();
        Object head = run(conn, "GETRANGE", ReplyShape.BULK, List.of(k, utf8("0"), utf8(String.valueOf(end))), 0, true);
        byte[] b = head instanceof byte[] x ? x : new byte[0];
        if (b.length == 0) {
            // GETRANGE 对空串和不存在的 key 都返回空串，用 EXISTS 区分
            Object exists = run(conn, "EXISTS", ReplyShape.INTEGER, List.of(k), 0, true);
            return Long.valueOf(1).equals(exists) ? "" : null;
        }
        // 取满了才可能还有后续内容
        Long size = b.length > end ? asLong(run(conn, "STRLEN", ReplyShape.INTEGER, List.of(k), 0, true))
                : Long.valueOf(b.length);
        return previewString(b, size);
    }

    /**
     * 字符串开头一段的整理：不是合法 UTF-8 时只说明总长度，超长时截断并说明总字节数。
     *
     * @param b    读到的开头一段
     * @param size 值的总字节数，可为 null
     * @return 整理后的值
     */
    private Object previewString(byte[] b, Long size) {
        int max = policy.maxValueChars();
        boolean partial = size != null && size > b.length;
        String s = RedisBytes.text(b, partial);
        // 不是合法 UTF-8 时只说明长度，长度用 STRLEN 的总字节数
        if (s == null) {
            return "<二进制 " + (size != null ? size : b.length) + " 字节>";
        }
        // JSON 格式的值按属性名脱敏；只读了开头一段时，截断处不完整的一项丢掉
        String masked = masking.json(s);
        // 值比取到的部分长时，取到的字符数不是总长度，总长度改用 STRLEN 的字节数说明；
        // 脱敏截掉了不完整的一项后可能比上限短，仍然说明总长度
        if (partial && (masked.length() > max || !masked.equals(s))) {
            String shown = masked.length() > max ? masked.substring(0, max) : masked;
            // 脱敏截断时带的标记由下面的总长度说明代替；没脱敏时原文本身的 … 不动
            if (!masked.equals(s) && shown.endsWith(RedisMasking.CUT_MARK)) {
                shown = shown.substring(0, shown.length() - RedisMasking.CUT_MARK.length());
            }
            return shown + "…(共 " + size + " 字节)";
        }
        s = masked;
        return ValueShaper.shape(s, max);
    }

    // 取集合大小，供护栏使用；不存在的 key 按 0 处理
    private long sizeOf(String sizeCommand, String key) {
        if (sizeCommand.equals(RedisGuard.STREAM_GROUP_COUNT)) {
            return streamGroups(key);
        }
        if (sizeCommand.startsWith(RedisGuard.CONSUMER_COUNT_PREFIX)) {
            return groupConsumers(key, sizeCommand.substring(RedisGuard.CONSUMER_COUNT_PREFIX.length()));
        }
        Object r = run(conn, sizeCommand, ReplyShape.INTEGER, List.of(RedisBytes.decodeKey(key)), 0, true);
        return r instanceof Long l ? l : 0L;
    }

    // 流的消费组数量：XINFO STREAM 回复里的 groups 字段。XINFO STREAM 会带回首尾两条消息，消息过大被连接层中止时
    // 跳过这项检查，XINFO GROUPS 本身仍受连接层上限保护
    private long streamGroups(String key) {
        Object r;
        try {
            r = run(conn, "XINFO", ReplyShape.ARRAY, List.of(utf8("STREAM"), RedisBytes.decodeKey(key)), 1, true);
        } catch (ReadLimitExceededException e) {
            return 0;
        }
        return r instanceof List<?> l ? field(l, "groups") : 0;
    }

    // 消费组的消费者数量：XINFO GROUPS 回复里该组的 consumers 字段；组不存在时为 0，交给 Redis 报错
    private long groupConsumers(String key, String group) {
        Object r = run(conn, "XINFO", ReplyShape.ARRAY, List.of(utf8("GROUPS"), RedisBytes.decodeKey(key)), 1, true);
        if (r instanceof List<?> groups) {
            byte[] name = utf8(group);
            for (Object g : groups) {
                if (g instanceof List<?> fields && fieldValue(fields, "name") instanceof byte[] n
                        && Arrays.equals(n, name)) {
                    return field(fields, "consumers");
                }
            }
        }
        return 0;
    }

    // 「字段名, 值」交替排列的回复里某个整数字段的值，没有时为 0
    private static long field(List<?> flat, String name) {
        return fieldValue(flat, name) instanceof Long l ? l : 0;
    }

    private static Object fieldValue(List<?> flat, String name) {
        byte[] want = utf8(name);
        for (int i = 0; i + 1 < flat.size(); i += 2) {
            if (flat.get(i) instanceof byte[] k && Arrays.equals(k, want)) {
                return flat.get(i + 1);
            }
        }
        return null;
    }

    /**
     * 把参数转成发给 Redis 的字节：key 位置和 SCAN 的 MATCH 模式按转义规则解码，其余按 UTF-8。
     *
     * @param spec 命令描述
     * @param args 参数
     * @return 字节参数
     */
    static List<byte[]> encode(CommandSpec spec, List<String> args) {
        List<Integer> keys = spec.keyIndexes(args.size());
        // SCAN 的 MATCH 模式匹配的是 key，按同一规则解码
        Integer match = spec.name().equals("SCAN") ? RedisGuard.options(spec, args).get("MATCH") : null;
        List<byte[]> out = new ArrayList<>(args.size());
        for (int i = 0; i < args.size(); i++) {
            boolean keyLike = keys.contains(i) || (match != null && i == match + 1);
            out.add(keyLike ? RedisBytes.decodeKey(args.get(i)) : utf8(args.get(i)));
        }
        return out;
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    // SCAN 类的回复是 [游标, [元素...]]，预览只取元素
    private static Object scanItems(Object reply) {
        return reply instanceof List<?> l && l.size() == 2 ? l.get(1) : null;
    }

    private static Long asLong(Object o) {
        return o instanceof Long l ? l : null;
    }

    // 集群 SCAN：解析选项后交给 ClusterScanner，回复格式与单机一致
    private Object clusterScan(List<String> args) {
        if (args.isEmpty()) {
            throw new ToolUserException("SCAN 缺少游标参数");
        }
        String match = null;
        String type = null;
        long count = 10;
        for (int i = 1; i < args.size(); i += 2) {
            String opt = args.get(i).toUpperCase(Locale.ROOT);
            if (i + 1 >= args.size()) {
                throw new ToolUserException("SCAN 选项 " + opt + " 缺少取值");
            }
            String v = args.get(i + 1);
            switch (opt) {
                case "MATCH" -> match = v;
                case "TYPE" -> type = v;
                case "COUNT" -> count = parseCount(v);
                default -> throw new ToolUserException("集群模式的 SCAN 只支持 MATCH、COUNT、TYPE 选项");
            }
        }
        ClusterScanner.ScanPage page = clusterScanner.scan(args.getFirst(), match, count, type);
        return List.of(page.cursor(), page.keys());
    }

    private static long parseCount(String v) {
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            throw new ToolUserException("COUNT 必须是整数");
        }
    }

    // 逐项整理结果；列表超过总量上限时截断并追加提示
    private Object shape(Object reply, CommandSpec spec) {
        // INFO 这类服务端文本不按单字段长度截断，只受返回总量约束
        int maxChars = spec.serverText() ? Integer.MAX_VALUE : policy.maxValueChars();
        if (!(reply instanceof List<?> list)) {
            Object one = shapeItem(reply, maxChars);
            return one instanceof String text && spec.serverText() ? fitText(text) : one;
        }
        // SCAN 返回的是 key：游标是数字，key 按可逆转义返回
        if (spec.name().equals("SCAN") && list.size() == 2 && list.get(1) instanceof List<?> keys) {
            reply = List.of(text(list.get(0)), keys.stream().map(k -> k instanceof byte[] b
                    ? RedisBytes.escapeKey(b) : k).toList());
            list = (List<?>) reply;
        }
        // SCAN 类的游标会前进，截断会让数据被悄悄跳过，所以超量时让调用方减小 COUNT 重试
        if (spec.sizeCheck() == SizeCheck.SCAN_COUNT) {
            Object whole = shapeItem(list, maxChars);
            if (estimateBytes(whole) > policy.maxResultBytes()) {
                throw new ToolUserException("本页结果超过 " + policy.maxResultBytes() / 1024
                        + "KB，请减小 COUNT 后用同一游标重试");
            }
            return whole;
        }
        List<Object> out = new ArrayList<>(list.size());
        long used = 0;
        for (Object item : list) {
            Object shaped = shapeItem(item, maxChars);
            used += estimateBytes(shaped);
            if (used > policy.maxResultBytes()) {
                out.add(TRUNCATED);
                break;
            }
            out.add(shaped);
        }
        return out;
    }

    // 嵌套列表递归整理；字节值是合法 UTF-8 时按文本，否则只说明长度
    private Object shapeItem(Object item, int maxChars) {
        if (item instanceof List<?> l) {
            List<Object> out = new ArrayList<>(l.size());
            for (Object o : l) {
                out.add(shapeItem(o, maxChars));
            }
            return out;
        }
        if (item instanceof byte[] b) {
            String s = RedisBytes.text(b, false);
            return ValueShaper.shape(s != null ? s : b, maxChars);
        }
        return ValueShaper.shape(item, maxChars);
    }

    // 单段文本超过返回总量时按字符边界截断，并追加提示
    private String fitText(String text) {
        long budget = policy.maxResultBytes();
        if (text.getBytes(StandardCharsets.UTF_8).length <= budget) {
            return text;
        }
        long room = budget - TRUNCATED.getBytes(StandardCharsets.UTF_8).length;
        long used = 0;
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            int w = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (used + w > room) {
                break;
            }
            used += w;
            i += Character.charCount(cp);
        }
        return text.substring(0, i) + TRUNCATED;
    }

    // 结果里是否有读取上限替换进来的哨兵值
    private static boolean hasSentinel(Object o) {
        if (o instanceof byte[] b) {
            return Arrays.equals(b, ReadLimitHandler.SENTINEL);
        }
        if (o instanceof List<?> l) {
            for (Object x : l) {
                if (hasSentinel(x)) {
                    return true;
                }
            }
        }
        return false;
    }

    // 游标等纯文本回复
    private static Object text(Object o) {
        return o instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : o;
    }

    // 按 UTF-8 字节估算返回量
    private static long estimateBytes(Object o) {
        if (o == null) {
            return 0;
        }
        if (o instanceof List<?> l) {
            long n = 0;
            for (Object x : l) {
                n += estimateBytes(x);
            }
            return n;
        }
        return String.valueOf(o).getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * 把一次工具调用里的所有命令放进同一个总时限；可以嵌套，以最外层为准。
     *
     * @param body 一次工具调用要做的事
     * @param <T>  结果类型
     * @return 结果
     */
    private <T> T within(Supplier<T> body) {
        if (deadline.get() != null) {
            return body.get();
        }
        deadline.set(System.nanoTime() + TimeUnit.SECONDS.toNanos(policy.timeoutSeconds()));
        try {
            return body.get();
        } finally {
            deadline.remove();
        }
    }

    /**
     * 集群模式下的 MGET、EXISTS：key 按槽位分组，每组一条命令（按组内第一个 key 路由），一起发出再逐个等待；
     * MGET 的结果按 key 原来的位置放回，EXISTS 的结果求和。所有 key 在同一个槽位时就是一条命令。
     *
     * @param spec 命令描述
     * @param keys 已解码的 key
     * @return 与单机一致的回复
     */
    private Object bySlot(CommandSpec spec, List<byte[]> keys) {
        Map<Integer, List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < keys.size(); i++) {
            groups.computeIfAbsent(SlotHash.getSlot(keys.get(i)), x -> new ArrayList<>()).add(i);
        }
        List<List<Integer>> parts = new ArrayList<>(groups.values());
        List<AsyncCommand<byte[], byte[], Object>> cmds = new ArrayList<>(parts.size());
        for (List<Integer> part : parts) {
            List<byte[]> a = new ArrayList<>(part.size());
            for (int i : part) {
                a.add(keys.get(i));
            }
            cmds.add(dispatch(conn, spec.name(), spec.shape(), a, 0));
        }
        if (spec.name().equals("EXISTS")) {
            long total = 0;
            for (AsyncCommand<byte[], byte[], Object> cmd : cmds) {
                Object r = await(cmd, true);
                total += r instanceof Long l ? l : 0;
            }
            return total;
        }
        Object[] merged = new Object[keys.size()];
        for (int g = 0; g < cmds.size(); g++) {
            List<?> values = (List<?>) await(cmds.get(g), true);
            List<Integer> part = parts.get(g);
            for (int j = 0; j < part.size(); j++) {
                merged[part.get(j)] = values.get(j);
            }
        }
        return Arrays.asList(merged);
    }

    /**
     * 集群 SCAN 可以扫描的主节点：有槽位，且没有 FAIL、NOADDR 标志。只是疑似下线（EVENTUAL_FAIL，即 PFAIL）的
     * 主节点仍然持有槽位，照常扫描，连不上时报错而不是悄悄跳过。
     *
     * @param nodes 当前拓扑里的节点
     * @return 节点编号
     */
    static List<String> scannableMasters(Collection<RedisClusterNode> nodes) {
        return nodes.stream()
                .filter(n -> n.is(RedisClusterNode.NodeFlag.MASTER) || n.is(RedisClusterNode.NodeFlag.UPSTREAM))
                .filter(n -> !n.is(RedisClusterNode.NodeFlag.FAIL) && !n.is(RedisClusterNode.NodeFlag.NOADDR))
                .filter(n -> !n.hasNoSlots())
                .map(RedisClusterNode::getNodeId).toList();
    }

    /**
     * 可扫描的主节点必须覆盖全部槽位，否则 SCAN 会悄悄漏掉一部分 key。
     *
     * @param nodes 当前拓扑里的节点
     * @param ids   可扫描的主节点
     * @throws ToolUserException 没有覆盖全部槽位时
     */
    static void requireFullCoverage(Collection<RedisClusterNode> nodes, List<String> ids) {
        // 按槽位去重：迁移中两个节点可能都声明同一个槽位
        BitSet covered = new BitSet(SlotHash.SLOT_COUNT);
        nodes.stream().filter(n -> ids.contains(n.getNodeId())).forEach(n -> n.forEachSlot(covered::set));
        int count = covered.cardinality();
        if (count < SlotHash.SLOT_COUNT) {
            throw new ToolUserException("集群拓扑变化中（覆盖 " + count + "/" + SlotHash.SLOT_COUNT
                    + " 槽位），请稍后从 0 重新扫描");
        }
    }

    // 请求刷新集群拓扑，几秒内只发一次
    private void refreshTopology() {
        long now = System.nanoTime();
        long last = lastRefresh.get();
        if (client instanceof RedisClusterClient rc && now - last > REFRESH_INTERVAL_NANOS
                && lastRefresh.compareAndSet(last, now)) {
            rc.refreshPartitionsAsync();
        }
    }

    // 底层发送并等待结果
    private Object run(StatefulConnection<byte[], byte[]> c, String name, ReplyShape shape, List<byte[]> args,
                       int keyIndex, boolean mapErrors) {
        return await(dispatch(c, name, shape, args, keyIndex), mapErrors);
    }

    // 同一条命令对多组参数一起发出再逐个等待，各组的第一个参数是 key；WRONGTYPE 按 0 计，结果求和
    private long sumIntegers(String name, List<List<byte[]>> argsList) {
        List<AsyncCommand<byte[], byte[], Object>> cmds = new ArrayList<>(argsList.size());
        for (List<byte[]> a : argsList) {
            cmds.add(dispatch(conn, name, ReplyShape.INTEGER, a, 0));
        }
        long total = 0;
        for (AsyncCommand<byte[], byte[], Object> cmd : cmds) {
            try {
                Object r = await(cmd, false);
                total += r instanceof Long l ? l : 0;
            } catch (RedisCommandExecutionException e) {
                String msg = e.getMessage() == null ? "" : e.getMessage();
                // 不是字符串的 key 在 MGET 里返回空值，读入量按 0
                if (!msg.startsWith("WRONGTYPE")) {
                    throw mapError(e, true);
                }
            }
        }
        return total;
    }

    // 按回复形态选输出类型，key 用 addKey 加入以便集群路由
    @SuppressWarnings("unchecked")
    private AsyncCommand<byte[], byte[], Object> dispatch(StatefulConnection<byte[], byte[]> c, String name,
                                                          ReplyShape shape, List<byte[]> args, int keyIndex) {
        CommandOutput<byte[], byte[], ?> output = switch (shape) {
            case BULK -> new ValueOutput<>(ByteArrayCodec.INSTANCE);
            case INTEGER -> new IntegerOutput<>(ByteArrayCodec.INSTANCE);
            case STATUS -> new StatusOutput<>(ByteArrayCodec.INSTANCE);
            case ARRAY -> new NestedMultiOutput<>(ByteArrayCodec.INSTANCE);
        };
        CommandArgs<byte[], byte[]> cmdArgs = new CommandArgs<>(ByteArrayCodec.INSTANCE);
        for (int i = 0; i < args.size(); i++) {
            if (i == keyIndex) {
                cmdArgs.addKey(args.get(i));
            } else {
                cmdArgs.add(args.get(i));
            }
        }
        AsyncCommand<byte[], byte[], Object> cmd = new AsyncCommand<>(
                new Command<>(new Keyword(name), (CommandOutput<byte[], byte[], Object>) output, cmdArgs));
        c.dispatch(cmd);
        return cmd;
    }

    // 等待一条已发出的命令
    private Object await(AsyncCommand<byte[], byte[], Object> cmd, boolean mapErrors) {
        // 在调用的总时限内等待；不在 within 里时单条命令按超时秒数等待
        Long dl = deadline.get();
        long wait = dl != null ? dl - System.nanoTime() : TimeUnit.SECONDS.toNanos(policy.timeoutSeconds());
        try {
            if (wait <= 0) {
                throw new TimeoutException();
            }
            Object r = cmd.get(wait, TimeUnit.NANOSECONDS);
            // 连接上的读取上限把超限的内容换成了哨兵值：整个结果作废
            if (hasSentinel(r)) {
                throw new ReadLimitExceededException("结果超过读取上限，已中止：本次回复超过 "
                        + RedisConnector.hardReadLimit(policy.redisMaxReadBytes()) + " 字节（读取上限 "
                        + policy.redisMaxReadBytes() + " 字节加 25% 余量，数组按每个元素 " + ReadLimitHandler.ELEMENT_COST
                        + " 字节计）；请缩小范围后重试");
            }
            return r;
        } catch (TimeoutException e) {
            // 超时后取消命令，避免连接上积压
            cmd.cancel(true);
            throw timeout();
        } catch (InterruptedException e) {
            cmd.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("命令执行被中断", e);
        } catch (ExecutionException e) {
            throw mapError(e.getCause(), mapErrors);
        }
    }

    /**
     * MEMORY USAGE 的报错是否说明这个命令本身不可用：账号无权执行该命令，或服务端禁用、不认识它。
     * key 级的无权限（No permissions to access a key）不算。
     *
     * @param msg 服务端原始消息
     * @return 是否命令级不可用
     */
    static boolean memoryCommandUnavailable(String msg) {
        String m = msg == null ? "" : msg.toLowerCase(Locale.ROOT);
        return m.contains("no permissions to run the 'memory") || m.contains("unknown command")
                || m.contains("unknown subcommand");
    }

    /**
     * 把服务端报错整理成可以返回给客户端的消息：权限错误、迁移重定向和含账号名的消息都换成固定文案。
     *
     * @param msg      服务端原始消息
     * @param username 配置的账号，可为 null
     * @return 可返回的消息
     */
    static String userMessage(String msg, String username) {
        String upper = msg.toUpperCase(Locale.ROOT);
        // NOPERM 消息里带 ACL 账号名
        if (upper.startsWith("NOPERM")) {
            return NO_PERM;
        }
        // MOVED、ASK 的消息带节点地址
        if (upper.startsWith("MOVED") || upper.startsWith("ASK")) {
            return "集群槽位正在迁移，请稍后重试";
        }
        // 兜底：消息里以完整单词出现账号名时整条隐藏
        if (username != null && !username.isBlank()
                && Pattern.compile("(?<!\\w)" + Pattern.quote(username) + "(?!\\w)").matcher(msg).find()) {
            return HIDDEN;
        }
        return msg;
    }

    private ToolUserException timeout() {
        return new ToolUserException("命令超时（超过 " + policy.timeoutSeconds() + " 秒）");
    }

    // 异常映射：服务端报错和超时是用户错误，其余原样抛出
    private RuntimeException mapError(Throwable cause, boolean mapErrors) {
        if (cause instanceof RedisCommandTimeoutException) {
            return timeout();
        }
        if (mapErrors && cause instanceof RedisCommandExecutionException) {
            String msg = cause.getMessage() == null ? "" : cause.getMessage();
            String shown = userMessage(msg, username);
            // 被替换的消息可能带账号或节点地址，日志也不记录原文。
            if (!shown.equals(msg)) {
                LOG.warn("数据源 {} Redis 报错已替换后返回，异常类型 {}", code, cause.getClass().getName());
            }
            return new ToolUserException(shown);
        }
        if (cause instanceof RuntimeException re) {
            return re;
        }
        return new IllegalStateException(cause);
    }

    // 白名单命令名之外还要发 PING，所以用自定义关键字承载任意命令名
    private record Keyword(String name) implements ProtocolKeyword {

        @Override
        public byte[] getBytes() {
            return name.getBytes(StandardCharsets.US_ASCII);
        }

        @Override
        public String toString() {
            return name;
        }
    }

    // 读入量估算的探测：用真实命令取内存和长度
    private final class Probe implements RedisGuard.ReadProbe {

        @Override
        public long memoryUsage(String key, boolean exact) {
            if (memoryUsageUnavailable) {
                return -1;
            }
            List<byte[]> args = new ArrayList<>(List.of(utf8("USAGE"), RedisBytes.decodeKey(key)));
            if (exact) {
                args.addAll(List.of(utf8("SAMPLES"), utf8("0")));
            }
            try {
                Object r = run(conn, "MEMORY", ReplyShape.INTEGER, args, 1, false);
                return r instanceof Long l ? l : 0;
            } catch (RedisCommandExecutionException e) {
                // 只有命令本身不可用（账号无权执行 MEMORY USAGE、服务端禁用或不认识该命令）才退回只按元素个数限制，
                // 并记住不再尝试；key 级无权限、LOADING、BUSY、CLUSTERDOWN 等是这一次的错误，照常报给调用方
                if (!memoryCommandUnavailable(e.getMessage())) {
                    throw mapError(e, true);
                }
                memoryUsageUnavailable = true;
                LOG.info("数据源 {} 不能执行 MEMORY USAGE，读取上限只按长度和元素个数检查，异常类型 {}",
                        code, e.getClass().getName());
                return -1;
            }
        }

        @Override
        public long count(String sizeCommand, String key) {
            return sizeOf(sizeCommand, key);
        }

        @Override
        public long strlenTotal(List<String> keys) {
            List<List<byte[]>> args = new ArrayList<>(keys.size());
            for (String k : keys) {
                args.add(List.of(RedisBytes.decodeKey(k)));
            }
            return sumIntegers("STRLEN", args);
        }

        @Override
        public long hstrlenTotal(String key, List<String> fields) {
            byte[] k = RedisBytes.decodeKey(key);
            List<List<byte[]>> args = new ArrayList<>(fields.size());
            for (String f : fields) {
                args.add(List.of(k, utf8(f)));
            }
            return sumIntegers("HSTRLEN", args);
        }
    }

    // 集群节点访问：主节点列表来自当前拓扑，单节点 SCAN 走该节点的连接
    private final class ClusterNodes implements ClusterScanner.NodeScanner {

        private final StatefulRedisClusterConnection<byte[], byte[]> cluster;

        private ClusterNodes(StatefulRedisClusterConnection<byte[], byte[]> cluster) {
            this.cluster = cluster;
        }

        @Override
        public List<String> masterIds() {
            List<RedisClusterNode> nodes = cluster.getPartitions().getPartitions();
            List<String> ids = scannableMasters(nodes);
            try {
                requireFullCoverage(nodes, ids);
            } catch (ToolUserException e) {
                // 故障切换中或拓扑已过时：刷新拓扑后让调用方稍后从头扫描，不返回不完整的结果
                refreshTopology();
                throw e;
            }
            return ids;
        }

        @Override
        public ClusterScanner.ScanPage scan(String nodeId, String cursor, String match, long count, String type) {
            List<byte[]> args = new ArrayList<>(List.of(utf8(cursor)));
            if (match != null) {
                // MATCH 模式匹配的是 key，按转义规则解码
                args.addAll(List.of(utf8("MATCH"), RedisBytes.decodeKey(match)));
            }
            args.addAll(List.of(utf8("COUNT"), utf8(String.valueOf(count))));
            if (type != null) {
                args.addAll(List.of(utf8("TYPE"), utf8(type)));
            }
            Object reply;
            try {
                reply = run(cluster.getConnection(nodeId), "SCAN", ReplyShape.ARRAY, args, -1, true);
            } catch (RuntimeException e) {
                // 节点连不上或超时多半是拓扑变了，刷新后下一次调用会跳过失效的节点
                refreshTopology();
                throw e;
            }
            List<?> r = (List<?>) reply;
            List<String> keys = new ArrayList<>();
            for (Object k : (List<?>) r.get(1)) {
                keys.add(RedisBytes.escapeKey((byte[]) k));
            }
            return new ClusterScanner.ScanPage(String.valueOf(text(r.get(0))), keys);
        }
    }
}
