package com.mcphub.core;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class DatasourceDefTest {

    final DatasourceDef def = new DatasourceDef(1, "c", "n", "mysql", Env.DEV, null,
            Map.of("host", "h"), Map.of("password", "p@ss"), GuardOverrides.none(), true, false, 1);

    @Test
    void toStringHidesSecretValues() {
        assertFalse(def.toString().contains("p@ss"));
        assertTrue(def.toString().contains("password"));
    }

    @Test
    void invocationToStringHidesSecretValues() {
        var inv = new ToolInvocation(new Caller(1, "u"), def, null, null, Map.of(), DataPermission.readOnly());
        assertFalse(inv.toString().contains("p@ss"));
    }
}
