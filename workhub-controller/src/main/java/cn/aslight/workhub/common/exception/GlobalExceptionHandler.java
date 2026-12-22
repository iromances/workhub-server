package cn.aslight.workhub.common.exception;

import cn.aslight.workhub.common.api.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.bind.MissingServletRequestParameterException;

@RestControllerAdvice
/**
 * 全局异常处理器。
 */
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(cn.aslight.workhub.service.ops.grading.PatrolException.class)
    public ResponseEntity<ApiResponse<Void>> handlePatrol(cn.aslight.workhub.service.ops.grading.PatrolException ex) {
        return ResponseEntity.status(ex.status()).body(ApiResponse.failure(ex.getMessage()));
    }

    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleUnreadable() {
        return ResponseEntity.badRequest().body(ApiResponse.failure("请求体格式不合法"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResponse<Void>> handleIllegalArgument(IllegalArgumentException ex,
                                                                   HttpServletRequest request) {
        logClientException(request, ex.getMessage(), ex);
        return ResponseEntity.badRequest().body(ApiResponse.failure(ex.getMessage()));
    }

    /** 服务内可见性拒绝（如会话非本人、员工非归属，REQ-5e0a9e11）按 403 返回；避免落入兜底 500。 */
    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> handleAccessDenied(org.springframework.security.access.AccessDeniedException ex,
                                                                HttpServletRequest request) {
        logClientException(request, ex.getMessage(), ex);
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.failure(ex.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(MethodArgumentNotValidException ex,
                                                              HttpServletRequest request) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(error -> error.getField() + " " + error.getDefaultMessage())
                .orElse("参数校验失败");
        logClientException(request, message, ex);
        return ResponseEntity.badRequest().body(ApiResponse.failure(message));
    }

    @ExceptionHandler(BindException.class)
    public ResponseEntity<ApiResponse<Void>> handleBindException(BindException ex,
                                                                 HttpServletRequest request) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(error -> error.getField() + " " + error.getDefaultMessage())
                .orElse("表单参数校验失败");
        logClientException(request, message, ex);
        return ResponseEntity.badRequest().body(ApiResponse.failure(message));
    }

    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingRequestPart(MissingServletRequestPartException ex,
                                                                      HttpServletRequest request) {
        String message = ex.getRequestPartName() + " 不能为空";
        logClientException(request, message, ex);
        return ResponseEntity.badRequest().body(ApiResponse.failure(message));
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingRequestParameter(MissingServletRequestParameterException ex,
                                                                          HttpServletRequest request) {
        String message = ex.getParameterName() + " 不能为空";
        logClientException(request, message, ex);
        return ResponseEntity.badRequest().body(ApiResponse.failure(message));
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodArgumentTypeMismatch(MethodArgumentTypeMismatchException ex,
                                                                             HttpServletRequest request) {
        String message = ex.getName() + " 格式不正确";
        logClientException(request, message, ex);
        return ResponseEntity.badRequest().body(ApiResponse.failure(message));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiResponse<Void>> handleMaxUploadSizeExceeded(MaxUploadSizeExceededException ex,
                                                                         HttpServletRequest request) {
        String message = "上传文件过大，请控制在 20MB 单文件、50MB 总请求以内";
        logClientException(request, message, ex);
        return ResponseEntity.badRequest().body(ApiResponse.failure(message));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleGeneric(Exception ex,
                                                           HttpServletRequest request) {
        logServerException(request, ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResponse.failure(ex.getMessage() == null ? "系统异常" : ex.getMessage()));
    }

    private void logClientException(HttpServletRequest request, String message, Exception ex) {
        log.warn("请求参数异常: method={}, uri={}, message={}", request.getMethod(), request.getRequestURI(), message, ex);
    }

    private void logServerException(HttpServletRequest request, Exception ex) {
        log.error("系统异常: method={}, uri={}", request.getMethod(), request.getRequestURI(), ex);
    }
}
