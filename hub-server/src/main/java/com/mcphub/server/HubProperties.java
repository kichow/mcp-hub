package com.mcphub.server;

import com.mcphub.core.GuardDefaults;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.util.unit.DataSize;
import org.springframework.validation.annotation.Validated;

/**
 * 平台配置，绑定 hub.*，默认值见 application.yml；约束由 {@link HubConfigValidation} 在绑定时校验。
 *
 * @param guard              护栏默认值
 * @param refreshInterval    运行时刷新间隔
 * @param idleTimeout        句柄空闲关闭时间
 * @param retireGrace        配置变更后旧句柄延迟关闭时间
 * @param auditRetentionDays 审计保留天数
 * @param mcpMaxRequestSize  /mcp 请求体上限，超过返回 413
 */
@ConfigurationProperties("hub")
@Validated
public record HubProperties(GuardDefaults guard, Duration refreshInterval, Duration idleTimeout,
                            Duration retireGrace, int auditRetentionDays,
                            @DefaultValue("2MB") DataSize mcpMaxRequestSize) {
}
