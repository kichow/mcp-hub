package com.mcphub.server.support;

import com.mcphub.core.DataPermission;
import com.mcphub.server.store.PermissionRepository;
import com.mcphub.server.store.PermissionRow;
import com.mcphub.server.store.SubjectType;
import java.util.Set;

/**
 * 测试里给独立令牌整体授权：每个数据源一行只读权限，不限库。
 */
public final class ReadGrants {

    private ReadGrants() {
    }

    /**
     * 把令牌的权限整体替换成这些数据源上的只读权限。
     *
     * @param permissions   权限表
     * @param tokenId       令牌主键
     * @param datasourceIds 数据源主键
     */
    public static void replace(PermissionRepository permissions, long tokenId, Set<Long> datasourceIds) {
        permissions.replaceAll(SubjectType.TOKEN, tokenId, datasourceIds.stream()
                .map(id -> new PermissionRow(SubjectType.TOKEN, tokenId, id, DataPermission.READ_STATEMENTS,
                        Set.of(), Set.of(), false))
                .toList());
    }
}
