package com.mcphub.server.admin;

import com.mcphub.core.HubTool;
import com.mcphub.server.runtime.ConnectorRegistry;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 已注册的工具名，管理端审计页据此生成工具筛选项。
 */
@RestController
@RequestMapping("/admin/api/tools")
public class ToolController {

    private final ConnectorRegistry registry;

    public ToolController(ConnectorRegistry registry) {
        this.registry = registry;
    }

    // 按注册顺序返回，list_datasources 在最前
    @GetMapping
    List<String> list() {
        return registry.tools().stream().map(HubTool::name).toList();
    }
}
