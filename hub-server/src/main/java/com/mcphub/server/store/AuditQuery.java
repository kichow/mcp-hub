package com.mcphub.server.store;

import java.time.Instant;

/**
 * 审计查询条件，空字段不参与过滤。
 *
 * @param writeOnly 只看写操作：写工具（sql_execute）的全部调用（含被拒绝、已回滚的），以及执行成功的写语句；读工具发来的写语句被拒时不记录语句类型，不在其中
 * @param adminId   只看调用时关联到这个账号的令牌的调用，为空表示不限（成员查询时为自己的账号）
 * @param requestId 完整请求编号
 * @param maxId     首次查询时的最大记录编号，翻页时排除之后新增的记录
 */
public record AuditQuery(Instant from, Instant to, Long tokenId, String userName, String datasourceCode,
                         String tool, String outcome, int page, int size, boolean writeOnly, Long adminId,
                         String requestId, Long maxId) {

    /**
     * 不限写操作、不限账号的查询条件。
     */
    public AuditQuery(Instant from, Instant to, Long tokenId, String userName, String datasourceCode, String tool,
                      String outcome, int page, int size) {
        this(from, to, tokenId, userName, datasourceCode, tool, outcome, page, size, false, null, null, null);
    }
}
