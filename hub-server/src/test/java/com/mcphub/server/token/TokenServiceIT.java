package com.mcphub.server.token;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.mcphub.core.Caller;
import com.mcphub.server.store.AdminRepository;
import com.mcphub.server.store.AdminStatus;
import com.mcphub.server.store.TokenRepository;
import com.mcphub.server.support.MySqlTestBase;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

class TokenServiceIT extends MySqlTestBase {

    @Autowired
    TokenService svc;

    @Autowired
    TokenRepository tokens;

    @Autowired
    AdminRepository admins;

    @Test
    void issuedTokenAuthenticates() {
        var t = svc.issue("张三", null, null);
        assertTrue(t.rawToken().startsWith("hub_"));
        assertEquals(12, t.prefix().length());
        assertTrue(t.rawToken().startsWith(t.prefix()));
        assertEquals(Optional.of(new Caller(t.id(), "张三")), svc.authenticate(t.rawToken()));
    }

    @Test
    void onlyHashStored() {
        var t = svc.issue("李四", null, "备注");
        List<String> cols = jdbc.sql("SELECT CONCAT_WS('|', user_name, token_prefix, token_hash, remark) FROM hub_token WHERE id = ?")
                .param(t.id()).query(String.class).list();
        assertEquals(1, cols.size());
        assertFalse(cols.get(0).contains(t.rawToken()));
        String hash = jdbc.sql("SELECT token_hash FROM hub_token WHERE id = ?").param(t.id()).query(String.class).single();
        assertEquals(64, hash.length());
    }

    @Test
    void disabledExpiredUnknownRejected() {
        var t = svc.issue("王五", null, null);
        tokens.setEnabled(t.id(), false);
        assertEquals(Optional.empty(), svc.authenticate(t.rawToken()));
        tokens.setEnabled(t.id(), true);
        assertTrue(svc.authenticate(t.rawToken()).isPresent());

        var expired = svc.issue("赵六", Instant.now().minus(1, ChronoUnit.HOURS), null);
        assertEquals(Optional.empty(), svc.authenticate(expired.rawToken()));
        var future = svc.issue("钱七", Instant.now().plus(1, ChronoUnit.HOURS), null);
        assertTrue(svc.authenticate(future.rawToken()).isPresent());

        assertEquals(Optional.empty(), svc.authenticate("hub_random"));
        assertEquals(Optional.empty(), svc.authenticate(null));
    }

    @Test
    void touchUpdatesLastUsed() {
        var t = svc.issue("孙八", null, null);
        assertNull(tokens.findById(t.id()).orElseThrow().lastUsedAt());
        svc.authenticate(t.rawToken());
        Instant first = tokens.findById(t.id()).orElseThrow().lastUsedAt();
        assertNotNull(first);
        // 一分钟内再次使用不更新
        svc.authenticate(t.rawToken());
        assertEquals(first, tokens.findById(t.id()).orElseThrow().lastUsedAt());
        // 超过一分钟后更新
        tokens.touch(t.id(), first.plus(2, ChronoUnit.MINUTES));
        assertEquals(first.plus(2, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS),
                tokens.findById(t.id()).orElseThrow().lastUsedAt().truncatedTo(ChronoUnit.SECONDS));
    }

    @Test
    @Transactional
    void repeatedAuthenticationReadsTokenAndOwnerOnceAndSkipsTheRecentTouch() {
        long owner = admins.insert("tk-" + UUID.randomUUID(), "unused");
        var linked = svc.issue("关联令牌", null, null, owner);
        var independent = svc.issue("独立令牌", null, null);
        for (var t : List.of(linked, independent)) {
            long reads = statements("Com_select");
            long writes = statements("Com_update");
            assertTrue(svc.authenticate(t.rawToken()).isPresent());
            assertEquals(1, statements("Com_select") - reads);
            assertEquals(1, statements("Com_update") - writes);
            assertTrue(svc.authenticate(t.rawToken()).isPresent());
            assertEquals(2, statements("Com_select") - reads);
            assertEquals(1, statements("Com_update") - writes);
            jdbc.sql("UPDATE hub_token SET last_used_at=UTC_TIMESTAMP() - INTERVAL 2 MINUTE WHERE id=?")
                    .param(t.id()).update();
            assertTrue(svc.authenticate(t.rawToken()).isPresent());
            assertEquals(3, statements("Com_update") - writes);
        }
        admins.updateStatus(owner, AdminStatus.ACTIVE, AdminStatus.DISABLED);
        long writes = statements("Com_update");
        assertTrue(svc.authenticate(linked.rawToken()).isEmpty());
        assertEquals(writes, statements("Com_update"));
    }

    private long statements(String name) {
        return jdbc.sql("SHOW SESSION STATUS LIKE ?").param(name).query((rs, n) -> rs.getLong(2)).single();
    }

    @Test
    @Transactional
    void invalidOwnerStatusOrRoleIsNeverTreatedAsAnActiveAccount() {
        long owner = admins.insert("tk-" + UUID.randomUUID(), "unused");
        var linked = svc.issue("关联令牌", null, null, owner);
        for (String status : List.of("PENDING", "REJECTED", "active", "ACTIVE ")) {
            jdbc.sql("UPDATE hub_admin SET status=? WHERE id=?").params(status, owner).update();
            assertTrue(svc.authenticate(linked.rawToken()).isEmpty());
            assertEquals(Boolean.FALSE, tokens.findAllWithGrantCount(owner).getFirst().adminActive());
        }
        jdbc.sql("UPDATE hub_admin SET status='ACTIVE', role='unknown' WHERE id=?").param(owner).update();
        assertTrue(svc.authenticate(linked.rawToken()).isEmpty());
        assertEquals(Boolean.FALSE, tokens.findAllWithGrantCount(owner).getFirst().adminActive());
        assertNull(tokens.findById(linked.id()).orElseThrow().lastUsedAt());
    }

    @Test
    void expiresAtRoundTripsAsUtc() {
        Instant exp = Instant.parse("2030-01-02T03:04:05Z");
        var t = svc.issue("周九", exp, null);
        assertEquals(exp, tokens.findById(t.id()).orElseThrow().expiresAt());
    }

    @Test
    @Transactional
    void listUsesTheOwnersNameAndGrantCountForAllLinkedTokens() {
        String username = "account-" + UUID.randomUUID();
        long account = admins.insert(username, "unused");
        long first = svc.issue("甲", null, null, account).id();
        long second = svc.issue("乙", null, null, account).id();
        long standalone = svc.issue("丙", null, null).id();
        // 独立授权和账号授权不能相加，即使两类主体的 ID 相同。
        jdbc.sql("INSERT INTO hub_permission(subject_type, subject_id, datasource_id) VALUES "
                        + "('ADMIN',?,1),('ADMIN',?,2),('TOKEN',?,1),('TOKEN',?,1)")
                .params(account, account, first, standalone).update();
        var mine = tokens.findAllWithGrantCount(account);
        assertEquals(List.of(second, first), mine.stream().map(row -> row.token().id()).toList());
        assertTrue(mine.stream().allMatch(row -> row.grantCount() == 2 && username.equals(row.adminName())));
        jdbc.sql("UPDATE hub_admin SET feishu_name='测试姓名' WHERE id=?").param(account).update();
        var all = tokens.findAllWithGrantCount(null);
        var linked = all.stream().filter(row -> row.token().id() == first).findFirst().orElseThrow();
        assertEquals(2, linked.grantCount());
        assertEquals("测试姓名", linked.adminName());
        var independent = all.stream().filter(row -> row.token().id() == standalone).findFirst().orElseThrow();
        assertEquals(1, independent.grantCount());
        assertNull(independent.adminName());
        assertTrue(tokens.findAllWithGrantCount(-1L).isEmpty());
    }

    @Test
    void linkedTokenCarriesAccountAndFollowsItsStatus() {
        String username = "tk" + UUID.randomUUID().toString().substring(0, 8);
        long account = admins.insert(username, "hash");
        try {
            jdbc.sql("UPDATE hub_admin SET feishu_name = '张三' WHERE id = ?").param(account).update();
            var t = svc.issue("吴十", null, null);
            tokens.setAdmin(t.id(), account);
            assertEquals(account, tokens.findById(t.id()).orElseThrow().adminId());
            assertEquals(List.of(t.id()), tokens.listByAdmin(account).stream().map(r -> r.id()).toList());
            // 调用方带上账号和账号的操作人显示名
            assertEquals(Optional.of(new Caller(t.id(), "吴十", account, "张三 #" + account)),
                    svc.authenticate(t.rawToken()));
            // 账号停用后令牌立即无效，恢复后又能用
            admins.updateStatus(account, AdminStatus.ACTIVE, AdminStatus.DISABLED);
            assertEquals(Optional.empty(), svc.authenticate(t.rawToken()));
            admins.updateStatus(account, AdminStatus.DISABLED, AdminStatus.ACTIVE);
            assertTrue(svc.authenticate(t.rawToken()).isPresent());
            // 取消关联后成为独立令牌
            tokens.setAdmin(t.id(), null);
            assertEquals(Optional.of(new Caller(t.id(), "吴十")), svc.authenticate(t.rawToken()));
            assertTrue(tokens.listByAdmin(account).isEmpty());
        } finally {
            jdbc.sql("DELETE FROM hub_admin WHERE id = ?").param(account).update();
        }
    }

    @Test
    void tokenOfMissingAccountRejected() {
        var t = svc.issue("郑十一", null, null);
        tokens.setAdmin(t.id(), Long.MAX_VALUE);
        assertEquals(Optional.empty(), svc.authenticate(t.rawToken()));
    }
}
