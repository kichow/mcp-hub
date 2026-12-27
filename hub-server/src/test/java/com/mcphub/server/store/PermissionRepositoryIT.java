package com.mcphub.server.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.server.support.MySqlTestBase;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;

class PermissionRepositoryIT extends MySqlTestBase {

    private static final Set<String> READ = Set.of("SELECT", "SHOW", "DESCRIBE", "EXPLAIN");

    @Autowired
    PermissionRepository permissions;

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

    private long token() {
        String hash = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        long id = tokens.insert("perm-" + UUID.randomUUID(), "hub_perm0000", hash, null, null, null);
        tokenIds.add(id);
        return id;
    }

    private long admin() {
        long id = admins.insert("perm" + UUID.randomUUID().toString().substring(0, 8), "hash");
        adminIds.add(id);
        return id;
    }

    private static long dsId() {
        return ThreadLocalRandom.current().nextLong(1_000_000_000L, 2_000_000_000L);
    }

    private static PermissionRow row(SubjectType t, long id, long ds, Set<String> statements) {
        return new PermissionRow(t, id, ds, statements, Set.of(), Set.of(), false);
    }

    @Test
    void replaceAllReplacesWholeSet() {
        long token = token();
        long a = dsId();
        long b = dsId();
        long c = dsId();
        permissions.replaceAll(SubjectType.TOKEN, token, List.of(row(SubjectType.TOKEN, token, a, READ),
                row(SubjectType.TOKEN, token, b, READ)));
        assertEquals(Set.of(a, b), permissions.datasourceIds(SubjectType.TOKEN, token));
        permissions.replaceAll(SubjectType.TOKEN, token, List.of(row(SubjectType.TOKEN, token, b, READ),
                row(SubjectType.TOKEN, token, c, READ)));
        assertEquals(Set.of(b, c), permissions.datasourceIds(SubjectType.TOKEN, token));
        assertTrue(permissions.find(SubjectType.TOKEN, token, c).isPresent());
        assertFalse(permissions.find(SubjectType.TOKEN, token, a).isPresent());
        permissions.replaceAll(SubjectType.TOKEN, token, List.of());
        assertTrue(permissions.datasourceIds(SubjectType.TOKEN, token).isEmpty());
        assertTrue(permissions.list(SubjectType.TOKEN, token).isEmpty());
    }

    @Test
    void laterBatchFailureRollsBackDeleteAndEarlierInserts() {
        long token = token();
        long first = dsId();
        var saved = row(SubjectType.TOKEN, token, first, READ);
        permissions.replaceAll(SubjectType.TOKEN, token, List.of(saved));
        List<PermissionRow> replacement = new ArrayList<>();
        for (int i = 1; i <= 205; i++) {
            replacement.add(row(SubjectType.TOKEN, token, first + i, READ));
        }
        replacement.add(replacement.getFirst());
        assertThrows(DuplicateKeyException.class, () -> permissions.replaceAll(SubjectType.TOKEN, token, replacement));
        assertEquals(List.of(saved), permissions.list(SubjectType.TOKEN, token));
    }

    @Test
    void rowRoundTripsAllColumns() {
        long admin = admin();
        long ds = dsId();
        PermissionRow r = new PermissionRow(SubjectType.ADMIN, admin, ds, Set.of("SELECT", "UPDATE"),
                Set.of("shop", "log"), Set.of("shop"), true);
        permissions.replaceAll(SubjectType.ADMIN, admin, List.of(r));
        assertEquals(Optional.of(r), permissions.find(SubjectType.ADMIN, admin, ds));
        assertEquals(List.of(r), permissions.list(SubjectType.ADMIN, admin));
        // 主体类型不同，即使主键相同也互不影响
        assertTrue(permissions.find(SubjectType.TOKEN, admin, ds).isEmpty());
    }

    @Test
    void redisRowHasNoStatements() {
        long token = token();
        long ds = dsId();
        permissions.replaceAll(SubjectType.TOKEN, token, List.of(row(SubjectType.TOKEN, token, ds, Set.of())));
        PermissionRow r = permissions.find(SubjectType.TOKEN, token, ds).orElseThrow();
        assertTrue(r.statements().isEmpty());
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM hub_permission WHERE subject_type = 'TOKEN' AND subject_id = ? "
                + "AND statements IS NULL AND read_schemas IS NULL AND write_schemas IS NULL")
                .param(token).query(Integer.class).single());
    }

    @Test
    void storedValuesParsedStrictly() {
        long token = token();
        long ds = dsId();
        // 关键字大小写和空白、库名两端空白和空项都要规整
        jdbc.sql("INSERT INTO hub_permission (subject_type, subject_id, datasource_id, statements, read_schemas, "
                        + "write_schemas, allow_unconditional) VALUES ('TOKEN', ?, ?, ' select , Update,', ' shop ,, log ', 'shop ,', 1)")
                .params(token, ds).update();
        PermissionRow r = permissions.find(SubjectType.TOKEN, token, ds).orElseThrow();
        assertEquals(Set.of("SELECT", "UPDATE"), r.statements());
        assertEquals(Set.of("shop", "log"), r.readSchemas());
        assertEquals(Set.of("shop"), r.writeSchemas());
        assertTrue(r.allowUnconditional());
    }

    @Test
    void lowercaseSubjectTypeColumnStillRead() {
        long token = token();
        long ds = dsId();
        // 主体类型列按不区分大小写的排序规则比较，库里存成小写也会被查出来，按查询用的主体类型读，不解析列值
        jdbc.sql("INSERT INTO hub_permission (subject_type, subject_id, datasource_id, statements) "
                + "VALUES ('token', ?, ?, 'SELECT')").params(token, ds).update();
        PermissionRow r = permissions.find(SubjectType.TOKEN, token, ds).orElseThrow();
        assertEquals(SubjectType.TOKEN, r.subjectType());
        assertEquals(Set.of("SELECT"), r.statements());
        assertEquals(Set.of(ds), permissions.datasourceIds(SubjectType.TOKEN, token));
    }

    @Test
    void unknownStatementMakesRowInvalid() {
        long token = token();
        long bad = dsId();
        long good = dsId();
        jdbc.sql("INSERT INTO hub_permission (subject_type, subject_id, datasource_id, statements) "
                + "VALUES ('TOKEN', ?, ?, 'SELECT,DROP')").params(token, bad).update();
        jdbc.sql("INSERT INTO hub_permission (subject_type, subject_id, datasource_id, statements) "
                + "VALUES ('TOKEN', ?, ?, 'SELECT')").params(token, good).update();
        // 含未知关键字的行按无权限处理，不只是去掉未知的关键字
        assertTrue(permissions.find(SubjectType.TOKEN, token, bad).isEmpty());
        assertEquals(Set.of(good), permissions.datasourceIds(SubjectType.TOKEN, token));
        assertEquals(1, permissions.list(SubjectType.TOKEN, token).size());
    }

    @Test
    void replaceAllRejectsUnknownStatementOrOtherSubject() {
        long token = token();
        long ds = dsId();
        assertThrows(IllegalArgumentException.class, () -> permissions.replaceAll(SubjectType.TOKEN, token,
                List.of(row(SubjectType.TOKEN, token, ds, Set.of("DROP")))));
        assertThrows(IllegalArgumentException.class, () -> permissions.replaceAll(SubjectType.TOKEN, token,
                List.of(row(SubjectType.ADMIN, token, ds, READ))));
        assertTrue(permissions.list(SubjectType.TOKEN, token).isEmpty());
    }

    @Test
    void deleteAllOnlyTouchesOneSubject() {
        long token = token();
        long admin = admin();
        long ds = dsId();
        permissions.replaceAll(SubjectType.TOKEN, token, List.of(row(SubjectType.TOKEN, token, ds, READ)));
        permissions.replaceAll(SubjectType.ADMIN, admin, List.of(row(SubjectType.ADMIN, admin, ds, READ)));
        permissions.deleteAll(SubjectType.TOKEN, token);
        assertTrue(permissions.list(SubjectType.TOKEN, token).isEmpty());
        assertEquals(Set.of(ds), permissions.datasourceIds(SubjectType.ADMIN, admin));
    }

    @Test
    void versionAndBumpPerSubject() {
        long token = token();
        long admin = admin();
        assertEquals(Optional.of(1L), permissions.version(SubjectType.TOKEN, token));
        assertEquals(Optional.of(1L), permissions.version(SubjectType.ADMIN, admin));
        assertTrue(permissions.bumpVersion(SubjectType.TOKEN, token, 1));
        // 旧版本号再改一次失败
        assertFalse(permissions.bumpVersion(SubjectType.TOKEN, token, 1));
        assertEquals(Optional.of(2L), permissions.version(SubjectType.TOKEN, token));
        assertEquals(Optional.of(1L), permissions.version(SubjectType.ADMIN, admin));
        assertTrue(permissions.bumpVersion(SubjectType.ADMIN, admin, 1));
        assertEquals(Optional.of(2L), permissions.version(SubjectType.ADMIN, admin));
        assertTrue(permissions.version(SubjectType.TOKEN, 0).isEmpty());
        assertTrue(permissions.version(SubjectType.ADMIN, 0).isEmpty());
    }
}
