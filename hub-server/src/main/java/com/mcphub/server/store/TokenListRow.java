package com.mcphub.server.store;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/**
 * 令牌列表的一行：令牌字段平铺在同一层，另带该令牌已授权的数据源数和关联账号的显示名。
 *
 * @param token      令牌行
 * @param grantCount 已授权的数据源数
 * @param adminName  关联账号的显示名，独立令牌或账号已不存在时为 null
 * @param adminActive 关联账号可用时为 true，停用、未通过或不存在时为 false，独立令牌为 null
 */
public record TokenListRow(@JsonUnwrapped TokenRow token, long grantCount, String adminName, Boolean adminActive) {
}
