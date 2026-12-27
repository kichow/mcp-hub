package com.mcphub.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;

class HubToolTest {

    @Test
    void auditTextDefaultsToJson() {
        HubTool t = new HubTool() {
            public String name() { return "t"; }
            public String description() { return "d"; }
            public Map<String, Object> inputSchema() { return Map.of(); }
            public String toolGroup() { return null; }
            public ToolResult call(ToolInvocation inv) { return null; }
        };
        assertEquals("{\"sql\":\"SELECT 1\"}", t.auditText(Map.of("sql", "SELECT 1")));
        Object invalid = new Object() {
            public String getValue() { throw new IllegalStateException("无法序列化"); }
            @Override public String toString() { return "private-value"; }
        };
        assertEquals("审计摘要生成失败", t.auditText(Map.of("value", invalid)));
    }
}
