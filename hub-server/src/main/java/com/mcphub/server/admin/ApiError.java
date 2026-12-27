package com.mcphub.server.admin;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * 管理接口统一的错误响应体。
 *
 * @param error             错误类别：BAD_REQUEST、UNAUTHORIZED、NOT_FOUND、CONFLICT、TOO_MANY_ATTEMPTS、LOGIN_BUSY、
 *                          BAD_PASSWORD、WEAK_PASSWORD、SAME_PASSWORD
 * @param message           中文说明
 * @param code              可选的细分编码，目前只有乐观锁版本不符时为 VERSION_CONFLICT；为空时不输出
 * @param remainingAttempts 登录或修改密码时密码错误后的剩余尝试次数；为空时不输出
 * @param retryAfterSeconds 被锁定时距解锁的秒数；为空时不输出
 */
public record ApiError(String error, String message,
                       @JsonInclude(JsonInclude.Include.NON_NULL) String code,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Integer remainingAttempts,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Long retryAfterSeconds) {

    public ApiError(String error, String message) {
        this(error, message, null, null, null);
    }

    public ApiError(String error, String message, String code) {
        this(error, message, code, null, null);
    }
}
