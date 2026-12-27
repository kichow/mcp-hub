package com.mcphub.server.admin;

import com.mcphub.core.GuardDefaults;
import com.mcphub.server.HubProperties;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 平台护栏默认值，管理端在数据源表单里把它作为各覆盖项的默认值显示。
 */
@RestController
@RequestMapping("/admin/api/guard")
public class GuardController {

    /**
     * 平台护栏默认值，取自 hub.guard.*；不含脱敏规则和 Redis 读取上限。
     */
    public record GuardDefaultsView(int defaultRows, int maxRows, int sqlTimeoutSeconds, int redisTimeoutSeconds,
                                    long fullScanThreshold, int maxElements, int maxValueChars, int maxResultBytes,
                                    int maxAffectedRows) {
    }

    private final HubProperties props;

    public GuardController(HubProperties props) {
        this.props = props;
    }

    @GetMapping("/defaults")
    GuardDefaultsView defaults() {
        GuardDefaults d = props.guard();
        return new GuardDefaultsView(d.defaultRows(), d.maxRows(), d.sqlTimeoutSeconds(), d.redisTimeoutSeconds(),
                d.fullScanThreshold(), d.maxElements(), d.maxValueChars(), d.maxResultBytes(), d.maxAffectedRows());
    }
}
