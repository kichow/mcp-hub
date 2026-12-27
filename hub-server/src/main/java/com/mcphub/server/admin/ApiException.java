package com.mcphub.server.admin;

import org.springframework.http.HttpStatus;

/**
 * 管理接口的业务异常，由 {@link ApiExceptionHandler} 转成统一错误响应。
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    // 细分编码，可为空
    private final String detailCode;
    // 密码错误后的剩余尝试次数，可为空
    private final Integer remainingAttempts;
    // 锁定时距解锁的秒数，可为空
    private final Long retryAfterSeconds;

    private ApiException(HttpStatus status, String code, String message) {
        this(status, code, message, null);
    }

    private ApiException(HttpStatus status, String code, String message, String detailCode) {
        this(status, code, message, detailCode, null, null);
    }

    private ApiException(HttpStatus status, String code, String message, String detailCode,
                         Integer remainingAttempts, Long retryAfterSeconds) {
        super(message);
        this.status = status;
        this.code = code;
        this.detailCode = detailCode;
        this.remainingAttempts = remainingAttempts;
        this.retryAfterSeconds = retryAfterSeconds;
    }

    public static ApiException badRequest(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "BAD_REQUEST", message);
    }

    public static ApiException notFound(String message) {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", message);
    }

    public static ApiException conflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, "CONFLICT", message);
    }

    /**
     * 带细分编码的 409，如飞书绑定的 bind_conflict、bind_expired。
     */
    public static ApiException conflict(String message, String detailCode) {
        return new ApiException(HttpStatus.CONFLICT, "CONFLICT", message, detailCode);
    }

    /** @return 细分编码，可为空 */
    public String detailCode() {
        return detailCode;
    }

    /**
     * 乐观锁版本不符：409，细分编码 VERSION_CONFLICT，前端据此与编码重复等其他 409 区分。
     */
    public static ApiException versionConflict(String message) {
        return new ApiException(HttpStatus.CONFLICT, "CONFLICT", message, "VERSION_CONFLICT");
    }

    public static ApiException unauthorized(String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", message);
    }

    /**
     * 登录失败：401，附带剩余尝试次数。
     */
    public static ApiException loginFailed(String message, int remainingAttempts) {
        return new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", message, null, remainingAttempts, null);
    }

    /**
     * 修改密码时当前密码不正确：400 BAD_PASSWORD，附带剩余尝试次数。
     */
    public static ApiException badPassword(String message, int remainingAttempts) {
        return new ApiException(HttpStatus.BAD_REQUEST, "BAD_PASSWORD", message, null, remainingAttempts, null);
    }

    /**
     * 新密码不满足长度规则：400 WEAK_PASSWORD。
     */
    public static ApiException weakPassword(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "WEAK_PASSWORD", message);
    }

    /**
     * 新密码与当前密码相同：400 SAME_PASSWORD。
     */
    public static ApiException samePassword(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "SAME_PASSWORD", message);
    }

    public static ApiException forbidden(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", message);
    }

    /**
     * 处于锁定期：429 TOO_MANY_ATTEMPTS，附带距解锁的秒数。
     */
    public static ApiException tooManyAttempts(String message, long retryAfterSeconds) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_ATTEMPTS", message, null, null,
                retryAfterSeconds);
    }

    /**
     * 登录限流事务繁忙：429，与锁定（TOO_MANY_ATTEMPTS）区分。
     */
    public static ApiException loginBusy(String message) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "LOGIN_BUSY", message);
    }

    public HttpStatus status() {
        return status;
    }

    public ApiError body() {
        return new ApiError(code, getMessage(), detailCode, remainingAttempts, retryAfterSeconds);
    }
}
