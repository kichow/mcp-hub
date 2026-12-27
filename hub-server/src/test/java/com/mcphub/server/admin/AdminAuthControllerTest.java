package com.mcphub.server.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.mcphub.server.net.ClientIpResolver;
import com.mcphub.server.store.AdminLogRepository;
import com.mcphub.server.store.AdminRepository;
import com.mcphub.server.store.AdminRole;
import com.mcphub.server.store.AdminRow;
import com.mcphub.server.store.AdminStatus;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * C1（H11）：等许可超时的 429 与真正锁定的 429 提示不同。
 */
class AdminAuthControllerTest {

    private final LoginThrottle throttle = mock(LoginThrottle.class);
    private final AdminAuthController controller = new AdminAuthController(mock(AdminRepository.class),
            mock(AdminSession.class), throttle, mock(AdminLogRepository.class),
            new TransactionTemplate(mock(PlatformTransactionManager.class)), mock(AccountService.class),
            new ClientIpResolver(ClientIpResolver.DEFAULT_TRUSTED_PROXIES));

    private ApiException reject(LoginThrottle.Result result) {
        when(throttle.tryAcquire(anyString(), anyString())).thenReturn(result);
        return assertThrows(ApiException.class, () -> controller.login(
                new AdminAuthController.LoginRequest("admin", "pw"), new MockHttpServletRequest()));
    }

    @Test
    void c1BusyHasItsOwnMessage() {
        ApiException busy = reject(LoginThrottle.Result.BUSY);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, busy.status());
        assertEquals("LOGIN_BUSY", busy.body().error());
        assertEquals("登录繁忙，请稍后再试", busy.body().message());
    }

    @Test
    void c1LockedKeepsLockMessage() {
        ApiException locked = reject(LoginThrottle.Result.LOCKED);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, locked.status());
        assertEquals("TOO_MANY_ATTEMPTS", locked.body().error());
        assertEquals("登录失败次数过多，请稍后再试", locked.body().message());
    }

    @Test
    void busyCarriesNoNumbers() {
        // LOGIN_BUSY 与锁定无关，不带剩余次数和秒数
        ApiException busy = reject(LoginThrottle.Result.BUSY);
        assertNull(busy.body().remainingAttempts());
        assertNull(busy.body().retryAfterSeconds());
    }

    @Test
    void lockedCarriesRetryAfter() {
        when(throttle.retryAfterSeconds(anyString(), anyString())).thenReturn(42L);
        ApiException locked = reject(LoginThrottle.Result.LOCKED);
        assertEquals(42L, locked.body().retryAfterSeconds());
        assertNull(locked.body().remainingAttempts());
    }

    @Test
    void changePasswordBusyAndLockedMatchLogin() {
        AdminRow admin = new AdminRow(1, "admin", new BCryptPasswordEncoder().encode("Admin-pw-1!"), AdminRole.ADMIN,
                AdminStatus.ACTIVE, 0, null, null, null, null);
        var req = new AdminAuthController.PasswordRequest("Admin-pw-1!", "New-admin-pw-12!");
        when(throttle.tryAcquire(anyString(), anyString())).thenReturn(LoginThrottle.Result.BUSY);
        ApiException busy = assertThrows(ApiException.class,
                () -> controller.changePassword(admin, req, new MockHttpServletRequest()));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, busy.status());
        assertEquals("LOGIN_BUSY", busy.body().error());
        assertNull(busy.body().retryAfterSeconds());
        when(throttle.tryAcquire(anyString(), anyString())).thenReturn(LoginThrottle.Result.LOCKED);
        when(throttle.retryAfterSeconds(anyString(), anyString())).thenReturn(30L);
        ApiException locked = assertThrows(ApiException.class,
                () -> controller.changePassword(admin, req, new MockHttpServletRequest()));
        assertEquals("TOO_MANY_ATTEMPTS", locked.body().error());
        assertEquals(30L, locked.body().retryAfterSeconds());
    }
}
