package com.mcphub.server.store;

/**
 * 待写入的审计记录；requestId 是本次调用的请求编号，与通用错误提示里的一致。
 * statementKind、affectedRows 来自工具结果，只有执行成功的 SQL 工具有值（影响行数只有写操作有）；
 * adminId、adminName 是调用那一刻令牌关联的账号和它的显示名，独立令牌为空。
 */
public record AuditRow(Long tokenId, String userName, String tool, Long datasourceId, String datasourceCode,
                       String env, String statement, int durationMs, Integer rowCount, String outcome, String rule,
                       String errorMessage, String clientIp, String requestId, String statementKind,
                       Long affectedRows, Long adminId, String adminName) {

    /**
     * 不带语句类型、影响行数和关联账号的审计记录。
     */
    public AuditRow(Long tokenId, String userName, String tool, Long datasourceId, String datasourceCode, String env,
                    String statement, int durationMs, Integer rowCount, String outcome, String rule,
                    String errorMessage, String clientIp, String requestId) {
        this(tokenId, userName, tool, datasourceId, datasourceCode, env, statement, durationMs, rowCount, outcome,
                rule, errorMessage, clientIp, requestId, null, null, null, null);
    }
}
