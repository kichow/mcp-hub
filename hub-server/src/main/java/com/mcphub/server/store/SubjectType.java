package com.mcphub.server.store;

/**
 * 权限主体类型。
 */
public enum SubjectType {
    /** 后台账号：关联了这个账号的令牌都用它的权限。 */
    ADMIN,
    /** 独立令牌：没有关联账号的令牌用自己的权限。 */
    TOKEN
}
