package com.mcphub.server.store;

import java.time.Instant;

/**
 * 令牌管理视图，不含令牌摘要。adminId 为空表示独立令牌，revision 只用于检测编辑冲突。
 */
public record TokenRow(long id, String userName, String tokenPrefix, boolean enabled, Instant expiresAt,
                       Instant lastUsedAt, String remark, Instant createdAt, Long adminId, String revision) {
}
