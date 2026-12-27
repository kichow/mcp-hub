package com.mcphub.server.store;

import java.time.Instant;

/**
 * 审计查询结果，包含 AuditRow 的全部字段；升级前写入的记录 requestId 为空，
 * 加列前写入的记录 statementKind、affectedRows、adminId、adminName 为空。
 */
public record AuditView(long id, Instant createdAt, Long tokenId, String userName, String tool, Long datasourceId,
                        String datasourceCode, String env, String statement, int durationMs, Integer rowCount,
                        String outcome, String rule, String errorMessage, String clientIp,
                        String requestId, String statementKind, Long affectedRows, Long adminId, String adminName) {
}
