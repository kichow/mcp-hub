package com.mcphub.mysql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.FieldSpec;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class MySqlConnectorTest {

    private final MySqlConnector connector = new MySqlConnector();

    @Test
    void a18StartupWarmUpMakesTheFirstCheckFast() throws Exception {
        // 各在新开的 JVM 里测：不预热时第一次检查要加载解析器（约 300 毫秒），自动配置预热过后只剩解析本身
        long cold = firstCheckMicros("cold");
        long warm = firstCheckMicros("auto");
        assertTrue(warm * 5 < cold, "cold=" + cold + "us warm=" + warm + "us");
    }

    // 在新开的 JVM 里跑 WarmUpProbe，返回第一次护栏检查的微秒数
    static long firstCheckMicros(String mode) throws Exception {
        String java = ProcessHandle.current().info().command().orElse("java");
        Process p = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                WarmUpProbe.class.getName(), mode).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes()).trim();
        p.waitFor();
        String[] lines = out.split("\\R");
        return Long.parseLong(lines[lines.length - 1].trim());
    }


    @Test
    void allGuardOverridesApply() {
        assertEquals(java.util.List.of("defaultRows", "maxRows", "timeoutSeconds", "precheck", "fullScanThreshold",
                        "maxAffectedRows", "masking", "extraMaskRules"),
                java.util.List.copyOf(connector.guardOverrideKeys()));
    }

    @Test
    void endpointFieldsAreExactlyAddressAndAccount() {
        // 少标一个，改了该字段后旧密码就会被带到新的地址
        assertEquals(Set.of("host", "port", "username", "jdbcParams"), connector.configFields().stream()
                .filter(FieldSpec::endpoint).map(FieldSpec::key).collect(Collectors.toSet()));
    }

    @Test
    void exposedFieldsAreExactlySchemaScope() {
        assertEquals(Set.of("defaultSchema", "allowedSchemas"), connector.configFields().stream()
                .filter(FieldSpec::exposed).map(FieldSpec::key).collect(Collectors.toSet()));
    }
}
