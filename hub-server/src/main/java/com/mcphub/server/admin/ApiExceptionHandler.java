package com.mcphub.server.admin;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 管理接口的异常映射，只作用于 admin 包下的控制器。
 */
@RestControllerAdvice(basePackageClasses = ApiExceptionHandler.class)
public class ApiExceptionHandler {

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiError> handleApi(ApiException e) {
        return ResponseEntity.status(e.status()).body(e.body());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiError> handleUnreadable(HttpMessageNotReadableException e) {
        // 不回显解析细节，避免把请求里的值带回去
        return bad("请求体不是合法的 JSON，或字段类型不正确");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ApiError> handleMismatch(MethodArgumentTypeMismatchException e) {
        return bad("参数 " + e.getName() + " 的格式不正确");
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    ResponseEntity<ApiError> handleMissing(MissingServletRequestParameterException e) {
        return bad("缺少参数 " + e.getParameterName());
    }

    @ExceptionHandler(DuplicateKeyException.class)
    ResponseEntity<ApiError> handleDuplicate(DuplicateKeyException e) {
        // 并发创建同编码数据源时唯一索引兜底
        return ResponseEntity.status(409).body(new ApiError("CONFLICT", "记录已存在"));
    }

    private static ResponseEntity<ApiError> bad(String message) {
        return ResponseEntity.badRequest().body(new ApiError("BAD_REQUEST", message));
    }
}
