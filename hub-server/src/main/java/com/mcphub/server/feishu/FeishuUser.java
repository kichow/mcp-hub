package com.mcphub.server.feishu;

/**
 * 飞书授权后取到的用户信息。
 *
 * @param unionId   飞书 union_id，跨应用稳定，用作绑定的唯一依据
 * @param name      飞书姓名
 * @param avatarUrl 头像地址，可能为空
 */
public record FeishuUser(String unionId, String name, String avatarUrl) {
}
