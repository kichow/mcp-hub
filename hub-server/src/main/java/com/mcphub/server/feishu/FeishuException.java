package com.mcphub.server.feishu;

/**
 * 调用飞书失败。消息里只有飞书错误码和 HTTP 状态，不放响应体原文，避免把令牌或密钥带进日志。
 */
public class FeishuException extends Exception {

    /** 失败类别，决定登录页提示什么。 */
    public enum Kind {
        /** 授权码无效、已用过或已过期。 */
        CODE_INVALID,
        /** 应用没有获取用户信息的权限。 */
        NO_PERMISSION,
        /** 飞书不可用：超时、5xx、未知错误码或返回内容缺字段。 */
        UNAVAILABLE
    }

    private final Kind kind;

    public FeishuException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public FeishuException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    /** @return 失败类别 */
    public Kind kind() {
        return kind;
    }
}
