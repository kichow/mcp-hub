package com.mcphub.clickhouse;

import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.core.GuardPolicy;
import com.mcphub.core.MaskRule;
import com.mcphub.core.MaskStrategy;
import com.mcphub.core.PrecheckMode;
import com.mcphub.jdbc.SqlAccess;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class ClickHouseTestSupport {

    static final GuardPolicy POLICY = new GuardPolicy(3, 8, 5, PrecheckMode.REJECT, 1, 100, 128, 32768, true,
            List.of(new MaskRule("email", MaskStrategy.EMAIL), new MaskRule("token", MaskStrategy.FULL)));
    static final DataPermission SALES = new DataPermission(DataPermission.READ_STATEMENTS, Set.of("Sales"),
            Set.of(), false);
    static final SqlAccess ACCESS = new SqlAccess(SALES, false);

    private ClickHouseTestSupport() {
    }

    static DatasourceDef def(Map<String, String> config, String password) {
        return new DatasourceDef(44, "ck_it", "ClickHouse 测试", "clickhouse", Env.TEST, null, config,
                Map.of("password", password), GuardOverrides.none(), true, false, 1);
    }
}
