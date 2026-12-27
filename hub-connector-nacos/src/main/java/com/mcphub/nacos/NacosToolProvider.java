package com.mcphub.nacos;

import com.mcphub.core.Args;
import com.mcphub.core.HubTool;
import com.mcphub.core.Schemas;
import com.mcphub.core.ToolInvocation;
import com.mcphub.core.ToolProvider;
import com.mcphub.core.ToolResult;
import com.mcphub.core.ToolUserException;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Nacos 工具组：nacos_list_configs、nacos_get_config、nacos_list_services、nacos_list_instances，全部只读。
 */
public final class NacosToolProvider implements ToolProvider {

    // 每个工具描述里共有的使用提示
    private static final String COMMON_HINT = "请先调用 list_datasources 获取 toolGroup 为 nacos 的数据源编码；"
            + "只读，不能发布、修改配置或注册、下线实例；数据源配置了 allowedGroups 时只能访问其中的分组（区分大小写）；"
            + "数据源返回了 permission.readDataIdPrefixes 时只能看 dataId 以这些前缀开头的配置，"
            + "列表的 dataId 条件要以其中一个前缀开头（只有一个前缀时可以不填）；";

    @Override
    public List<HubTool> tools() {
        return List.of(
                new Tool("nacos_list_configs", COMMON_HINT + "分页列出配置的 dataId、分组、类型，不返回配置内容。"
                        + "dataId 按包含匹配（也可自己写 * 通配），有前缀限制时按前缀开头匹配；不传 group 列出全部分组，"
                        + "数据源限定了分组时不传 group 按 DEFAULT_GROUP 查询；size 默认 50，最大 100。",
                        schema(props("dataId", Schemas.str("dataId 模糊条件，可选"),
                                "group", Schemas.str("分组，可选"),
                                "page", Schemas.integer("页码，从 1 开始，默认 1"),
                                "size", Schemas.integer("每页条数，默认 50，最大 100"))),
                        (h, a, p) -> h.listConfigs(opt(a, "dataId"), opt(a, "group"), optInt(a, "page"),
                                optInt(a, "size"), p)),
                new Tool("nacos_get_config", COMMON_HINT + "读取一个配置的内容。键名像密码、密钥、令牌的值"
                        + "（如 password、secret、token、accessKey）和 URL 里的密码已替换为 ******，redactedCount 是替换处数；"
                        + "内容超过 1 MB 或返回上限时截断并标记 truncated。group 默认 DEFAULT_GROUP。",
                        schema(props("dataId", Schemas.str("dataId"),
                                "group", Schemas.str("分组，默认 DEFAULT_GROUP")), "dataId"),
                        (h, a, p) -> h.getConfig(Args.requireString(a, "dataId"), opt(a, "group"), p)),
                new Tool("nacos_list_services", COMMON_HINT + "分页列出一个分组下的服务名。"
                        + "group 默认 DEFAULT_GROUP；size 默认 50，最大 100。",
                        schema(props("group", Schemas.str("分组，默认 DEFAULT_GROUP"),
                                "page", Schemas.integer("页码，从 1 开始，默认 1"),
                                "size", Schemas.integer("每页条数，默认 50，最大 100"))),
                        (h, a, p) -> h.listServices(opt(a, "group"), optInt(a, "page"), optInt(a, "size"))),
                new Tool("nacos_list_instances", COMMON_HINT + "列出服务的全部实例（含不健康和已下线的）："
                        + "IP、端口、权重、健康、上线、临时实例、集群和元数据；元数据里像密钥的值已替换为 ******。"
                        + "group 默认 DEFAULT_GROUP。",
                        schema(props("service", Schemas.str("服务名"),
                                "group", Schemas.str("分组，默认 DEFAULT_GROUP")), "service"),
                        (h, a, p) -> h.listInstances(Args.requireString(a, "service"), opt(a, "group"))));
    }

    // 可选字符串参数，原样交给句柄去空白和校验
    private static String opt(Map<String, Object> args, String key) {
        Object v = args.get(key);
        return v == null ? null : v.toString();
    }

    // 可选整数参数：接受整数或整数字符串
    private static Integer optInt(Map<String, Object> args, String key) {
        Object v = args.get(key);
        if (v == null || v.toString().isBlank()) {
            return null;
        }
        try {
            BigDecimal d = new BigDecimal(v.toString().trim());
            return d.intValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            throw new ToolUserException("参数 " + key + " 必须是整数");
        }
    }

    // 按参数顺序构造属性表
    private static Map<String, Object> props(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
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

    // 工具的调用逻辑：句柄、参数和调用方可查的 dataId 前缀（服务、实例不按前缀限定）
    @FunctionalInterface
    private interface Body {
        ToolResult apply(NacosHandle handle, Map<String, Object> args, Set<String> readPrefixes);
    }

    // 调用方可查的 dataId 前缀，存在权限的「可查的库」里；为空表示不限
    private static Set<String> readPrefixes(ToolInvocation inv) {
        // 拿不到调用方的权限时拒绝，不能当成不限
        if (inv.permission() == null) {
            throw new IllegalStateException("缺少调用方的数据权限");
        }
        return inv.permission().readSchemas();
    }

    // 一个 nacos 工具：审计文本用默认的参数 JSON（参数里没有配置内容）
    private record Tool(String name, String description, Map<String, Object> inputSchema, Body body)
            implements HubTool {

        @Override
        public String toolGroup() {
            return "nacos";
        }

        @Override
        public ToolResult call(ToolInvocation inv) {
            return body.apply((NacosHandle) inv.handle(), inv.args(), readPrefixes(inv));
        }
    }
}
