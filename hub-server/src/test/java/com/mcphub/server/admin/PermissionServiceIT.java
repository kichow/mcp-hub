package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Caller;
import com.mcphub.core.DataPermission;
import com.mcphub.core.DatasourceDef;
import com.mcphub.core.Env;
import com.mcphub.core.GuardOverrides;
import com.mcphub.server.store.AdminRepository;
import com.mcphub.server.store.PermissionRepository;
import com.mcphub.server.store.PermissionRow;
import com.mcphub.server.store.SubjectType;
import com.mcphub.server.store.TokenRepository;
import com.mcphub.server.support.MySqlTestBase;
import com.mcphub.server.token.IssuedToken;
import com.mcphub.server.token.TokenService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * 有效权限：关联账号的令牌用账号的权限，独立令牌用自己的权限；没有行就没有权限。
 */
class PermissionServiceIT extends MySqlTestBase {

    @Autowired
    PermissionService service;

    @Autowired
    PermissionRepository permissions;

    @Autowired
    TokenService tokenService;

    @Autowired
    TokenRepository tokens;

    @Autowired
    AdminRepository admins;

    private final List<Long> tokenIds = new ArrayList<>();
    private final List<Long> adminIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        // 共用一个库，只删本测试建的令牌、账号和它们的权限行
        tokenIds.forEach(id -> {
            permissions.deleteAll(SubjectType.TOKEN, id);
            jdbc.sql("DELETE FROM hub_token WHERE id = ?").param(id).update();
        });
        adminIds.forEach(id -> {
            permissions.deleteAll(SubjectType.ADMIN, id);
            jdbc.sql("DELETE FROM hub_admin WHERE id = ?").param(id).update();
        });
    }

    private IssuedToken token() {
        IssuedToken t = tokenService.issue("perm-" + UUID.randomUUID(), null, null);
        tokenIds.add(t.id());
        return t;
    }

    private long admin() {
        long id = admins.insert("perm" + UUID.randomUUID().toString().substring(0, 8), "hash");
        adminIds.add(id);
        return id;
    }

    private Caller caller(IssuedToken t) {
        return tokenService.authenticate(t.rawToken()).orElseThrow();
    }

    private static DatasourceDef ds(String type) {
        long id = ThreadLocalRandom.current().nextLong(1_000_000_000L, 2_000_000_000L);
        return new DatasourceDef(id, "perm-" + id, "权限测试", type, Env.TEST, null, Map.of(), Map.of(),
                GuardOverrides.none(), true, false, 1);
    }

    private void grant(SubjectType t, long id, DatasourceDef ds, Set<String> statements, Set<String> read,
                       Set<String> write) {
        List<PermissionRow> rows = new ArrayList<>(permissions.list(t, id));
        rows.add(new PermissionRow(t, id, ds.id(), statements, read, write, false));
        permissions.replaceAll(t, id, rows);
    }

    @Test
    void accountPermissionInheritedByTokens() {
        long account = admin();
        DatasourceDef ds = ds("mysql");
        grant(SubjectType.ADMIN, account, ds, Set.of("SELECT"), Set.of("shop"), Set.of());
        IssuedToken a = token();
        IssuedToken b = token();
        tokens.setAdmin(a.id(), account);
        tokens.setAdmin(b.id(), account);
        DataPermission expected = new DataPermission(Set.of("SELECT"), Set.of("shop"), Set.of(), false);
        for (IssuedToken t : List.of(a, b)) {
            Caller c = caller(t);
            assertEquals(account, c.adminId());
            assertEquals(Optional.of(expected), service.effective(c, ds));
            assertTrue(service.granted(c, ds.id()));
        }
    }

    @Test
    void standaloneTokenUsesOwn() {
        long account = admin();
        DatasourceDef ds = ds("mysql");
        DatasourceDef other = ds("mysql");
        IssuedToken t = token();
        grant(SubjectType.TOKEN, t.id(), ds, Set.of("SELECT", "UPDATE"), Set.of(), Set.of("shop"));
        // 账号的权限与独立令牌无关
        grant(SubjectType.ADMIN, account, other, Set.of("SELECT"), Set.of(), Set.of());
        Caller c = caller(t);
        assertNull(c.adminId());
        assertEquals(Optional.of(new DataPermission(Set.of("SELECT", "UPDATE"), Set.of(), Set.of("shop"), false)),
                service.effective(c, ds));
        assertTrue(service.effective(c, other).isEmpty());
        assertTrue(service.granted(c, ds.id()));
    }

    @Test
    void linkingDropsTokenOwnRows() {
        long account = admin();
        DatasourceDef own = ds("mysql");
        DatasourceDef accounts = ds("mysql");
        IssuedToken t = token();
        grant(SubjectType.TOKEN, t.id(), own, Set.of("SELECT"), Set.of(), Set.of());
        grant(SubjectType.ADMIN, account, accounts, Set.of("SELECT", "SHOW"), Set.of(), Set.of());
        long before = permissions.version(SubjectType.TOKEN, t.id()).orElseThrow();
        tokens.setAdmin(t.id(), account);
        // 关联后令牌自己的行被删掉，版本号加一
        assertTrue(permissions.list(SubjectType.TOKEN, t.id()).isEmpty());
        assertEquals(before + 1, permissions.version(SubjectType.TOKEN, t.id()).orElseThrow());
        Caller c = caller(t);
        assertTrue(service.effective(c, own).isEmpty());
        assertEquals(Optional.of(new DataPermission(Set.of("SELECT", "SHOW"), Set.of(), Set.of(), false)),
                service.effective(c, accounts));
        // 关联了账号的令牌，即使 TOKEN 主体下又有行也不生效
        grant(SubjectType.TOKEN, t.id(), own, Set.of("SELECT"), Set.of(), Set.of());
        assertTrue(service.effective(caller(t), own).isEmpty());
        assertTrue(service.granted(caller(t), accounts.id()));
        assertFalse(service.granted(caller(t), own.id()));
    }

    @Test
    void noRowMeansNoAccess() {
        long account = admin();
        IssuedToken standalone = token();
        IssuedToken linked = token();
        tokens.setAdmin(linked.id(), account);
        DatasourceDef ds = ds("mysql");
        for (IssuedToken t : List.of(standalone, linked)) {
            assertTrue(service.effective(caller(t), ds).isEmpty());
            assertFalse(service.granted(caller(t), ds.id()));
        }
    }

    @Test
    void redisGrantedOnly() {
        IssuedToken t = token();
        DatasourceDef redis = ds("redis");
        DatasourceDef nacos = ds("nacos");
        grant(SubjectType.TOKEN, t.id(), redis, Set.of(), Set.of(), Set.of());
        grant(SubjectType.TOKEN, t.id(), nacos, Set.of(), Set.of(), Set.of());
        assertEquals(Optional.of(DataPermission.grantedOnly()), service.effective(caller(t), redis));
        assertEquals(Optional.of(DataPermission.grantedOnly()), service.effective(caller(t), nacos));
        assertTrue(service.effective(caller(t), ds("redis")).isEmpty());
    }

    @Test
    void sqlRowWithoutStatementsDenied() {
        IssuedToken t = token();
        DatasourceDef mysql = ds("mysql");
        DatasourceDef dm = ds("dm");
        // SQL 数据源的权限行至少要有一种语句，没有语句的行无效，按无权限处理
        grant(SubjectType.TOKEN, t.id(), mysql, Set.of(), Set.of(), Set.of());
        grant(SubjectType.TOKEN, t.id(), dm, Set.of(), Set.of("shop"), Set.of());
        assertTrue(service.effective(caller(t), mysql).isEmpty());
        assertTrue(service.effective(caller(t), dm).isEmpty());
        assertTrue(service.effectiveAll(caller(t), List.of(mysql, dm)).isEmpty());
    }

    @Test
    void effectivePageCountsOnlyValidGrantsInCatalogOrder() {
        IssuedToken t = token();
        DatasourceDef redis = ds("redis");
        DatasourceDef mysql = ds("mysql");
        DatasourceDef invalid = ds("mysql");
        DatasourceDef missing = ds("redis");
        grant(SubjectType.TOKEN, t.id(), mysql, Set.of("SELECT"), Set.of(), Set.of());
        grant(SubjectType.TOKEN, t.id(), redis, Set.of(), Set.of("foo"), Set.of());
        grant(SubjectType.TOKEN, t.id(), invalid, Set.of(), Set.of(), Set.of());
        var candidates = List.of(invalid, missing, mysql, redis);
        var first = service.effectiveFirst(caller(t), candidates, 1);
        assertEquals(Map.of(mysql.id(), service.effective(caller(t), mysql).orElseThrow()), first);
        assertEquals(service.effectiveAll(caller(t), candidates), service.effectiveFirst(caller(t), candidates, 2));
        assertTrue(service.effectiveFirst(caller(t), List.of(), 1).isEmpty());
    }

    @Test
    void effectiveAllMatchesEffective() {
        long account = admin();
        IssuedToken t = token();
        tokens.setAdmin(t.id(), account);
        DatasourceDef mysql = ds("mysql");
        DatasourceDef redis = ds("redis");
        DatasourceDef ungranted = ds("mysql");
        grant(SubjectType.ADMIN, account, mysql, Set.of("SELECT", "UPDATE"), Set.of(), Set.of("shop"));
        grant(SubjectType.ADMIN, account, redis, Set.of(), Set.of(), Set.of());
        Map<Long, DataPermission> all = service.effectiveAll(caller(t), List.of(mysql, redis, ungranted));
        assertEquals(Map.of(mysql.id(), service.effective(caller(t), mysql).orElseThrow(),
                redis.id(), DataPermission.grantedOnly()), all);
    }
}
