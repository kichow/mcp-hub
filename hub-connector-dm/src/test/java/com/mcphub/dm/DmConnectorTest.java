package com.mcphub.dm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.FieldSpec;
import com.mcphub.core.FieldType;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class DmConnectorTest {

    private final DmConnector connector = new DmConnector();

    private Map<String, FieldSpec> fields() {
        return connector.configFields().stream().collect(Collectors.toMap(FieldSpec::key, Function.identity()));
    }

    @Test
    void a18StartupWarmUpMakesTheFirstCheckFast() throws Exception {
        // 各在新开的 JVM 里测：不预热时第一次检查要加载解析器，自动配置预热过后只剩解析本身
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
    void guardOverridesWithoutPrecheckItems() {
        // 达梦不做执行计划预检，执行前检查和只在预检里用到的全表扫描阈值不生效
        assertEquals(java.util.List.of("defaultRows", "maxRows", "timeoutSeconds", "masking", "extraMaskRules"),
                java.util.List.copyOf(connector.guardOverrideKeys()));
    }

    @Test
    void identity() {
        assertEquals("dm", connector.type());
        assertEquals("达梦", connector.displayName());
        assertEquals("sql", connector.toolGroup());
        assertEquals("达梦数据源不做执行计划预检，请使用只读账号并控制超时", connector.notice());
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

    @Test
    void fieldShapes() {
        Map<String, FieldSpec> f = fields();
        assertEquals(Set.of("host", "port", "defaultSchema", "allowedSchemas", "username", "password", "jdbcParams"),
                f.keySet());
        assertTrue(f.get("host").required());
        assertTrue(f.get("username").required());
        // 没有默认模式时会话落在账号自己的模式上，不写模式名的表会绕过模式范围校验
        assertTrue(f.get("defaultSchema").required());
        assertEquals(FieldType.INT, f.get("port").type());
        assertEquals("5236", f.get("port").defaultValue());
        assertEquals(FieldType.LIST, f.get("allowedSchemas").type());
        assertEquals(Set.of("password"), f.values().stream().filter(FieldSpec::secret).map(FieldSpec::key)
                .collect(Collectors.toSet()));
        assertEquals("请使用只读数据库账号", f.get("username").hint());
    }
}
