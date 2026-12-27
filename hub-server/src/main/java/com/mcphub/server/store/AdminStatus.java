package com.mcphub.server.store;

/**
 * 管理后台账号状态：只有 ACTIVE 可以登录和使用已签发的 Cookie。
 */
public enum AdminStatus {
    PENDING, ACTIVE, REJECTED, DISABLED
}
