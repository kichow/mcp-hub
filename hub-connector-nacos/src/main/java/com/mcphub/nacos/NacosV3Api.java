package com.mcphub.nacos;

import com.mcphub.core.ToolUserException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Nacos 3.x 的只读查询，用 /v3/admin 管理接口。
 */
final class NacosV3Api implements NacosApi {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    // 服务列表按分组精确过滤时每次取的条数
    private static final int SERVICE_BATCH = 500;

    // 服务列表最多翻这么多批（共 1 万个服务）
    private static final int MAX_SERVICE_BATCHES = 20;

    // 3.x 配置不存在的业务码
    private static final int CONFIG_NOT_FOUND = 20004;

    private final NacosHttp http;
    // 命名空间 ID，null 表示默认命名空间（不发送该参数）
    private final String namespace;

    NacosV3Api(NacosHttp http, String namespace) {
        this.http = http;
        this.namespace = namespace == null || namespace.isEmpty() ? null : namespace;
    }

    /**
     * 3.x 的模糊查询把 _ 转义后再交给 LIKE。只在 3.3.1 上实测和核对过字节码，3.0 到 3.2 没有核实。
     */
    @Override
    public boolean likeUnderscoreLiteral() {
        return true;
    }

    @Override
    public PageResult<ConfigItem> listConfigs(String dataIdLike, String group, int page, int size) {
        // 一次工具调用内的所有请求共用一个总时限
        return http.within(() -> queryListConfigs(dataIdLike, group, page, size));
    }

    private PageResult<ConfigItem> queryListConfigs(String dataIdLike, String group, int page, int size) {
        // 不带 dataId 条件时用精确查询，分组按等值匹配；带条件时用模糊查询，前后补通配符
        boolean blur = dataIdLike != null;
        JsonNode data = data(http.json("/v3/admin/cs/config/list", NacosHttp.query(
                "pageNo", String.valueOf(page),
                "pageSize", String.valueOf(size),
                "namespaceId", namespace,
                "dataId", blur ? NacosSupport.likePattern(dataIdLike) : "",
                "groupName", group == null ? "" : group,
                "search", blur ? "blur" : "accurate"), Set.of("content")));
        List<ConfigItem> items = new ArrayList<>();
        for (JsonNode n : data.path("pageItems")) {
            long modified = n.path("modifyTime").asLong(0);
            items.add(new ConfigItem(NacosSupport.str(n, "dataId"), NacosSupport.str(n, "groupName"),
                    NacosSupport.str(n, "type"), modified > 0 ? Instant.ofEpochMilli(modified).toString() : null));
        }
        return new PageResult<>(items, data.path("totalCount").asLong(0), page, size);
    }

    @Override
    public Optional<ConfigContent> getConfig(String dataId, String group) {
        // 一次工具调用内的所有请求共用一个总时限
        return http.within(() -> queryGetConfig(dataId, group));
    }

    private Optional<ConfigContent> queryGetConfig(String dataId, String group) {
        NacosHttp.Text t = http.text("/v3/admin/cs/config", NacosHttp.query(
                "dataId", dataId, "groupName", group, "namespaceId", namespace), NacosHttp.CONFIG_LIMIT);
        if (t.status() == 404 && businessCode(t.body()) == CONFIG_NOT_FOUND) {
            return Optional.empty();
        }
        if (t.status() != 200) {
            throw http.failure(t.status(), t.body());
        }
        if (!t.truncated()) {
            JsonNode data = data(MAPPER.readTree(t.body()));
            return Optional.of(new ConfigContent(dataId, group, NacosSupport.str(data, "type"),
                    NacosSupport.str(data, "content"), 0, false));
        }
        // 响应在 1 MB 处截断，JSON 不完整：从 content 的开头解码到截断处；类型字段排在内容后面，另查一次列表
        return Optional.of(new ConfigContent(dataId, group, typeOf(dataId, group), contentPrefix(t.body()), 0, true));
    }

    @Override
    public PageResult<ServiceItem> listServices(String group, int page, int size) {
        // 一次工具调用内的所有请求共用一个总时限
        return http.within(() -> queryListServices(group, page, size));
    }

    private PageResult<ServiceItem> queryListServices(String group, int page, int size) {
        // 3.x 的分组条件是模糊匹配，会带出名称相近的分组；取出全部候选后按分组精确过滤，再在本地分页
        List<ServiceItem> exact = new ArrayList<>();
        long fetched = 0;
        for (int batch = 1; ; batch++) {
            if (batch > MAX_SERVICE_BATCHES) {
                throw new ToolUserException("分组 " + group + " 及名称相近分组下的服务超过 "
                        + SERVICE_BATCH * MAX_SERVICE_BATCHES + " 个，暂不支持列出");
            }
            JsonNode data = data(http.json("/v3/admin/ns/service/list", NacosHttp.query(
                    "pageNo", String.valueOf(batch),
                    "pageSize", String.valueOf(SERVICE_BATCH),
                    "namespaceId", namespace,
                    "groupNameParam", group,
                    "serviceNameParam", ""), Set.of()));
            int got = 0;
            for (JsonNode n : data.path("pageItems")) {
                got++;
                if (group.equals(NacosSupport.str(n, "groupName"))) {
                    exact.add(new ServiceItem(NacosSupport.str(n, "name"), group));
                }
            }
            fetched += got;
            if (got < SERVICE_BATCH || fetched >= data.path("totalCount").asLong(0)) {
                break;
            }
        }
        int from = (int) Math.min((long) (page - 1) * size, exact.size());
        int to = (int) Math.min((long) from + size, exact.size());
        return new PageResult<>(List.copyOf(exact.subList(from, to)), exact.size(), page, size);
    }

    @Override
    public List<InstanceItem> listInstances(String service, String group) {
        // 一次工具调用内的所有请求共用一个总时限
        return http.within(() -> queryListInstances(service, group));
    }

    private List<InstanceItem> queryListInstances(String service, String group) {
        JsonNode root;
        try {
            root = http.json("/v3/admin/ns/instance/list", NacosHttp.query(
                    "serviceName", service, "groupName", group, "namespaceId", namespace, "healthyOnly", "false"),
                    Set.of());
        } catch (NacosHttp.StatusException e) {
            throw NacosSupport.notFoundOr(e, service, group);
        }
        List<InstanceItem> out = new ArrayList<>();
        for (JsonNode n : data(root)) {
            out.add(NacosSupport.instance(n, service, group));
        }
        return out;
    }

    // 3.x 的响应包在 {code, message, data} 里，code 不为 0 时按参数错误返回描述
    private JsonNode data(JsonNode root) {
        JsonNode code = root.get("code");
        if (code != null && code.canConvertToLong() && code.asLong() != 0) {
            throw http.failure(400, root.toString());
        }
        return root.path("data");
    }

    // 错误响应里的业务码，不是 JSON 时为 -1
    private static int businessCode(String body) {
        try {
            return MAPPER.readTree(body).path("code").asInt(-1);
        } catch (JacksonException e) {
            return -1;
        }
    }

    // 截断时用精确查询取配置类型
    private String typeOf(String dataId, String group) {
        JsonNode data = data(http.json("/v3/admin/cs/config/list", NacosHttp.query(
                "pageNo", "1", "pageSize", "1", "namespaceId", namespace,
                "dataId", dataId, "groupName", group, "search", "accurate"), Set.of("content")));
        for (JsonNode n : data.path("pageItems")) {
            if (dataId.equals(NacosSupport.str(n, "dataId")) && group.equals(NacosSupport.str(n, "groupName"))) {
                return NacosSupport.str(n, "type");
            }
        }
        return null;
    }

    /**
     * 从截断的配置详情 JSON 里取出 data.content 已读到的部分。
     *
     * @param json 截断的响应
     * @return 解码后的内容前缀
     */
    static String contentPrefix(String json) {
        try (JsonParser p = MAPPER.createParser(json)) {
            // 逐个记号找 data 对象下的 content；字符串值是惰性解析的，找到时还没读到它的结尾
            int depth = 0;
            boolean inData = false;
            String pending = null;
            for (JsonToken t = p.nextToken(); t != null; t = p.nextToken()) {
                switch (t) {
                    case START_OBJECT -> {
                        // 只关心根对象和 data 对象，更深的对象整个跳过
                        if (depth >= 2) {
                            p.skipChildren();
                        } else {
                            depth++;
                            inData = depth == 2 && "data".equals(pending);
                        }
                        pending = null;
                    }
                    case END_OBJECT -> {
                        depth--;
                        inData = false;
                    }
                    case PROPERTY_NAME -> pending = p.currentName();
                    case VALUE_STRING -> {
                        if (inData && depth == 2 && "content".equals(pending)) {
                            int quote = (int) p.currentTokenLocation().getCharOffset();
                            return unescapePrefix(json, quote + 1);
                        }
                        pending = null;
                    }
                    case START_ARRAY -> {
                        p.skipChildren();
                        pending = null;
                    }
                    default -> pending = null;
                }
            }
        } catch (JacksonException e) {
            // content 之前的部分就不完整，按无法解析处理
        }
        throw new IllegalStateException("Nacos 返回的配置详情无法解析");
    }

    // 解码 JSON 字符串从 from 开始的部分，遇到结束引号或不完整的转义时停止
    private static String unescapePrefix(String s, int from) {
        StringBuilder out = new StringBuilder();
        int i = from;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '"') {
                break;
            }
            if (c != '\\') {
                out.append(c);
                i++;
                continue;
            }
            if (i + 1 >= s.length()) {
                break;
            }
            char e = s.charAt(i + 1);
            if (e == 'u') {
                if (i + 6 > s.length()) {
                    break;
                }
                out.append((char) Integer.parseInt(s.substring(i + 2, i + 6), 16));
                i += 6;
                continue;
            }
            out.append(switch (e) {
                case 'n' -> '\n';
                case 'r' -> '\r';
                case 't' -> '\t';
                case 'b' -> '\b';
                case 'f' -> '\f';
                default -> e;
            });
            i += 2;
        }
        // 截断落在代理对中间时去掉孤立的高位代理
        int n = out.length();
        if (n > 0 && Character.isHighSurrogate(out.charAt(n - 1))) {
            out.setLength(n - 1);
        }
        return out.toString();
    }
}
