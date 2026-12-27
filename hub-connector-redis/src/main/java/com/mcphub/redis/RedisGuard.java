package com.mcphub.redis;

import com.mcphub.core.GuardPolicy;
import com.mcphub.core.GuardRejectedException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.ToLongBiFunction;

/**
 * Redis 只读护栏：命令白名单加大集合保护。不在白名单里的命令一律拒绝，不做黑名单。
 */
public final class RedisGuard {

    // 命令描述表，键是白名单里的命令名，带子命令时形如 "MEMORY USAGE"
    private static final Map<String, CommandSpec> COMMANDS = new HashMap<>();
    /** 取流的消费组数量时传给 sizeOf 的命令名（不是真实命令，由句柄用 XINFO STREAM 实现）。 */
    static final String STREAM_GROUP_COUNT = "XINFO STREAM groups";

    /** 取消费组的消费者数量时传给 sizeOf 的命令名前缀，后面接消费组名（由句柄用 XINFO GROUPS 实现）。 */
    static final String CONSUMER_COUNT_PREFIX = "XINFO GROUPS consumers:";

    // 带子命令的命令的父名称
    private static final Set<String> PARENTS = Set.of("MEMORY", "OBJECT", "SLOWLOG", "XINFO", "CLUSTER");

    // 各选项关键字连同取值共占几个参数，与 Redis 的解析方式一致
    private static final Map<String, Integer> OPTION_WIDTH = Map.ofEntries(
            Map.entry("MATCH", 2), Map.entry("TYPE", 2), Map.entry("COUNT", 2), Map.entry("RANK", 2),
            Map.entry("MAXLEN", 2), Map.entry("LIMIT", 3), Map.entry("NOVALUES", 1), Map.entry("NOSCORES", 1),
            Map.entry("WITHVALUES", 1), Map.entry("WITHSCORES", 1), Map.entry("WITHSCORE", 1), Map.entry("BYSCORE", 1),
            Map.entry("BYLEX", 1), Map.entry("REV", 1));

    static {
        // 字符串：GET 只读开头一段，GETRANGE 按范围、MGET 按各值长度估算读入量
        cmd("GET", ReplyShape.BULK, SizeCheck.NONE).read(ReadSize.BOUNDED).add();
        cmd("MGET", ReplyShape.ARRAY, SizeCheck.KEY_COUNT).keys(0, CommandSpec.ALL).read(ReadSize.STRINGS).add();
        cmd("STRLEN", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("GETRANGE", ReplyShape.BULK, SizeCheck.NONE).read(ReadSize.STRING_RANGE).add();
        // 哈希
        cmd("HGET", ReplyShape.BULK, SizeCheck.NONE).read(ReadSize.HASH_FIELDS).add();
        cmd("HMGET", ReplyShape.ARRAY, SizeCheck.KEY_COUNT).read(ReadSize.HASH_FIELDS).add();
        cmd("HLEN", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("HEXISTS", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("HSTRLEN", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("HKEYS", ReplyShape.ARRAY, SizeCheck.HASH).read(ReadSize.WHOLE).add();
        cmd("HVALS", ReplyShape.ARRAY, SizeCheck.HASH).read(ReadSize.WHOLE).add();
        cmd("HGETALL", ReplyShape.ARRAY, SizeCheck.HASH).read(ReadSize.WHOLE).add();
        cmd("HSCAN", ReplyShape.ARRAY, SizeCheck.SCAN_COUNT).options(2, "MATCH", "COUNT", "NOVALUES")
                .read(ReadSize.PART).add();
        // 回复形态取决于是否带 count，由 adjust 调整
        cmd("HRANDFIELD", ReplyShape.BULK, SizeCheck.NONE).options(2, "WITHVALUES").read(ReadSize.PART).add();
        // 列表
        cmd("LLEN", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("LINDEX", ReplyShape.BULK, SizeCheck.NONE).read(ReadSize.PART).add();
        cmd("LPOS", ReplyShape.INTEGER, SizeCheck.NONE).options(2, "RANK", "COUNT", "MAXLEN").add();
        cmd("LRANGE", ReplyShape.ARRAY, SizeCheck.LIST_RANGE).read(ReadSize.PART).add();
        // 集合
        cmd("SCARD", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("SISMEMBER", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("SMISMEMBER", ReplyShape.ARRAY, SizeCheck.NONE).add();
        cmd("SRANDMEMBER", ReplyShape.BULK, SizeCheck.NONE).read(ReadSize.PART).add();
        cmd("SMEMBERS", ReplyShape.ARRAY, SizeCheck.SET).read(ReadSize.WHOLE).add();
        cmd("SSCAN", ReplyShape.ARRAY, SizeCheck.SCAN_COUNT).options(2, "MATCH", "COUNT").read(ReadSize.PART).add();
        // 有序集合
        cmd("ZCARD", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("ZSCORE", ReplyShape.BULK, SizeCheck.NONE).add();
        cmd("ZMSCORE", ReplyShape.ARRAY, SizeCheck.NONE).add();
        cmd("ZRANK", ReplyShape.INTEGER, SizeCheck.NONE).options(2, "WITHSCORE").add();
        cmd("ZREVRANK", ReplyShape.INTEGER, SizeCheck.NONE).options(2, "WITHSCORE").add();
        cmd("ZCOUNT", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("ZLEXCOUNT", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("ZRANGE", ReplyShape.ARRAY, SizeCheck.ZSET_RANGE)
                .options(3, "BYSCORE", "BYLEX", "REV", "LIMIT", "WITHSCORES").read(ReadSize.PART).add();
        cmd("ZREVRANGE", ReplyShape.ARRAY, SizeCheck.ZSET_RANGE).options(3, "WITHSCORES").read(ReadSize.PART).add();
        cmd("ZRANGEBYSCORE", ReplyShape.ARRAY, SizeCheck.ZSET_BY_SCORE).options(3, "WITHSCORES", "LIMIT")
                .read(ReadSize.PART).add();
        cmd("ZREVRANGEBYSCORE", ReplyShape.ARRAY, SizeCheck.ZSET_BY_SCORE).options(3, "WITHSCORES", "LIMIT")
                .read(ReadSize.PART).add();
        cmd("ZRANGEBYLEX", ReplyShape.ARRAY, SizeCheck.ZSET_BY_SCORE).options(3, "LIMIT").read(ReadSize.PART).add();
        cmd("ZREVRANGEBYLEX", ReplyShape.ARRAY, SizeCheck.ZSET_BY_SCORE).options(3, "LIMIT").read(ReadSize.PART).add();
        // 回复形态取决于是否带 count，由 adjust 调整
        cmd("ZRANDMEMBER", ReplyShape.BULK, SizeCheck.NONE).options(2, "WITHSCORES").read(ReadSize.PART).add();
        cmd("ZSCAN", ReplyShape.ARRAY, SizeCheck.SCAN_COUNT).options(2, "MATCH", "COUNT", "NOSCORES")
                .read(ReadSize.PART).add();
        // 流
        cmd("XLEN", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("XRANGE", ReplyShape.ARRAY, SizeCheck.STREAM_RANGE).options(3, "COUNT").read(ReadSize.PART).add();
        cmd("XREVRANGE", ReplyShape.ARRAY, SizeCheck.STREAM_RANGE).options(3, "COUNT").read(ReadSize.PART).add();
        // 通用
        cmd("EXISTS", ReplyShape.INTEGER, SizeCheck.NONE).keys(0, CommandSpec.ALL).add();
        cmd("TYPE", ReplyShape.STATUS, SizeCheck.NONE).add();
        cmd("TTL", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("PTTL", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("EXPIRETIME", ReplyShape.INTEGER, SizeCheck.NONE).add();
        cmd("PEXPIRETIME", ReplyShape.INTEGER, SizeCheck.NONE).add();
        // 没有 key 的统计类命令：集群模式下只会发到一个节点
        cmd("DBSIZE", ReplyShape.INTEGER, SizeCheck.NONE).noKey().singleNode().add();
        cmd("INFO", ReplyShape.BULK, SizeCheck.NONE).noKey().singleNode().serverText().add();
        // SCAN 也没有 key，但集群模式下已按主节点逐个扫描
        cmd("SCAN", ReplyShape.ARRAY, SizeCheck.SCAN_COUNT).noKey().options(1, "MATCH", "COUNT", "TYPE").add();
        // 子命令：参数个数含子命令本身，限定死是为了挡住 FULL、SAMPLES 0 这类放大选项；key 在子命令之后
        // XINFO STREAM 会带回第一条和最后一条消息
        cmd("XINFO STREAM", ReplyShape.ARRAY, SizeCheck.NONE).keys(1, 1).args(2, 2).read(ReadSize.PART).add();
        cmd("XINFO GROUPS", ReplyShape.ARRAY, SizeCheck.STREAM_GROUPS).keys(1, 1).args(2, 2).add();
        cmd("XINFO CONSUMERS", ReplyShape.ARRAY, SizeCheck.GROUP_CONSUMERS).keys(1, 1).args(3, 3).add();
        cmd("MEMORY USAGE", ReplyShape.INTEGER, SizeCheck.NONE).keys(1, 1).args(2, 2).add();
        cmd("OBJECT ENCODING", ReplyShape.BULK, SizeCheck.NONE).keys(1, 1).args(2, 2).add();
        cmd("OBJECT IDLETIME", ReplyShape.INTEGER, SizeCheck.NONE).keys(1, 1).args(2, 2).add();
        cmd("OBJECT FREQ", ReplyShape.INTEGER, SizeCheck.NONE).keys(1, 1).args(2, 2).add();
        cmd("SLOWLOG GET", ReplyShape.ARRAY, SizeCheck.NONE).noKey().singleNode().serverText().args(1, 2).add();
        cmd("SLOWLOG LEN", ReplyShape.INTEGER, SizeCheck.NONE).noKey().singleNode().args(1, 1).add();
        // 集群状态在各节点上一致，集群模式下照常执行
        cmd("CLUSTER INFO", ReplyShape.BULK, SizeCheck.NONE).noKey().serverText().args(1, 1).add();
    }

    // 开始登记一条命令，默认第一个参数是唯一的 key、没有选项
    private static Def cmd(String name, ReplyShape shape, SizeCheck check) {
        return new Def(name, shape, check);
    }

    /**
     * 判断命令是否允许执行，并给出它的描述。
     *
     * @param command 命令名，大小写不敏感
     * @param args    命令参数，带子命令的命令把子命令放在第一位
     * @return 白名单里的命令描述，已按参数调整回复形态和检查方式
     * @throws GuardRejectedException 命令不在白名单、选项不认识或重复时，规则为 COMMAND_DENIED
     */
    public CommandSpec resolve(String command, List<String> args) {
        List<String> a = args == null ? List.of() : args;
        // 统一大写，用 ROOT 区域避免土耳其语等环境下的大小写差异
        String name = command == null ? "" : command.toUpperCase(Locale.ROOT);
        // 表里带子命令的键含空格，只能经父命令加子命令参数查到，不能把 "SLOWLOG GET" 整个当命令名传进来
        if (name.indexOf(' ') >= 0) {
            throw denied(command, a);
        }
        if (PARENTS.contains(name)) {
            // 带子命令的命令必须带上白名单里的子命令
            name = a.isEmpty() ? "" : name + " " + a.getFirst().toUpperCase(Locale.ROOT);
        }
        CommandSpec spec = COMMANDS.get(name);
        if (spec == null || a.size() < spec.minArgs() || a.size() > spec.maxArgs()) {
            throw denied(command, a);
        }
        // 解析一遍选项：不认识的选项和重复的选项在这里拒绝
        Map<String, Integer> opts = options(spec, a);
        return adjust(spec, a, opts);
    }

    /**
     * 按描述表解析选项，返回每个选项关键字（大写）所在的位置。
     * 同一选项重复时 Redis 取最后一个，而护栏只看第一个，所以直接拒绝；不认识的选项无法判断占几个参数，
     * 后面的选项（如 COUNT）就没法检查，也直接拒绝。
     *
     * @param spec 命令描述
     * @param a    命令参数
     * @return 选项关键字到位置的映射
     * @throws GuardRejectedException 选项不认识或重复时，规则为 COMMAND_DENIED
     */
    static Map<String, Integer> options(CommandSpec spec, List<String> a) {
        Map<String, Integer> out = new HashMap<>();
        if (spec.optionsFrom() < 0) {
            return out;
        }
        for (int i = spec.optionsFrom(); i < a.size(); ) {
            String t = a.get(i).toUpperCase(Locale.ROOT);
            if (!spec.options().contains(t)) {
                throw unsupportedOption(a.get(i));
            }
            if (out.putIfAbsent(t, i) != null) {
                throw new GuardRejectedException("COMMAND_DENIED", "同一选项不能重复出现：" + t);
            }
            i += OPTION_WIDTH.get(t);
        }
        return out;
    }

    // 按参数调整回复形态和检查方式
    private static CommandSpec adjust(CommandSpec spec, List<String> a, Map<String, Integer> opts) {
        return switch (spec.name()) {
            // 带 count 时返回数组，否则返回单个值
            case "HRANDFIELD", "SRANDMEMBER", "ZRANDMEMBER" -> a.size() >= 2 ? spec.withShape(ReplyShape.ARRAY) : spec;
            // 带 COUNT 选项时返回数组
            case "LPOS" -> opts.containsKey("COUNT") ? spec.withShape(ReplyShape.ARRAY) : spec;
            // 带 WITHSCORE 时返回数组
            case "ZRANK", "ZREVRANK" -> opts.containsKey("WITHSCORE") ? spec.withShape(ReplyShape.ARRAY) : spec;
            // ZRANGE 带 BYSCORE 或 BYLEX 时按分值方式检查
            case "ZRANGE" -> opts.containsKey("BYSCORE") || opts.containsKey("BYLEX")
                    ? spec.withSizeCheck(SizeCheck.ZSET_BY_SCORE) : spec;
            default -> spec;
        };
    }

    // 不认识的选项：选项名过长时截断展示
    private static GuardRejectedException unsupportedOption(String option) {
        String shown = option.length() > 40 ? option.substring(0, 40) + "…" : option;
        return new GuardRejectedException("COMMAND_DENIED", "不支持的选项：" + shown);
    }

    // 命令被拒时的统一异常
    private static GuardRejectedException denied(String command, List<String> args) {
        String shown = command == null ? "" : command.length() > 40 ? command.substring(0, 40) + "…" : command;
        // 带子命令时把子命令一并展示，方便定位
        if (command != null && PARENTS.contains(command.toUpperCase(Locale.ROOT)) && !args.isEmpty()) {
            String s = args.getFirst();
            shown += " " + (s.length() > 40 ? s.substring(0, 40) + "…" : s);
        }
        return new GuardRejectedException("COMMAND_DENIED",
                "命令 " + shown.trim() + " 不被允许：只允许只读命令，KEYS 请改用 SCAN");
    }

    /**
     * 执行前的大小检查，必要时改写参数。
     *
     * @param spec   resolve 返回的命令描述
     * @param args   命令参数
     * @param sizeOf 取集合大小的函数，参数是大小命令（HLEN、SCARD、LLEN、ZCARD、XLEN，以及
     *               {@link #STREAM_GROUP_COUNT}、{@link #CONSUMER_COUNT_PREFIX} 加组名）和 key
     * @param policy 护栏策略，取元素上限
     * @return 可能被改写的参数
     * @throws GuardRejectedException 会一次返回过多元素时，规则为 TOO_MANY_ELEMENTS
     */
    public List<String> enforce(CommandSpec spec, List<String> args, ToLongBiFunction<String, String> sizeOf,
                                GuardPolicy policy) {
        int max = policy.maxElements();
        String cmd = spec.name();
        // 选项位置统一由描述表解析；绕过 resolve 直接调用时同样拒绝不认识的选项
        Map<String, Integer> opts = options(spec, args);
        switch (spec.sizeCheck()) {
            case HASH -> checkWhole(cmd, args, "HLEN", sizeOf, max, "请改用 HSCAN 分批读取");
            case SET -> checkWhole(cmd, args, "SCARD", sizeOf, max, "请改用 SSCAN 分批读取");
            case LIST_RANGE -> checkIndexRange(cmd, args, "LLEN", sizeOf, max,
                    "请用 LRANGE 分段读取，每段不超过 " + max + " 个");
            case ZSET_RANGE -> checkIndexRange(cmd, args, "ZCARD", sizeOf, max,
                    "请缩小 start、stop 范围，或改用 BYSCORE 并加 LIMIT offset count");
            case ZSET_BY_SCORE -> checkByScore(cmd, args, opts, sizeOf, max);
            case STREAM_RANGE -> checkStream(cmd, args, opts, sizeOf, max);
            case KEY_COUNT -> {
                // HMGET 的第一个参数是 key，不算字段
                long n = cmd.equals("HMGET") ? args.size() - 1L : args.size();
                if (n > max) {
                    throw tooMany(cmd, n, max, "请分批读取");
                }
            }
            case SCAN_COUNT -> {
                return capScanCount(args, opts, max);
            }
            case STREAM_GROUPS -> {
                long n = args.size() >= 2 ? sizeOf.applyAsLong(STREAM_GROUP_COUNT, args.get(1)) : 0;
                if (n > max) {
                    throw tooMany(cmd, n, max, "该流的消费组过多，暂不支持列出，可用 XINFO STREAM 查看消费组数量");
                }
            }
            case GROUP_CONSUMERS -> {
                long n = args.size() >= 3 ? sizeOf.applyAsLong(CONSUMER_COUNT_PREFIX + args.get(2), args.get(1)) : 0;
                if (n > max) {
                    throw tooMany(cmd, n, max, "该消费组的消费者过多，暂不支持列出，可用 XINFO GROUPS 查看消费者数量");
                }
            }
            case NONE -> checkCounts(cmd, args, opts, max);
        }
        return args;
    }

    // 没有 SizeCheck 但参数里带数量的命令：随机取、LPOS、SLOWLOG GET
    private void checkCounts(String cmd, List<String> args, Map<String, Integer> opts, int max) {
        switch (cmd) {
            // 负数 count 允许重复，可以构造出任意大的返回，所以按绝对值判断
            case "HRANDFIELD", "SRANDMEMBER", "ZRANDMEMBER" -> {
                Long c = args.size() >= 2 ? parse(args.get(1)) : null;
                if (c != null && (c > max || c < -max)) {
                    throw tooMany(cmd, c == Long.MIN_VALUE ? Long.MAX_VALUE : Math.abs(c), max,
                            "请把 count 控制在 " + max + " 以内");
                }
            }
            // COUNT 0 表示返回全部匹配位置
            case "LPOS" -> {
                Long c = optionValue(args, opts, "COUNT", 1);
                if (c != null && (c == 0 || c > max)) {
                    throw new GuardRejectedException("TOO_MANY_ELEMENTS",
                            "LPOS 的 COUNT 为 " + c + "，会返回全部或过多匹配，上限 " + max + "；请把 COUNT 设为 1 到 " + max);
                }
            }
            // -1 表示取全部慢日志
            case "SLOWLOG GET" -> {
                Long c = args.size() >= 2 ? parse(args.get(1)) : null;
                if (c != null && (c < 0 || c > max)) {
                    throw new GuardRejectedException("TOO_MANY_ELEMENTS",
                            "SLOWLOG GET 的 count 为 " + c + "，上限 " + max + "；请把 count 设为 0 到 " + max);
                }
            }
            default -> {
            }
        }
    }

    // 全量读取类：直接比较集合大小
    private void checkWhole(String cmd, List<String> args, String sizeCmd, ToLongBiFunction<String, String> sizeOf,
                            int max, String advice) {
        if (args.isEmpty()) {
            return;
        }
        long n = sizeOf.applyAsLong(sizeCmd, args.get(0));
        if (n > max) {
            throw tooMany(cmd, n, max, advice);
        }
    }

    // 下标范围类：先用范围本身估算，估算已在上限内就不必查长度
    private void checkIndexRange(String cmd, List<String> args, String sizeCmd,
                                 ToLongBiFunction<String, String> sizeOf, int max, String advice) {
        if (args.size() < 3) {
            return;
        }
        Long start = parse(args.get(1));
        Long stop = parse(args.get(2));
        // 参数不是数字时交给 Redis 报语法错误
        if (start == null || stop == null) {
            return;
        }
        // 两端都非负时，范围跨度就是个数的上界
        if (start >= 0 && stop >= 0 && stop - start < max) {
            return;
        }
        long n = window(start, stop, sizeOf.applyAsLong(sizeCmd, args.get(0)));
        if (n > max) {
            throw tooMany(cmd, n, max, advice);
        }
    }

    // 按 Redis 的规则把下标范围换算成实际元素个数
    private static long window(long start, long stop, long len) {
        long s = start < 0 ? Math.max(len + start, 0) : start;
        long e = stop < 0 ? len + stop : stop;
        if (e >= len) {
            e = len - 1;
        }
        return s > e || s >= len ? 0 : e - s + 1;
    }

    // 按分值或字典序读取：有非负的 LIMIT count 看 count，否则看总数
    private void checkByScore(String cmd, List<String> args, Map<String, Integer> opts,
                              ToLongBiFunction<String, String> sizeOf, int max) {
        if (args.isEmpty()) {
            return;
        }
        // LIMIT offset count：count 在关键字之后第 2 个位置
        Long count = optionValue(args, opts, "LIMIT", 2);
        if (count != null && count >= 0) {
            if (count > max) {
                throw tooMany(cmd, count, max, "请把 LIMIT 的 count 控制在 " + max + " 以内");
            }
            return;
        }
        long n = sizeOf.applyAsLong("ZCARD", args.get(0));
        if (n > max) {
            throw tooMany(cmd, n, max, "请加 LIMIT offset count，count 不超过 " + max);
        }
    }

    // 流范围读取：有 COUNT 看 COUNT，否则看 XLEN
    private void checkStream(String cmd, List<String> args, Map<String, Integer> opts,
                             ToLongBiFunction<String, String> sizeOf, int max) {
        if (args.isEmpty()) {
            return;
        }
        Long count = optionValue(args, opts, "COUNT", 1);
        if (count != null) {
            if (count > max) {
                throw tooMany(cmd, count, max, "请把 COUNT 控制在 " + max + " 以内");
            }
            return;
        }
        long n = sizeOf.applyAsLong("XLEN", args.get(0));
        if (n > max) {
            throw tooMany(cmd, n, max, "请加 COUNT，不超过 " + max);
        }
    }

    // SCAN 类命令：把超过上限的 COUNT 改成上限；COUNT 的位置来自选项解析，MATCH 的值恰好叫 COUNT 时不会被误判
    private List<String> capScanCount(List<String> args, Map<String, Integer> opts, int max) {
        Long c = optionValue(args, opts, "COUNT", 1);
        if (c == null || c <= max) {
            return args;
        }
        List<String> out = new ArrayList<>(args);
        out.set(opts.get("COUNT") + 1, String.valueOf(max));
        return out;
    }

    /**
     * 执行前估算命令会从 Redis 读入多少字节，超过读取上限就拒绝：防的是大 value、大元素整个读进内存，
     * 返回给调用方的量另由 maxResultBytes 约束。上限不大于 0 表示不限。
     *
     * @param spec   resolve 返回的命令描述
     * @param args   命令参数（enforce 之后的）
     * @param probe  取长度和内存的探测
     * @param policy 护栏策略，取读取上限
     * @throws GuardRejectedException 预计读入超过上限时，规则为 VALUE_TOO_LARGE
     */
    public void checkReadBytes(CommandSpec spec, List<String> args, ReadProbe probe, GuardPolicy policy) {
        long limit = policy.redisMaxReadBytes();
        if (limit <= 0 || args.isEmpty()) {
            return;
        }
        String cmd = spec.name();
        switch (spec.readSize()) {
            case STRING_RANGE -> checkStringRange(cmd, args, probe, limit);
            case STRINGS -> {
                long n = probe.strlenTotal(args);
                if (n > limit) {
                    throw tooLarge(cmd, n, limit, "请减少 key，大值请用 GETRANGE 分段读取");
                }
            }
            case HASH_FIELDS -> {
                long n = probe.hstrlenTotal(args.getFirst(), args.subList(1, args.size()));
                if (n > limit) {
                    throw tooLarge(cmd, n, limit, cmd.equals("HGET")
                            ? "Redis 没有按范围读取哈希字段的命令，可用 HSTRLEN 查看长度" : "请减少字段，可用 HSTRLEN 逐个查看长度");
                }
            }
            case WHOLE -> {
                // 整体读取统计每个元素（SAMPLES 0）：默认只抽样 5 个，混着一个大元素时会严重低估；
                // 元素个数已被 maxElements 限制，逐个统计的开销有上界
                long mem = probe.memoryUsage(args.getFirst(), true);
                if (mem > limit) {
                    throw tooLarge(cmd, mem, limit, cmd.startsWith("H") ? "请改用 HSCAN 并减小 COUNT"
                            : "请改用 SSCAN 并减小 COUNT");
                }
            }
            case PART -> checkPart(spec, args, probe, limit);
            case NONE, BOUNDED -> {
            }
        }
    }

    // GETRANGE：两端非负时跨度就是字节数上界，否则按 STRLEN 换算
    private void checkStringRange(String cmd, List<String> args, ReadProbe probe, long limit) {
        if (args.size() < 3) {
            return;
        }
        Long start = parse(args.get(1));
        Long end = parse(args.get(2));
        // 参数不是数字时交给 Redis 报语法错误
        if (start == null || end == null) {
            return;
        }
        if (start >= 0 && end >= 0 && end - start < limit) {
            return;
        }
        long n = window(start, end, probe.strlenTotal(List.of(args.getFirst())));
        if (n > limit) {
            throw tooLarge(cmd, n, limit, "请缩小 GETRANGE 的范围");
        }
    }

    // 读回集合的一部分：整个 key 的内存乘以读回元素占总数的比例；取不到内存时只靠元素个数上限
    private void checkPart(CommandSpec spec, List<String> args, ReadProbe probe, long limit) {
        String cmd = spec.name();
        String key = args.get(spec.firstKey());
        // 部分读取的集合可能很大，逐个统计会阻塞 Redis，这里只用抽样估算；低估由连接上的读取上限兜底
        long mem = probe.memoryUsage(key, false);
        if (mem <= 0) {
            return;
        }
        // 随机取带负数 count 时会重复返回，读回量可能超过整个集合
        boolean repeats = (cmd.endsWith("RANDMEMBER") || cmd.equals("HRANDFIELD")) && args.size() >= 2
                && args.get(1).startsWith("-");
        if (mem <= limit && !repeats) {
            return;
        }
        long len = probe.count(lengthCommand(cmd), key);
        if (len <= 0) {
            return;
        }
        long n = partCount(spec, args, len);
        double est = (double) mem * n / len;
        if (est > limit) {
            throw tooLarge(cmd, (long) Math.min(est, Long.MAX_VALUE), limit,
                    "请缩小范围（start、stop、COUNT 或 LIMIT），可先用 MEMORY USAGE 查看 key 的内存占用");
        }
    }

    // 集合类型对应的取长度命令
    private static String lengthCommand(String cmd) {
        return switch (cmd.charAt(0)) {
            case 'H' -> "HLEN";
            case 'S' -> "SCARD";
            case 'Z' -> "ZCARD";
            case 'L' -> "LLEN";
            default -> "XLEN";
        };
    }

    // 预计读回的元素个数
    private long partCount(CommandSpec spec, List<String> args, long len) {
        String cmd = spec.name();
        Map<String, Integer> opts = options(spec, args);
        switch (cmd) {
            case "LINDEX" -> {
                return 1;
            }
            case "XINFO STREAM" -> {
                // 带回第一条和最后一条消息
                return Math.min(2, len);
            }
            case "HRANDFIELD", "SRANDMEMBER", "ZRANDMEMBER" -> {
                Long c = args.size() >= 2 ? parse(args.get(1)) : null;
                // 不带 count 时取一个；正数 count 最多返回整个集合；负数 count 允许重复，按绝对值
                if (c == null) {
                    return Math.min(1, len);
                }
                return c >= 0 ? Math.min(c, len) : c == Long.MIN_VALUE ? Long.MAX_VALUE : -c;
            }
            case "HSCAN", "SSCAN", "ZSCAN" -> {
                // SCAN 类不带 COUNT 时 Redis 默认 10
                Long c = optionValue(args, opts, "COUNT", 1);
                return Math.min(c == null || c <= 0 ? 10 : c, len);
            }
            case "XRANGE", "XREVRANGE" -> {
                Long c = optionValue(args, opts, "COUNT", 1);
                return c == null || c < 0 ? len : Math.min(c, len);
            }
            default -> {
                // 有序集合按分值或字典序：有非负的 LIMIT count 看 count，否则看总数
                if (spec.sizeCheck() == SizeCheck.ZSET_BY_SCORE) {
                    Long c = optionValue(args, opts, "LIMIT", 2);
                    return c == null || c < 0 ? len : Math.min(c, len);
                }
                // 下标范围：LRANGE、ZRANGE、ZREVRANGE
                Long start = args.size() > 2 ? parse(args.get(1)) : null;
                Long stop = args.size() > 2 ? parse(args.get(2)) : null;
                return start == null || stop == null ? len : window(start, stop, len);
            }
        }
    }

    // 读入过大时的统一异常
    private static GuardRejectedException tooLarge(String cmd, long n, long limit, String advice) {
        return new GuardRejectedException("VALUE_TOO_LARGE", cmd + " 预计从 Redis 读入 " + n + " 字节，超过读取上限 "
                + limit + " 字节；" + advice);
    }

    /**
     * 估算读入量时用到的探测，句柄用真实命令实现，测试可以用假实现。
     */
    public interface ReadProbe {

        /**
         * key 占用的内存字节数（MEMORY USAGE）。
         *
         * @param key   key
         * @param exact 是否统计每个元素（SAMPLES 0），否则按 Redis 默认抽样
         * @return 字节数，key 不存在为 0，命令不可用（无权限、被禁用）为 -1
         */
        long memoryUsage(String key, boolean exact);

        /**
         * 集合的元素个数。
         *
         * @param sizeCommand HLEN、SCARD、ZCARD、LLEN、XLEN
         * @param key         key
         * @return 元素个数
         */
        long count(String sizeCommand, String key);

        /**
         * 各 key 的字符串长度之和，不是字符串的 key 按 0。
         *
         * @param keys key 列表
         * @return 字节数之和
         */
        long strlenTotal(List<String> keys);

        /**
         * 一个哈希里各字段值的长度之和。
         *
         * @param key    哈希的 key
         * @param fields 字段列表
         * @return 字节数之和
         */
        long hstrlenTotal(String key, List<String> fields);
    }

    // 选项关键字之后第 offset 个参数的整数值；选项不存在、值缺失或不是整数时为 null
    private static Long optionValue(List<String> args, Map<String, Integer> opts, String option, int offset) {
        Integer i = opts.get(option);
        return i == null || i + offset >= args.size() ? null : parse(args.get(i + offset));
    }

    // 解析整数，不是整数时返回 null
    private static Long parse(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // 元素过多时的统一异常
    private static GuardRejectedException tooMany(String cmd, long n, int max, String advice) {
        return new GuardRejectedException("TOO_MANY_ELEMENTS",
                cmd + " 会一次返回 " + n + " 个元素，超过上限 " + max + "；" + advice);
    }

    // 描述表的一条登记，未写的项取默认值
    private static final class Def {

        private final String name;
        private final ReplyShape shape;
        private final SizeCheck check;
        private int firstKey;
        private int lastKey;
        private int optionsFrom = -1;
        private Set<String> options = Set.of();
        private boolean singleNode;
        private int minArgs;
        private int maxArgs = Integer.MAX_VALUE;
        private ReadSize readSize = ReadSize.NONE;
        private boolean serverText;

        private Def(String name, ReplyShape shape, SizeCheck check) {
            this.name = name;
            this.shape = shape;
            this.check = check;
        }

        // key 的位置范围
        private Def keys(int first, int last) {
            firstKey = first;
            lastKey = last;
            return this;
        }

        // 没有 key
        private Def noKey() {
            return keys(-1, -1);
        }

        // 选项从 from 开始，只认给出的关键字
        private Def options(int from, String... names) {
            optionsFrom = from;
            options = Set.of(names);
            return this;
        }

        // 集群模式下只会发到一个节点
        private Def singleNode() {
            singleNode = true;
            return this;
        }

        // 读入字节数的估算方式
        private Def read(ReadSize r) {
            readSize = r;
            return this;
        }

        // 服务端文本，只受返回总量约束
        private Def serverText() {
            serverText = true;
            return this;
        }

        // 参数个数范围，含子命令本身
        private Def args(int min, int max) {
            minArgs = min;
            maxArgs = max;
            return this;
        }

        private void add() {
            COMMANDS.put(name, new CommandSpec(name, shape, check, firstKey, lastKey, optionsFrom, options, singleNode,
                    minArgs, maxArgs, readSize, serverText));
        }
    }
}
