package com.mcphub.server;

import static org.assertj.core.api.Assertions.assertThat;

import com.mcphub.server.mcp.DispatchLimits;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * C11：平台配置在绑定时校验，违反约束启动失败并指明配置项。
 */
class HubConfigValidationTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({HubProperties.class, DispatchLimits.class})
    @Import(HubConfigValidation.class)
    static class Config {
    }

    // 加载 application.yml 的默认值，再按用例覆盖
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(Config.class);

    private void assertFails(String property, String hint) {
        runner.withPropertyValues(property).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(rootMessage(ctx.getStartupFailure())).contains(hint);
        });
    }

    private static String rootMessage(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable x = t; x != null; x = x.getCause()) {
            sb.append(x.getMessage()).append('\n');
        }
        return sb.toString();
    }

    @Test
    void c11DefaultsAreValid() {
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            HubProperties p = ctx.getBean(HubProperties.class);
            // 预检和查询两段各最长 300 秒，再加驱动 socketTimeout 多出的各 10 秒和余量
            assertThat(p.retireGrace().toSeconds()).isGreaterThanOrEqualTo(620);
            assertThat(p.idleTimeout().toSeconds()).isGreaterThanOrEqualTo(620);
        });
    }

    @Test
    void c11RetentionAtLeastOneDay() {
        assertFails("hub.audit-retention-days=0", "hub.audit-retention-days");
    }

    @Test
    void c11GraceAndIdleCoverLongestCall() {
        assertFails("hub.retire-grace=330s", "hub.retire-grace");
        assertFails("hub.idle-timeout=10m", "hub.idle-timeout");
    }

    @Test
    void c11GuardBounds() {
        assertFails("hub.guard.sql-timeout-seconds=301", "hub.guard.sql-timeout-seconds");
        assertFails("hub.guard.redis-timeout-seconds=0", "hub.guard.redis-timeout-seconds");
        assertFails("hub.guard.default-rows=2000", "hub.guard.default-rows");
        assertFails("hub.guard.max-rows=20000", "hub.guard.max-rows");
        assertFails("hub.guard.max-value-chars=0", "hub.guard.max-value-chars");
        assertFails("hub.guard.max-affected-rows=0", "hub.guard.max-affected-rows");
        assertFails("hub.guard.max-sql-chars=-1", "hub.guard.max-sql-chars");
        assertFails("hub.refresh-interval=0s", "hub.refresh-interval");
        assertFails("hub.mcp-max-request-size=0B", "hub.mcp-max-request-size");
    }

    @Test
    void maxAffectedRowsIsBoundFromConfig() {
        runner.withPropertyValues("hub.guard.max-affected-rows=500").run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx.getBean(HubProperties.class).guard().maxAffectedRows()).isEqualTo(500);
        });
    }

    @Test
    void m2RedisMaxReadBytesRejectsNegative() {
        // 负数以前会被当成不限
        assertFails("hub.guard.redis-max-read-bytes=-1", "hub.guard.redis-max-read-bytes 必须在 0 到 1073741824 之间");
    }

    @Test
    void m2RedisMaxReadBytesRejectsHugeValues() {
        // 接近 Long.MAX_VALUE 时连接层上限的加法会溢出，兜底失效
        assertFails("hub.guard.redis-max-read-bytes=" + Long.MAX_VALUE, "hub.guard.redis-max-read-bytes");
        assertFails("hub.guard.redis-max-read-bytes=1073741825", "hub.guard.redis-max-read-bytes");
        // 0（不限）和上限本身可以
        runner.withPropertyValues("hub.guard.redis-max-read-bytes=0").run(ctx -> assertThat(ctx).hasNotFailed());
        runner.withPropertyValues("hub.guard.redis-max-read-bytes=1073741824").run(ctx -> assertThat(ctx).hasNotFailed());
    }

    @Test
    void c11ValidatorIsInfrastructureBean() {
        // 基础设施角色的 Bean 不参与普通后处理器检查，启动时不再打出「不适用全部 BeanPostProcessor」的 WARN
        runner.run(ctx -> assertThat(ctx.getBeanFactory().getBeanDefinition("configurationPropertiesValidator")
                .getRole()).isEqualTo(org.springframework.beans.factory.config.BeanDefinition.ROLE_INFRASTRUCTURE));
    }
}
