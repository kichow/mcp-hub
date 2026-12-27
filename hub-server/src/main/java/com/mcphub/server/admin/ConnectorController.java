package com.mcphub.server.admin;

import com.mcphub.core.FieldSpec;
import com.mcphub.core.PrefixRule;
import com.mcphub.server.runtime.ConnectorRegistry;
import java.util.List;
import java.util.Set;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 连接器元数据，管理端据此渲染数据源表单。
 */
@RestController
@RequestMapping("/admin/api/connectors")
public class ConnectorController {

    /**
     * 连接器描述；notice 是连接器级提示，没有时为 null；guardOverrideKeys 是对该连接器生效的护栏覆盖项；
     * prefixTarget 是授权前缀作用的对象（key、dataId、topic 或 XXL-JOB 的 appName），不支持时为 null。
     */
    public record ConnectorView(String type, String displayName, String toolGroup, List<FieldSpec> fields,
                                String notice, Set<String> guardOverrideKeys, String prefixTarget, PrefixRule prefixRule,
                                boolean supportsWrite, boolean schemaCaseSensitive) {
    }

    private final ConnectorRegistry registry;

    public ConnectorController(ConnectorRegistry registry) {
        this.registry = registry;
    }

    @GetMapping
    List<ConnectorView> list() {
        return registry.all().stream()
                .map(c -> new ConnectorView(c.type(), c.displayName(), c.toolGroup(), c.configFields(), c.notice(),
                        c.guardOverrideKeys(), c.prefixTarget(), c.prefixRule(), c.supportsWrite(), c.schemaCaseSensitive()))
                .toList();
    }
}
