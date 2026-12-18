package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.service.collaboration.CollaborationRules;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice(assignableTypes={RemoteAttemptController.class,CollaborationController.class,HandoffController.class,GovernanceController.class,PeerController.class})
@org.springframework.core.annotation.Order(0)
public class CollaborationErrors {
    @ExceptionHandler(CollaborationRules.Rejected.class)
    public ResponseEntity<ApiResponse<Void>> reject(CollaborationRules.Rejected ex) {
        return ResponseEntity.status(ex.status).body(new ApiResponse<>(4000+ex.status,ex.getMessage(),null));
    }

    @ExceptionHandler({org.springframework.web.bind.MethodArgumentNotValidException.class,
            org.springframework.http.converter.HttpMessageNotReadableException.class,IllegalArgumentException.class})
    public ResponseEntity<ApiResponse<Void>> invalid() {
        return ResponseEntity.badRequest().body(new ApiResponse<>(4400,"请求字段或格式无效",null));
    }

    @ExceptionHandler(org.springframework.security.access.AccessDeniedException.class)
    public ResponseEntity<ApiResponse<Void>> denied() {
        return ResponseEntity.status(403).body(new ApiResponse<>(4403,"未获得协作权限",null));
    }

    @ExceptionHandler(org.springframework.dao.DuplicateKeyException.class)
    public ResponseEntity<ApiResponse<Void>> duplicate() {
        return ResponseEntity.status(409).body(new ApiResponse<>(4409,"记录已经存在，请刷新核对",null));
    }
}
