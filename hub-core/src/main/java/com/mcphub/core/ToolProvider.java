package com.mcphub.core;

import java.util.List;

/**
 * 工具提供者，每个连接器模块通过它向平台注册工具。
 */
public interface ToolProvider {

    /**
     * 提供的工具列表。
     *
     * @return 工具列表
     */
    List<HubTool> tools();
}
