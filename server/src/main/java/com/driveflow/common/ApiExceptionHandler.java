package com.driveflow.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> business(ResponseStatusException ex) {
        return ResponseEntity.status(ex.getStatusCode())
                .body(ApiResponse.error(ex.getReason(), message(ex.getStatusCode().value())));
    }

    @ExceptionHandler({MethodArgumentTypeMismatchException.class, HttpMessageNotReadableException.class})
    ResponseEntity<?> invalidInput() {
        return ResponseEntity.badRequest().body(ApiResponse.error("HTTP_400", message(400)));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<?> uploadTooLarge() {
        return ResponseEntity.status(413).body(ApiResponse.error("FILE_TOO_LARGE", message(413)));
    }

    @ExceptionHandler(MultipartException.class)
    ResponseEntity<?> invalidUpload() {
        return ResponseEntity.badRequest().body(ApiResponse.error("INVALID_UPLOAD", message(400)));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> handle(Exception ex) {
        int status = ex instanceof ErrorResponse error ? error.getStatusCode().value()
                : ex instanceof AccessDeniedException ? 403 : 500;
        if (status >= 500) {
            LOG.error("请求失败 requestId={}", org.slf4j.MDC.get("requestId"), ex);
        }
        return ResponseEntity.status(status).body(ApiResponse.error("HTTP_" + status, message(status)));
    }

    private String message(int status) {
        return switch (status) {
            case 400, 415 -> "请求格式或参数不正确";
            case 401 -> "账号或密码错误，或账号不可用";
            case 403 -> "没有操作权限";
            case 404 -> "资源不存在";
            case 405 -> "请求方法不支持";
            case 409 -> "当前请求与已有记录冲突";
            case 413 -> "文件大小超出限制";
            default -> "服务暂时不可用，请凭请求号联系管理员";
        };
    }
}
