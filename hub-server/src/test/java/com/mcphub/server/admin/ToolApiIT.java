package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.HubTool;
import com.mcphub.server.runtime.ConnectorRegistry;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JsonNode;

class ToolApiIT extends AdminApiTestBase {

    @Autowired
    ConnectorRegistry registry;

    @Test
    void listsRegisteredToolNamesInRegistryOrder() {
        // 只读接口，不带防跨站请求头也能访问
        Resp r = raw(HttpMethod.GET, "/admin/api/tools", adminCookie, null);
        assertEquals(200, r.status(), r.body());
        List<String> names = json(r).valueStream().map(JsonNode::asString).toList();
        assertEquals(registry.tools().stream().map(HubTool::name).toList(), names);
        assertEquals("list_datasources", names.getFirst());
        assertTrue(names.contains("sql_query"), names.toString());
        // 连接器模块的工具经自动配置注册，审计筛选下拉框同样取这份列表
        assertTrue(names.containsAll(List.of("nacos_list_configs", "nacos_get_config", "nacos_list_services",
                "nacos_list_instances")), names.toString());
        assertTrue(names.containsAll(List.of("loki_labels", "loki_label_values", "loki_series", "loki_index_stats",
                "loki_query_range", "loki_query")), names.toString());
        assertTrue(names.containsAll(List.of("kafka_list_topics", "kafka_describe_topic", "kafka_list_consumer_groups",
                "kafka_consumer_group_lag", "kafka_read_messages")), names.toString());
        assertTrue(names.containsAll(List.of("prometheus_query", "prometheus_query_range", "prometheus_labels",
                "prometheus_label_values", "prometheus_series", "prometheus_alerts", "prometheus_targets")), names.toString());
        assertTrue(names.containsAll(List.of("rocketmq_list_topics", "rocketmq_describe_topic",
                "rocketmq_list_consumer_groups", "rocketmq_consumer_group_lag", "rocketmq_query_messages")), names.toString());
        assertTrue(names.containsAll(List.of("trace_search", "trace_get", "trace_list_services", "trace_slow_queries",
                "trace_errors")), names.toString());
        assertEquals(List.of("xxljob_list_executors", "xxljob_list_jobs", "xxljob_get_job", "xxljob_list_logs",
                        "xxljob_get_log", "xxljob_failed_jobs"),
                names.stream().filter(name -> name.startsWith("xxljob_")).toList());
    }

    @Test
    void requiresLogin() {
        assertEquals(401, raw(HttpMethod.GET, "/admin/api/tools", null, null).status());
    }
}
