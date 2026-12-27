package com.mcphub.server.store;

/**
 * 一段时间内的审计概况：调用总数和各结果的条数。
 *
 * @param total    调用总数
 * @param success  成功
 * @param rejected 被护栏拒绝
 * @param denied   无权限
 * @param error    出错
 */
public record AuditSummary(long total, long success, long rejected, long denied, long error) {
}
