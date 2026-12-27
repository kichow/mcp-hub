package com.mcphub.server;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.mcphub.core.GuardDefaults;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import com.mcphub.server.support.MySqlTestBase;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * application.yml 绑定到 HubProperties 后的默认值与 Global Constraints 一致。
 */
class HubPropertiesIT extends MySqlTestBase {

    @Autowired
    HubProperties props;

    @Test
    void guardDefaultsMatchGlobalConstraints() {
        List<MaskRule> rules = List.of(
                // A3：手机号规则同时匹配 tel、user_tel、tel_no 这类列名（telephone 已被 phone 覆盖）
                new MaskRule(".*(phone|mobile).*|(.*_)?tel(_?[0-9]+)?(_?(no|num|number))?(_?[0-9]+)?", MaskStrategy.PHONE),
                new MaskRule(".*(id_?card|id_?no|identity|passport).*", MaskStrategy.ID_CARD),
                new MaskRule(".*e_?mail.*", MaskStrategy.EMAIL),
                new MaskRule(".*(password|passwd|pwd|secret|token).*", MaskStrategy.FULL));
        assertEquals(rules, props.guard().maskRules());
        assertEquals(new GuardDefaults(200, 1000, 10, 5, 100_000L, 1000, 2000, 256 * 1024, rules, 8L * 1024 * 1024,
                1000), props.guard());
    }

    @Test
    void runtimeDefaults() {
        assertEquals(Duration.ofSeconds(5), props.refreshInterval());
        // C11：不短于「预检 + 查询」两段各 300 秒加驱动 socketTimeout 各 10 秒
        assertEquals(Duration.ofMinutes(15), props.idleTimeout());
        assertEquals(Duration.ofSeconds(630), props.retireGrace());
        assertEquals(180, props.auditRetentionDays());
    }
}
