package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mcphub.server.feishu.FeishuUser;
import com.mcphub.server.store.AdminLogRepository;
import com.mcphub.server.store.AdminRepository;
import com.mcphub.server.store.AdminRole;
import com.mcphub.server.store.AdminRow;
import com.mcphub.server.store.AdminStatus;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 飞书扫码登录的分支：并发首次扫码撞唯一键后重新查询，空姓名、空头像不覆盖旧值。
 */
class AccountServiceFeishuTest {

    private final AdminRepository admins = mock(AdminRepository.class);
    private final AdminLogRepository adminLog = mock(AdminLogRepository.class);
    private final AccountService service = new AccountService(admins, adminLog,
            new TransactionTemplate(mock(PlatformTransactionManager.class)));

    @Test
    void duplicateFirstScanRequeriesAndReturnsPending() {
        AdminRow pending = new AdminRow(7, "feishu-0123456789", null, AdminRole.MEMBER, AdminStatus.PENDING, 0,
                "on_race", "并发", null, Instant.now());
        // 第一次查不到；另一个请求抢先插入后，第二次查到它的申请
        when(admins.findByFeishuUnionId("on_race")).thenReturn(Optional.empty(), Optional.of(pending));
        when(admins.countPending()).thenReturn(0L);
        when(admins.insertApplicant(anyString(), eq("on_race"), any(), any(), any()))
                .thenThrow(new DuplicateKeyException("uk_feishu_union_id"));

        AccountService.FeishuResult r = service.loginOrApply(new FeishuUser("on_race", "并发", null), "10.0.0.1");

        assertEquals(AccountService.FeishuOutcome.PENDING, r.outcome());
        assertNull(r.loggedIn());
        verify(admins, times(2)).findByFeishuUnionId("on_race");
        verify(adminLog, never()).insert(anyLong(), anyString(), eq("ADMIN_APPLY"), anyString(), any(), any());
    }

    @Test
    void emptyNameAndAvatarKeepOldValues() {
        AdminRow active = new AdminRow(8, "feishu-abcdef0123", null, AdminRole.MEMBER, AdminStatus.ACTIVE, 3,
                "on_keep", "旧姓名", "https://avatar.example/old", Instant.now());
        when(admins.findByFeishuUnionId("on_keep")).thenReturn(Optional.of(active));

        AccountService.FeishuResult r = service.loginOrApply(new FeishuUser("on_keep", " ", null), "10.0.0.2");

        assertEquals(AccountService.FeishuOutcome.LOGGED_IN, r.outcome());
        assertEquals("旧姓名", r.loggedIn().feishuName());
        assertEquals("https://avatar.example/old", r.loggedIn().feishuAvatar());
        verify(admins).refreshFeishuProfile(8, "旧姓名", "https://avatar.example/old");
        verify(adminLog).insert(eq(8L), eq("旧姓名 #8"), eq("ADMIN_FEISHU_LOGIN"), eq("ADMIN"), eq(8L), any());
    }
}
