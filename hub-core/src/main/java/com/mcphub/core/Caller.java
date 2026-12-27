package com.mcphub.core;

/**
 * 工具调用方，用于取权限和审计。
 *
 * @param tokenId   访问令牌编号
 * @param userName  令牌所属用户名
 * @param adminId   令牌关联的后台账号，为空表示独立令牌
 * @param adminName 令牌关联账号的显示名（操作人写法），独立令牌为空
 */
public record Caller(long tokenId, String userName, Long adminId, String adminName) {

    /**
     * 独立令牌的调用方，不关联后台账号。
     *
     * @param tokenId  访问令牌编号
     * @param userName 令牌所属用户名
     */
    public Caller(long tokenId, String userName) {
        this(tokenId, userName, null, null);
    }
}
