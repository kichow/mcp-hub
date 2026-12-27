package com.mcphub.redis;

import com.mcphub.core.Args;
import com.mcphub.core.HubTool;
import com.mcphub.core.Schemas;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolProvider;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Redis 工具组：redis_command、redis_key_info，所有 Redis 数据源共用。
 */
public final class RedisToolProvider implements ToolProvider {

    // 每个工具描述里共有的使用提示
    private static final String COMMON_HINT = "请先调用 list_datasources 获取可用的数据源编码；"
            + "只允许只读命令，不能写入或修改，KEYS 请改用 SCAN；"
            + "数据源返回了 permission.readKeyPrefixes 时只能访问这些前缀下的 key，SCAN 只返回其中的 key，"
            + "MATCH 请带上前缀以免扫出很多空页；hash 字段、stream 字段和 JSON 值里像手机号、邮箱、证件号、密码、"
            + "令牌的值已按字段名或属性名脱敏；";

    @Override
    public List<HubTool> tools() {
        return List.of(
                new Tool("redis_command", COMMON_HINT + "执行一条只读 Redis 命令，如 GET、HGETALL、LRANGE、ZRANGE、SCAN、TTL、INFO。"
                        + "会一次返回过多元素的命令会被拒绝，请改用 HSCAN、SSCAN 或带范围的写法；"
                        + "集群模式下 SCAN 的游标原样传回即可。",
                        schema(Map.of("command", Schemas.str("命令名，如 GET，大小写不敏感；带子命令的命令把子命令放在 args 第一位"),
                                "args", Schemas.strOrNumArray("命令参数，按顺序；数字可直接写数字")), "command"),
                        inv -> {
                            RedisHandle h = (RedisHandle) inv.handle();
                            Object r = h.execute(Args.requireString(inv.args(), "command"),
                                    Args.stringList(inv.args(), "args"), readKeyPrefixes(inv));
                            // 列表结果的行数取元素个数，其余不适用
                            return new ToolResult(r, r instanceof List<?> l ? l.size() : null, List.of());
                        },
                        // 审计记录 "命令 参数..." 一行
                        RedisToolProvider::commandLine),
                new Tool("redis_key_info", COMMON_HINT + "查看一个 key 的类型、剩余过期时间、内存占用、元素个数和内容预览。",
                        schema(Map.of("key", Schemas.str("key 名")), "key"),
                        inv -> {
                            RedisHandle h = (RedisHandle) inv.handle();
                            return new ToolResult(h.keyInfo(Args.requireString(inv.args(), "key"), readKeyPrefixes(inv)),
                                    null, List.of());
                        }, null));
    }

    // 调用方可查的 key 前缀，存在权限的「可查的库」里；为空表示数据源允许的全部 key
    private static Set<String> readKeyPrefixes(ToolInvocation inv) {
        // 拿不到调用方的权限时拒绝，不能当成不限
        if (inv.permission() == null) {
            throw new IllegalStateException("缺少调用方的数据权限");
        }
        return inv.permission().readSchemas();
    }

    // 拼成一行审计文本，参数格式异常时不记录原始参数。
    private static String commandLine(Map<String, Object> args) {
        try {
            String cmd = String.valueOf(args.get("command"));
            List<String> a = Args.stringList(args, "args");
            return a.isEmpty() ? cmd : cmd + " " + String.join(" ", a);
        } catch (ToolUserException e) {
            return HubTool.AUDIT_UNAVAILABLE;
        }
    }

    // 所有工具都带数据源参数
    private static Map<String, Object> schema(Map<String, Object> props, String... required) {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("datasource", Schemas.str("数据源编码"));
        all.putAll(props);
        String[] req = new String[required.length + 1];
        req[0] = "datasource";
        System.arraycopy(required, 0, req, 1, required.length);
        return Schemas.object(all, req);
    }

    // 一个 redis 工具：调用逻辑由函数给出，audit 为 null 时用默认的参数 JSON
    private record Tool(String name, String description, Map<String, Object> inputSchema,
                        Function<ToolInvocation, ToolResult> body, Function<Map<String, Object>, String> audit)
            implements HubTool {

        @Override
        public String toolGroup() {
            return "redis";
        }

        @Override
        public String auditText(Map<String, Object> args) {
            return audit == null ? HubTool.super.auditText(args) : audit.apply(args);
        }

        @Override
        public ToolResult call(ToolInvocation inv) {
            return body.apply(inv);
        }
    }
}
