package com.mcphub.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class McpProtocolEnvironmentPostProcessorTest {

    private final McpProtocolEnvironmentPostProcessor processor = new McpProtocolEnvironmentPostProcessor();

    @Test
    void allowedValuesAreNormalizedToUpperCase() {
        assertEquals("MODERN", McpProtocolEnvironmentPostProcessor.normalize("MODERN"));
        assertEquals("MODERN", McpProtocolEnvironmentPostProcessor.normalize("modern"));
        assertEquals("STATELESS", McpProtocolEnvironmentPostProcessor.normalize(" Stateless "));
    }

    @Test
    void otherValuesFailWithClearMessage() {
        for (String bad : List.of("SSE", "STREAMABLE", "sync", "", "  ")) {
            var e = assertThrows(IllegalStateException.class, () -> McpProtocolEnvironmentPostProcessor.normalize(bad));
            assertTrue(e.getMessage().contains("HUB_MCP_PROTOCOL"), e.getMessage());
            assertTrue(e.getMessage().contains("MODERN 或 STATELESS"), e.getMessage());
        }
    }

    @Test
    void environmentGetsNormalizedValue() {
        MockEnvironment env = new MockEnvironment().withProperty(McpProtocolEnvironmentPostProcessor.PROTOCOL_PROP,
                "stateless");
        processor.postProcessEnvironment(env, null);
        assertEquals("STATELESS", env.getProperty(McpProtocolEnvironmentPostProcessor.PROTOCOL_PROP));
    }

    @Test
    void invalidValueFailsStartup() {
        MockEnvironment env = new MockEnvironment().withProperty(McpProtocolEnvironmentPostProcessor.PROTOCOL_PROP,
                "SSE");
        assertThrows(IllegalStateException.class, () -> processor.postProcessEnvironment(env, null));
    }

    @Test
    void missingValueIsLeftAlone() {
        MockEnvironment env = new MockEnvironment();
        processor.postProcessEnvironment(env, null);
        assertNull(env.getProperty(McpProtocolEnvironmentPostProcessor.PROTOCOL_PROP));
    }
}
