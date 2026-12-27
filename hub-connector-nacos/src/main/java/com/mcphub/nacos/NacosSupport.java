package com.mcphub.nacos;

import com.mcphub.core.ToolUserException;
import com.mcphub.nacos.NacosApi.InstanceItem;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * 2.x、3.x 查询共用的静态工具方法。
 */
final class NacosSupport {

    private NacosSupport() {
    }

    /**
     * 服务不存在时换成清晰提示，其他错误原样抛出。
     *
     * @param e       Nacos 返回的错误
     * @param service 服务名
     * @param group   分组
     * @return 待抛出的异常
     */
    static RuntimeException notFoundOr(NacosHttp.StatusException e, String service, String group) {
        if (e.status() == 404 && e.detail().toLowerCase(Locale.ROOT).contains("not found")) {
            return new ToolUserException("服务 " + service + "（分组 " + group + "）不存在");
        }
        return e;
    }

    /**
     * 模糊查询的 dataId 条件：调用方没写通配符时前后补 *。
     *
     * @param like 调用方给的条件
     * @return Nacos 模糊查询的条件
     */
    static String likePattern(String like) {
        return like.contains("*") ? like : "*" + like + "*";
    }

    /**
     * 实例 JSON 转成记录，2.x、3.x 的字段名相同；实例的 serviceName 必须是「分组@@服务名」。
     *
     * @param n       实例 JSON
     * @param service 所查服务名
     * @param group   所查分组
     * @return 实例
     * @throws IllegalStateException 实例不属于所查的服务和分组
     */
    static InstanceItem instance(JsonNode n, String service, String group) {
        if (!(group + "@@" + service).equals(str(n, "serviceName"))) {
            throw new IllegalStateException("Nacos 返回的实例与所查分组或服务名不一致，已拒绝返回");
        }
        Map<String, String> md = new LinkedHashMap<>();
        JsonNode m = n.path("metadata");
        for (Map.Entry<String, JsonNode> e : m.properties()) {
            JsonNode v = e.getValue();
            md.put(e.getKey(), v == null || v.isNull() ? null : v.isString() ? v.asString() : v.toString());
        }
        return new InstanceItem(str(n, "ip"), n.path("port").asInt(0), n.path("weight").asDouble(0),
                n.path("healthy").asBoolean(false), n.path("enabled").asBoolean(false),
                n.path("ephemeral").asBoolean(false), str(n, "clusterName"), md);
    }

    /**
     * 取字符串字段，缺失或为 null 时返回 null。
     *
     * @param n     JSON 对象
     * @param field 字段名
     * @return 字段值
     */
    static String str(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? null : v.asString();
    }
}
