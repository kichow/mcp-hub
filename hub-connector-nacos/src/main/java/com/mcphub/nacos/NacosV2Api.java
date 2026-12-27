package com.mcphub.nacos;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * Nacos 2.x 的只读查询：配置用 v1 开放接口，服务用 v1 服务列表，实例用控制台 catalog 接口（含已下线实例）。
 */
final class NacosV2Api implements NacosApi {

    // catalog 实例接口每页条数
    private static final int INSTANCE_PAGE = 500;

    // 每个集群最多翻这么多页，防止异常数据导致无限翻页
    private static final int MAX_INSTANCE_PAGES = 20;

    private final NacosHttp http;
    // 命名空间 ID，空串表示默认命名空间
    private final String namespace;

    NacosV2Api(NacosHttp http, String namespace) {
        this.http = http;
        // 2.x 的默认命名空间在库里存为空串，按 public 查配置列表会是空的，所以 public 也按空串发送
        this.namespace = namespace == null || namespace.equals("public") ? "" : namespace;
    }

    @Override
    public PageResult<ConfigItem> listConfigs(String dataIdLike, String group, int page, int size) {
        // 一次工具调用内的所有请求共用一个总时限
        return http.within(() -> queryListConfigs(dataIdLike, group, page, size));
    }

    private PageResult<ConfigItem> queryListConfigs(String dataIdLike, String group, int page, int size) {
        // 不带 dataId 条件时用精确查询，分组按等值匹配；带条件时用模糊查询，前后补通配符
        boolean blur = dataIdLike != null;
        JsonNode root = http.json("/v1/cs/configs", NacosHttp.query(
                "search", blur ? "blur" : "accurate",
                "dataId", blur ? NacosSupport.likePattern(dataIdLike) : "",
                "group", group == null ? "" : group,
                "tenant", namespace,
                "pageNo", String.valueOf(page),
                "pageSize", String.valueOf(size)), Set.of("content"));
        List<ConfigItem> items = new ArrayList<>();
        for (JsonNode n : root.path("pageItems")) {
            items.add(new ConfigItem(NacosSupport.str(n, "dataId"), NacosSupport.str(n, "group"),
                    NacosSupport.str(n, "type"), null));
        }
        return new PageResult<>(items, root.path("totalCount").asLong(0), page, size);
    }

    @Override
    public Optional<ConfigContent> getConfig(String dataId, String group) {
        // 一次工具调用内的所有请求共用一个总时限
        return http.within(() -> queryGetConfig(dataId, group));
    }

    private Optional<ConfigContent> queryGetConfig(String dataId, String group) {
        NacosHttp.Text t = http.text("/v1/cs/configs", NacosHttp.query(
                "dataId", dataId, "group", group, "tenant", namespace), NacosHttp.CONFIG_LIMIT);
        if (t.status() == 200) {
            // 2.x 的配置类型放在响应头里
            String type = t.headers().firstValue("Config-Type").filter(s -> !s.isBlank()).orElse(null);
            return Optional.of(new ConfigContent(dataId, group, type, t.body(), 0, t.truncated()));
        }
        // 只认配置不存在的 404，接口路径不存在（版本或 contextPath 配错）也是 404，按错误处理
        if (t.status() == 404 && t.body().contains("config data not exist")) {
            return Optional.empty();
        }
        throw http.failure(t.status(), t.body());
    }

    @Override
    public PageResult<ServiceItem> listServices(String group, int page, int size) {
        // 一次工具调用内的所有请求共用一个总时限
        return http.within(() -> queryListServices(group, page, size));
    }

    private PageResult<ServiceItem> queryListServices(String group, int page, int size) {
        JsonNode root = http.json("/v1/ns/service/list", NacosHttp.query(
                "pageNo", String.valueOf(page),
                "pageSize", String.valueOf(size),
                "groupName", group,
                "namespaceId", namespace), Set.of());
        List<ServiceItem> items = new ArrayList<>();
        // 2.x 的服务列表只返回服务名，分组就是查询的分组
        for (JsonNode n : root.path("doms")) {
            items.add(new ServiceItem(n.asString(), group));
        }
        return new PageResult<>(items, root.path("count").asLong(0), page, size);
    }

    @Override
    public List<InstanceItem> listInstances(String service, String group) {
        // 一次工具调用内的所有请求共用一个总时限
        return http.within(() -> queryListInstances(service, group));
    }

    private List<InstanceItem> queryListInstances(String service, String group) {
        JsonNode svc;
        try {
            svc = http.json("/v1/ns/catalog/service", NacosHttp.query(
                    "serviceName", service, "groupName", group, "namespaceId", namespace), Set.of());
        } catch (NacosHttp.StatusException e) {
            throw NacosSupport.notFoundOr(e, service, group);
        }
        // 2.x 的 catalog 接口会从服务名的 group@@ 前缀取分组而忽略 groupName，返回的服务必须正是所查的那个
        JsonNode s = svc.path("service");
        if (!group.equals(NacosSupport.str(s, "groupName")) || !service.equals(NacosSupport.str(s, "name"))) {
            throw new IllegalStateException("Nacos 返回的服务与所查分组或服务名不一致，已拒绝返回");
        }
        List<InstanceItem> out = new ArrayList<>();
        // catalog 实例接口按集群分页查询
        for (JsonNode c : svc.path("clusters")) {
            String cluster = NacosSupport.str(c, "name");
            if (cluster == null) {
                continue;
            }
            for (int page = 1; page <= MAX_INSTANCE_PAGES; page++) {
                JsonNode r = http.json("/v1/ns/catalog/instances", NacosHttp.query(
                        "serviceName", service, "groupName", group, "namespaceId", namespace,
                        "clusterName", cluster, "pageNo", String.valueOf(page),
                        "pageSize", String.valueOf(INSTANCE_PAGE)), Set.of());
                int before = out.size();
                for (JsonNode n : r.path("list")) {
                    out.add(NacosSupport.instance(n, service, group));
                }
                // 本页不满或已取完时停止
                if (out.size() - before < INSTANCE_PAGE || (long) page * INSTANCE_PAGE >= r.path("count").asLong(0)) {
                    break;
                }
            }
        }
        return out;
    }
}
