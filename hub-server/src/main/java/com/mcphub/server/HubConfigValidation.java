package com.mcphub.server;

import com.mcphub.core.GuardDefaults;
import com.mcphub.server.mcp.DispatchLimits;
import java.time.Duration;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;
import org.springframework.validation.Errors;
import org.springframework.validation.Validator;

/**
 * 平台配置的绑定时校验：Spring Boot 对所有 @ConfigurationProperties 使用名为 configurationPropertiesValidator 的校验器，
 * 违反约束时启动失败，失败信息里指明配置项。不引入 Bean Validation 依赖，效果等同于 @Validated 加约束注解。
 */
@Configuration(proxyBeanMethods = false)
public class HubConfigValidation {

    /** 数据源可覆盖的超时秒数上限，平台默认超时也不能超过它。 */
    public static final int MAX_TIMEOUT_SECONDS = 300;
    /** 数据源可覆盖的行数上限的最大值。 */
    public static final int MAX_ROWS_CAP = 10_000;
    /** Redis 读取上限的最大值 1 GB：再大平台内存本身就放不下，取值接近 Long.MAX_VALUE 时连接层上限的计算也会溢出。 */
    public static final long MAX_REDIS_READ_BYTES = 1024L * 1024 * 1024;
    // 驱动 socketTimeout 比语句超时多出的秒数（MySQL、达梦连接串里都是超时加 10 秒）
    private static final int SOCKET_MARGIN_SECONDS = 10;
    /** 一次调用最长耗时：预检和查询两段各自最长 300 秒加 socketTimeout 余量。 */
    public static final Duration LONGEST_CALL = Duration.ofSeconds(2L * (MAX_TIMEOUT_SECONDS + SOCKET_MARGIN_SECONDS));

    /**
     * 配置校验器；必须是静态 Bean，在配置绑定之前就可用。
     *
     * @return 校验器
     */
    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static Validator configurationPropertiesValidator() {
        return new HubValidator();
    }

    /**
     * 校验 HubProperties 和 DispatchLimits，其他配置类不处理。
     */
    static final class HubValidator implements Validator {

        @Override
        public boolean supports(Class<?> clazz) {
            return HubProperties.class.isAssignableFrom(clazz) || DispatchLimits.class.isAssignableFrom(clazz);
        }

        @Override
        public void validate(Object target, Errors errors) {
            if (target instanceof HubProperties p) {
                validate(p, errors);
            } else if (target instanceof DispatchLimits l && l.maxSqlChars() < 0) {
                reject(errors, "hub.guard.max-sql-chars 不能为负数（0 表示不限）");
            }
        }

        private static void validate(HubProperties p, Errors errors) {
            if (p.auditRetentionDays() < 1) {
                reject(errors, "hub.audit-retention-days 至少为 1");
            }
            if (!positive(p.refreshInterval())) {
                reject(errors, "hub.refresh-interval 必须大于 0");
            }
            // 句柄在调用开始时标记使用，空闲关闭和退役关闭都要等最长的一次调用结束
            if (p.idleTimeout() == null || p.idleTimeout().compareTo(LONGEST_CALL) < 0) {
                reject(errors, "hub.idle-timeout 不能小于 " + LONGEST_CALL.toSeconds()
                        + " 秒（预检和查询两段超时各 " + MAX_TIMEOUT_SECONDS + " 秒加驱动余量）");
            }
            if (p.retireGrace() == null || p.retireGrace().compareTo(LONGEST_CALL) < 0) {
                reject(errors, "hub.retire-grace 不能小于 " + LONGEST_CALL.toSeconds()
                        + " 秒（预检和查询两段超时各 " + MAX_TIMEOUT_SECONDS + " 秒加驱动余量）");
            }
            if (p.mcpMaxRequestSize() == null || p.mcpMaxRequestSize().toBytes() < 1) {
                reject(errors, "hub.mcp-max-request-size 必须大于 0");
            }
            GuardDefaults g = p.guard();
            if (g == null) {
                reject(errors, "缺少 hub.guard 配置");
                return;
            }
            range(errors, "hub.guard.sql-timeout-seconds", g.sqlTimeoutSeconds(), 1, MAX_TIMEOUT_SECONDS);
            range(errors, "hub.guard.redis-timeout-seconds", g.redisTimeoutSeconds(), 1, MAX_TIMEOUT_SECONDS);
            range(errors, "hub.guard.max-rows", g.maxRows(), 1, MAX_ROWS_CAP);
            range(errors, "hub.guard.default-rows", g.defaultRows(), 1, Math.max(1, g.maxRows()));
            range(errors, "hub.guard.full-scan-threshold", g.fullScanThreshold(), 1, Long.MAX_VALUE);
            range(errors, "hub.guard.max-affected-rows", g.maxAffectedRows(), 1, Integer.MAX_VALUE);
            range(errors, "hub.guard.max-elements", g.maxElements(), 1, Integer.MAX_VALUE);
            range(errors, "hub.guard.max-value-chars", g.maxValueChars(), 1, Integer.MAX_VALUE);
            range(errors, "hub.guard.max-result-bytes", g.maxResultBytes(), 1, Integer.MAX_VALUE);
            // 0 表示不限；负数以前会被当成不限，现在启动失败
            range(errors, "hub.guard.redis-max-read-bytes", g.redisMaxReadBytes(), 0, MAX_REDIS_READ_BYTES);
        }

        private static void range(Errors errors, String key, long v, long min, long max) {
            if (v < min || v > max) {
                reject(errors, key + " 必须在 " + min + " 到 " + max + " 之间，当前为 " + v);
            }
        }

        private static boolean positive(Duration d) {
            return d != null && !d.isNegative() && !d.isZero();
        }

        private static void reject(Errors errors, String message) {
            errors.reject("hub.invalid", message);
        }
    }
}
