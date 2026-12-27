package com.mcphub.server.audit;

import com.mcphub.server.HubProperties;
import com.mcphub.server.store.AuditRepository;
import com.mcphub.server.store.LoginFailureRepository;
import java.time.Duration;
import java.time.Instant;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每天清理超过保留天数的审计和一天前的登录失败计数；多实例同时执行只是重复删除空集，结果不变。
 */
@Component
public class AuditCleanup {

    // 每批删除条数，避免一次大事务锁表
    private static final int BATCH = 5000;

    // 登录失败计数保留时长，超过后且不在锁定期的记录删除
    private static final Duration LOGIN_FAILURE_RETENTION = Duration.ofDays(1);

    private final AuditRepository repository;
    private final LoginFailureRepository loginFailures;
    private final HubProperties props;

    public AuditCleanup(AuditRepository repository, LoginFailureRepository loginFailures, HubProperties props) {
        this.repository = repository;
        this.loginFailures = loginFailures;
        this.props = props;
    }

    /**
     * 按批删除早于保留期的审计，直到删完。
     */
    @Scheduled(cron = "0 30 3 * * *")
    public void run() {
        Instant cutoff = Instant.now().minus(Duration.ofDays(props.auditRetentionDays()));
        int deleted;
        // 有删除就继续下一批，返回 0 说明已删完
        do {
            deleted = repository.deleteBefore(cutoff, BATCH);
        } while (deleted > 0);
        Instant now = Instant.now();
        do {
            deleted = loginFailures.deleteStale(now.minus(LOGIN_FAILURE_RETENTION), now, BATCH);
        } while (deleted > 0);
    }
}
