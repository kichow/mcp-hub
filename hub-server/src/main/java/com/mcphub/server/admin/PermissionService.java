package com.mcphub.server.admin;

import com.mcphub.core.Caller;
import com.mcphub.core.Connector;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.server.store.PermissionRepository;
import com.mcphub.server.store.PermissionRow;
import com.mcphub.server.store.SubjectType;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 计算调用方的有效数据权限：令牌关联了账号时取账号的权限，独立令牌取令牌自己的权限。
 * 每次都查库、不缓存，改权限或改关联在下一次调用立即生效。
 */
@Service
public class PermissionService {

    // 按语句和库判定权限的工具分组；其他分组（Redis、Nacos 等）只有「授权 / 不授权」
    private static final String SQL_GROUP = "sql";
    private static final DataPermission GRANTED_ONLY = DataPermission.grantedOnly();

    private final PermissionRepository permissions;
    // 连接器类型到工具分组
    private final Map<String, String> toolGroups = new HashMap<>();

    public PermissionService(PermissionRepository permissions, List<Connector> connectors) {
        this.permissions = permissions;
        connectors.forEach(c -> toolGroups.put(c.type(), c.toolGroup()));
    }

    /**
     * 调用方在数据源上的有效权限。
     *
     * @param caller 调用方
     * @param ds     数据源
     * @return 有效权限；没有权限行，或 SQL 数据源的行里没有任何语句（无效行）时为空。
     *         SQL 数据源按行里的语句和库，其余数据源有行即为只授权
     */
    public Optional<DataPermission> effective(Caller caller, DatasourceDef ds) {
        return permissions.find(subjectType(caller), subjectId(caller), ds.id()).flatMap(r -> toPermission(r, ds));
    }

    /**
     * 调用方在一批数据源上的有效权限，只查一次库，口径与 {@link #effective} 一致。
     *
     * @param caller      调用方
     * @param datasources 数据源
     * @return 数据源 ID 到有效权限，没有有效权限的数据源不在其中
     */
    public Map<Long, DataPermission> effectiveAll(Caller caller, Collection<DatasourceDef> datasources) {
        return effectiveFirst(caller, datasources, Integer.MAX_VALUE);
    }

    /** 按传入顺序换算有效权限。分页只需多取一个有效项来判断是否还有下一页。 */
    public Map<Long, DataPermission> effectiveFirst(Caller caller, Collection<DatasourceDef> datasources, int limit) {
        if (datasources.isEmpty() || limit <= 0) {
            return Map.of();
        }
        SubjectType type = subjectType(caller);
        long id = subjectId(caller);
        // 少量候选只查对应 ID，大目录仍保持一次读库，不按候选分批往返。
        var grants = datasources.size() <= 100
                ? permissions.listFor(type, id, datasources.stream().map(DatasourceDef::id).toList())
                : permissions.list(type, id);
        Map<Long, PermissionRow> rows = new HashMap<>();
        grants.forEach(r -> rows.put(r.datasourceId(), r));
        Map<Long, DataPermission> out = new HashMap<>();
        for (DatasourceDef ds : datasources) {
            PermissionRow r = rows.get(ds.id());
            if (r != null) {
                toPermission(r, ds).ifPresent(p -> out.put(ds.id(), p));
                if (out.size() == limit) {
                    break;
                }
            }
        }
        return out;
    }

    // 权限行换算成有效权限：SQL 数据源至少要有一种语句，否则按无效行处理；其余数据源有行即为授权，
    // 按名字前缀授权的连接器从 readSchemas 读取有效范围。
    private Optional<DataPermission> toPermission(PermissionRow r, DatasourceDef ds) {
        if (!SQL_GROUP.equals(toolGroups.get(ds.type()))) {
            return Optional.of(r.readSchemas().isEmpty() ? GRANTED_ONLY
                    : new DataPermission(Set.of(), r.readSchemas(), Set.of(), false));
        }
        if (r.statements().isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new DataPermission(r.statements(), r.readSchemas(), r.writeSchemas(),
                r.allowUnconditional(), r.readSystemSchemas()));
    }

    /**
     * 调用方在某个数据源上是否有权限行，查询与 {@link #effective} 等价；数据源不存在时也用它查一次库，
     * 未授权和不存在的响应耗时没有可测的差别。
     *
     * @param caller       调用方
     * @param datasourceId 数据源 ID
     * @return 有权限行时为 true
     */
    public boolean granted(Caller caller, long datasourceId) {
        return permissions.find(subjectType(caller), subjectId(caller), datasourceId).isPresent();
    }

    // 关联了账号的令牌用账号主体，否则用令牌主体
    private static SubjectType subjectType(Caller caller) {
        return caller.adminId() != null ? SubjectType.ADMIN : SubjectType.TOKEN;
    }

    private static long subjectId(Caller caller) {
        return caller.adminId() != null ? caller.adminId() : caller.tokenId();
    }
}
