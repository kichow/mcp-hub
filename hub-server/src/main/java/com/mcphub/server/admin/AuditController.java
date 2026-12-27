package com.mcphub.server.admin;

import com.mcphub.server.store.AdminRow;
import com.mcphub.server.store.AuditQuery;
import com.mcphub.server.store.AuditRepository;
import com.mcphub.server.store.AuditSummary;
import com.mcphub.server.store.AuditView;
import com.mcphub.server.store.Page;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审计查询。成员只看得到调用时关联到自己账号的令牌的调用，范围由 {@link RoleGuard} 给出，别人的详情返回 404。
 */
@RestController
@RequestMapping("/admin/api/audit")
public class AuditController {

    // 未给起始时间时只查最近 24 小时
    private static final Duration DEFAULT_RANGE = Duration.ofHours(24);
    private static final int DEFAULT_SIZE = 50;
    private static final int MAX_SIZE = 200;
    private static final Pattern REQUEST_ID = Pattern.compile("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    private final AuditRepository audit;
    // 概况缺省范围用的时钟，测试可注入固定时钟
    private final Clock clock;

    @Autowired
    public AuditController(AuditRepository audit) {
        this(audit, Clock.systemUTC());
    }

    AuditController(AuditRepository audit, Clock clock) {
        this.audit = audit;
        this.clock = clock;
    }

    @GetMapping
    Page<AuditView> search(@RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
                           @RequestParam(required = false) Long tokenId,
                           @RequestParam(required = false) String userName,
                           @RequestParam(required = false) String datasourceCode,
                           @RequestParam(required = false) String tool,
                           @RequestParam(required = false) String outcome,
                           @RequestParam(required = false) String requestId,
                           @RequestParam(required = false) Long maxId,
                           @RequestParam(defaultValue = "false") boolean writeOnly,
                           @RequestParam(defaultValue = "1") int page,
                           @RequestParam(defaultValue = "" + DEFAULT_SIZE) int size,
                           @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        if (page < 1) {
            throw ApiException.badRequest("page 必须大于等于 1");
        }
        if (size < 1) {
            throw ApiException.badRequest("size 必须大于等于 1");
        }
        if (maxId != null && maxId < 1) {
            throw ApiException.badRequest("maxId 必须大于等于 1");
        }
        String id = requestId == null || requestId.isBlank() ? null : requestId.strip().toLowerCase(Locale.ROOT);
        if (id != null && !REQUEST_ID.matcher(id).matches()) {
            throw ApiException.badRequest("请输入完整的请求编号（36 位 UUID，含连字符）");
        }
        // 起始时间缺省时：有结束时间就取其前 24 小时，否则取当前时间前 24 小时
        Instant start = from != null ? from : (to != null ? to : clock.instant()).minus(DEFAULT_RANGE);
        return audit.search(new AuditQuery(start, to, tokenId, userName, datasourceCode, tool, outcome, page,
                Math.min(size, MAX_SIZE), writeOnly, RoleGuard.ownerScope(admin), id, maxId));
    }

    /**
     * 审计概况：时间范围与列表筛选同一口径（created_at >= from AND created_at < to）。
     * 两个都缺省时为当天 0 点（UTC）到现在，与服务端时区无关；只给结束时间时与列表一致，取其前 24 小时。
     *
     * @param from 起始时间（含），ISO 格式
     * @param to    结束时间（不含），ISO 格式
     * @param admin 当前账号，成员只统计自己名下的调用
     * @return {total, success, rejected, denied, error}
     */
    @GetMapping("/summary")
    AuditSummary summary(@RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
                         @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        Instant end = to != null ? to : clock.instant();
        Instant start;
        if (from != null) {
            start = from;
        } else if (to != null) {
            // 只给结束时间：沿用列表接口的口径，取其前 24 小时
            start = to.minus(DEFAULT_RANGE);
        } else {
            // 都不给：当天 0 点（UTC）
            start = LocalDate.now(clock.withZone(ZoneOffset.UTC)).atStartOfDay(ZoneOffset.UTC).toInstant();
        }
        return audit.summary(start, end, RoleGuard.ownerScope(admin));
    }

    @GetMapping("/{id}")
    AuditView get(@PathVariable long id, @RequestAttribute(AdminAuthFilter.ADMIN_ATTR) AdminRow admin) {
        return audit.findById(id, RoleGuard.ownerScope(admin)).orElseThrow(() -> ApiException.notFound("审计记录不存在"));
    }
}
