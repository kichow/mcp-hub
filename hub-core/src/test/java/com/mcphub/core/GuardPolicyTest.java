package com.mcphub.core;

import static com.mcphub.core.PrecheckMode.OFF;
import static com.mcphub.core.PrecheckMode.REJECT;
import static com.mcphub.core.PrecheckMode.WARN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class GuardPolicyTest {

    // 与 application.yml 一致的默认脱敏规则；A3 起手机号规则也匹配 tel、telephone 这类列名
    static final List<MaskRule> RULES = List.of(
            new MaskRule(".*(phone|mobile).*|(.*_)?tel(_?[0-9]+)?(_?(no|num|number))?(_?[0-9]+)?", MaskStrategy.PHONE),
            new MaskRule(".*(id_?card|id_?no|identity|passport).*", MaskStrategy.ID_CARD),
            new MaskRule(".*e_?mail.*", MaskStrategy.EMAIL),
            new MaskRule(".*(password|passwd|pwd|secret|token).*", MaskStrategy.FULL));

    static final GuardDefaults D = new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024, RULES,
            8L * 1024 * 1024, null);

    @Test
    void prodDefaultsToReject() {
        assertEquals(REJECT, GuardPolicy.resolve(D, GuardOverrides.none(), Env.PROD, "sql").precheck());
    }

    @Test
    void nonProdDefaultsToOff() {
        assertEquals(OFF, GuardPolicy.resolve(D, GuardOverrides.none(), Env.PRE, "sql").precheck());
    }

    @Test
    void overridesWin() {
        var p = GuardPolicy.resolve(D, new GuardOverrides(50, 300, 3, WARN, 5000L, false, List.of()), Env.PROD, "sql");
        assertEquals(50, p.defaultRows());
        assertEquals(300, p.maxRows());
        assertEquals(3, p.timeoutSeconds());
        assertEquals(WARN, p.precheck());
        assertEquals(5000L, p.fullScanThreshold());
        assertFalse(p.masking());
    }

    @Test
    void maskingDefaultsToTrue() {
        assertTrue(GuardPolicy.resolve(D, GuardOverrides.none(), Env.DEV, "sql").masking());
    }

    @Test
    void timeoutDependsOnToolGroup() {
        assertEquals(10, GuardPolicy.resolve(D, GuardOverrides.none(), Env.DEV, "sql").timeoutSeconds());
        assertEquals(5, GuardPolicy.resolve(D, GuardOverrides.none(), Env.DEV, "redis").timeoutSeconds());
    }

    @Test
    void extraMaskRulesAppendToDefaults() {
        var extra = new MaskRule(".*addr.*", MaskStrategy.FULL);
        var p = GuardPolicy.resolve(D, new GuardOverrides(null, null, null, null, null, null, List.of(extra)), Env.DEV, "sql");
        assertEquals(5, p.maskRules().size());
        assertEquals(RULES.get(0), p.maskRules().get(0));
        assertEquals(extra, p.maskRules().get(4));
    }

    @Test
    void defaultRowsNeverExceedMaxRows() {
        var p = GuardPolicy.resolve(D, new GuardOverrides(2000, 1000, null, null, null, null, null), Env.DEV, "sql");
        assertEquals(1000, p.defaultRows());
    }

    @Test
    void passesThroughLimitsFromDefaults() {
        var p = GuardPolicy.resolve(D, GuardOverrides.none(), Env.DEV, "sql");
        assertEquals(1000, p.maxElements());
        assertEquals(2000, p.maxValueChars());
        assertEquals(256 * 1024, p.maxResultBytes());
        assertEquals(100000L, p.fullScanThreshold());
    }

    @Test
    void maxAffectedRowsDefaultsToOneThousand() {
        // 默认值没配置时取 1000，数据源不覆盖时沿用默认值
        assertEquals(1000, D.maxAffectedRows());
        assertEquals(1000, GuardPolicy.resolve(D, GuardOverrides.none(), Env.PROD, "sql").maxAffectedRows());
        assertEquals(1000, new GuardPolicy(200, 1000, 10, OFF, 100000L, 1000, 2000, 256 * 1024, true, List.of())
                .maxAffectedRows());
    }

    @Test
    void maxAffectedRowsFromDefaultsAndOverrides() {
        var d = new GuardDefaults(200, 1000, 10, 5, 100000L, 1000, 2000, 256 * 1024, RULES, 8L * 1024 * 1024, 500);
        assertEquals(500, GuardPolicy.resolve(d, GuardOverrides.none(), Env.DEV, "sql").maxAffectedRows());
        var o = new GuardOverrides(null, null, null, null, null, null, null, 20);
        assertEquals(20, GuardPolicy.resolve(d, o, Env.DEV, "sql").maxAffectedRows());
    }
}
