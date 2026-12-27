package com.mcphub.server.admin;

import com.mcphub.server.store.AdminRole;
import com.mcphub.server.store.AdminRow;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 按角色划分管理接口的唯一入口：哪些接口只有管理员能调用（由 {@link AdminAuthFilter} 统一拦成 403），
 * 以及成员只能看、只能管自己名下令牌时的数据范围（由各控制器据此过滤，别人的数据按不存在返回 404）。
 */
public final class RoleGuard {

    // 读请求：数据源的查看对成员开放
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS");
    // 不分请求方法、只有管理员能调用的接口：账号管理、权限配置、库名候选、令牌改关联
    private static final List<Pattern> ADMIN_ONLY = List.of(
            Pattern.compile("^/admin/api/admins(/.*)?$"),
            Pattern.compile("^/admin/api/permissions(/.*)?$"),
            Pattern.compile("^/admin/api/datasources/[^/]+/schemas$"),
            Pattern.compile("^/admin/api/tokens/[^/]+/admin$"));
    // 写请求只有管理员能调用的接口：数据源的新增、修改、启停、测试连接
    private static final Pattern DATASOURCES = Pattern.compile("^/admin/api/datasources(/.*)?$");

    private RoleGuard() {
    }

    /**
     * 接口是否只有管理员能调用。
     *
     * @param method 请求方法
     * @param path   规范化后的请求路径（已解码、小写、去掉末尾斜杠）
     * @return 只有管理员能调用时为 true
     */
    public static boolean adminOnly(String method, String path) {
        if (ADMIN_ONLY.stream().anyMatch(p -> p.matcher(path).matches())) {
            return true;
        }
        return DATASOURCES.matcher(path).matches() && !SAFE_METHODS.contains(method.toUpperCase(Locale.ROOT));
    }

    /**
     * 是否为管理员角色。
     *
     * @param account 当前账号
     * @return 管理员时为 true
     */
    public static boolean isAdmin(AdminRow account) {
        return account.role() == AdminRole.ADMIN;
    }

    /**
     * 令牌和审计的可见范围：管理员不限，成员只限关联到自己的令牌。
     *
     * @param account 当前账号
     * @return 管理员为 null（不限）；成员为自己的账号主键
     */
    public static Long ownerScope(AdminRow account) {
        return isAdmin(account) ? null : account.id();
    }

    /**
     * 令牌是否在当前账号的可见范围内。
     *
     * @param account      当前账号
     * @param tokenAdminId 令牌关联的账号，独立令牌为 null
     * @return 可见时为 true
     */
    public static boolean canSeeToken(AdminRow account, Long tokenAdminId) {
        Long scope = ownerScope(account);
        return scope == null || scope.equals(tokenAdminId);
    }
}
