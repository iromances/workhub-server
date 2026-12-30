package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.service.collaboration.CollaborationRules;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * REQ-79894896：A2A 管理接口的错误响应。与协作管理接口同一套状态码，区别是把服务端给出的具体原因回给页面，
 * 页面不做规则校验，失败原因以服务端提示为准。
 */
@RestControllerAdvice(assignableTypes = {A2aServiceController.class, A2aDelegationController.class})
@org.springframework.core.annotation.Order(0)
public class A2aErrors {
    @ExceptionHandler(CollaborationRules.Rejected.class)
    public ResponseEntity<ApiResponse<Void>> reject(CollaborationRules.Rejected ex) {
        return ResponseEntity.status(ex.status).body(new ApiResponse<>(4000 + ex.status, ex.getMessage(), null));
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<ApiResponse<Void>> invalid(RuntimeException ex) {
        return ResponseEntity.badRequest().body(new ApiResponse<>(4400, ex.getMessage(), null));
    }

    @ExceptionHandler({org.springframework.web.bind.MethodArgumentNotValidException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class})
    public ResponseEntity<ApiResponse<Void>> malformed() {
        return ResponseEntity.badRequest().body(new ApiResponse<>(4400, "请求字段或格式无效", null));
    }

    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> denied() {
        return ResponseEntity.status(403).body(new ApiResponse<>(4403, "未获得此操作的权限", null));
    }

    @ExceptionHandler(org.springframework.dao.DuplicateKeyException.class)
    public ResponseEntity<ApiResponse<Void>> duplicate() {
        return ResponseEntity.status(409).body(new ApiResponse<>(4409, "记录已经存在，请刷新核对", null));
    }
}
