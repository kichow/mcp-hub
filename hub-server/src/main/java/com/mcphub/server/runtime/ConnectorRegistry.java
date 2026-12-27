package com.mcphub.server.runtime;

import com.mcphub.core.Connector;
import com.mcphub.core.HubTool;
import com.mcphub.core.ToolProvider;
import com.mcphub.server.mcp.ListDatasourcesTool;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * 汇总容器里的连接器和工具：按类型查连接器，按名称查工具。
 */
@Component
public class ConnectorRegistry {

    private final Map<String, Connector> connectors = new LinkedHashMap<>();
    private final Map<String, HubTool> tools = new LinkedHashMap<>();

    /**
     * 收集连接器和工具，类型或工具名重复时启动失败。
     *
     * @param connectors      容器里的全部连接器
     * @param providers       容器里的全部工具提供者
     * @param listDatasources 平台自带的 list_datasources 工具
     */
    public ConnectorRegistry(List<Connector> connectors, List<ToolProvider> providers,
                             ListDatasourcesTool listDatasources) {
        // 连接器类型是数据源找连接器的依据，不能重复
        for (Connector c : connectors) {
            if (this.connectors.putIfAbsent(c.type(), c) != null) {
                throw new IllegalStateException("连接器类型重复: " + c.type());
            }
        }
        // list_datasources 排在最前，其后是各连接器模块的工具
        List<HubTool> all = new ArrayList<>();
        all.add(listDatasources);
        providers.forEach(p -> all.addAll(p.tools()));
        // 工具名是客户端调用的依据，不能重复
        for (HubTool t : all) {
            if (tools.putIfAbsent(t.name(), t) != null) {
                throw new IllegalStateException("工具名重复: " + t.name());
            }
        }
    }

    /**
     * 按类型查连接器。
     *
     * @param type 连接器类型，如 mysql
     * @return 连接器，未注册时为空
     */
    public Optional<Connector> find(String type) {
        return Optional.ofNullable(connectors.get(type));
    }

    /**
     * 全部连接器。
     *
     * @return 连接器列表，按注册顺序
     */
    public List<Connector> all() {
        return List.copyOf(connectors.values());
    }

    /**
     * 全部对外暴露的工具。
     *
     * @return 工具列表，list_datasources 在最前
     */
    public List<HubTool> tools() {
        return List.copyOf(tools.values());
    }

    /**
     * 按名称查工具。
     *
     * @param name 工具名
     * @return 工具，不存在时为空
     */
    public Optional<HubTool> tool(String name) {
        return Optional.ofNullable(tools.get(name));
    }
}
