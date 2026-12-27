package com.mcphub.server.store;

import java.time.Instant;

/**
 * 管理员行，passwordHash 为 bcrypt 摘要（飞书申请建的账号为 null），sessionEpoch 为登录态版本（加一后旧 Cookie 失效）。
 * feishu* 为绑定的飞书信息，appliedAt 为飞书申请时间，未绑定或非飞书申请时为 null。
 */
public record AdminRow(long id, String username, String passwordHash, AdminRole role, AdminStatus status,
                       long sessionEpoch, String feishuUnionId, String feishuName, String feishuAvatar,
                       Instant appliedAt) {

    /** 账号是否已通过审批且未停用。 */
    public boolean active() {
        return status == AdminStatus.ACTIVE;
    }

    /** 是否设置了登录密码。 */
    public boolean hasPassword() {
        return passwordHash != null;
    }

    /** 是否绑定了飞书。 */
    public boolean feishuBound() {
        return feishuUnionId != null;
    }

    // 操作日志 admin_username 列的长度（字符数）
    private static final int MAX_OPERATOR = 64;

    /** 展示名：有飞书姓名用飞书姓名，否则用登录名。 */
    public String displayName() {
        return displayName(username, feishuName);
    }

    static String displayName(String username, String feishuName) {
        return feishuName != null && !feishuName.isBlank() ? feishuName : username;
    }

    /**
     * 操作日志里的操作人：有飞书姓名时为「飞书姓名 #账号id」，否则为登录名。
     * 飞书姓名本人可以随意改，带上账号 id 才能分辨出是谁。
     */
    public String operatorName() {
        return operatorName(id, username, feishuName);
    }

    /**
     * 操作人的写法，见 {@link #operatorName()}；姓名过长时按 code point 截断，整串不超过日志列的 64 个字符。
     *
     * @param id         账号主键
     * @param username   登录名
     * @param feishuName 飞书姓名，可为 null
     * @return 操作人
     */
    public static String operatorName(long id, String username, String feishuName) {
        if (feishuName == null || feishuName.isBlank()) {
            return username;
        }
        String suffix = " #" + id;
        int room = MAX_OPERATOR - suffix.length();
        String name = feishuName;
        if (name.codePointCount(0, name.length()) > room) {
            name = name.substring(0, name.offsetByCodePoints(0, room));
        }
        return name + suffix;
    }
}
