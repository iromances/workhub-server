package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.agent.AgentConversationCreateRequest;
import cn.aslight.workhub.service.agent.AgentMemoryException;
import cn.aslight.workhub.service.agent.AgentMemoryRejections;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.core.*;
import org.springframework.core.annotation.Order;
import org.springframework.http.*;
import org.springframework.http.converter.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import java.io.*;
import java.lang.reflect.Type;

/** 只约束记忆写入和会话新建的请求结构，不改变其他业务接口的反序列化行为。 */
@RestControllerAdvice(assignableTypes = {AgentMemoryController.class, AgentMemoryGrantController.class,
        AgentMemoryMigrationController.class, AgentConversationController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AgentMemoryAdvice extends RequestBodyAdviceAdapter {
    private final ObjectMapper json;
    private final AgentMemoryRejections rejections;

    public AgentMemoryAdvice(ObjectMapper json, AgentMemoryRejections rejections) {
        this.json = json;
        this.rejections = rejections;
    }

    private static void record(AgentMemoryRejections audit, HttpServletRequest request, String reason) {
        var principal = request.getUserPrincipal();
        var variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        if (principal == null || !(variables instanceof java.util.Map<?, ?> path)
                || !(path.get("agentId") instanceof String id)) return;
        try { audit.record(id, principal.getName(), reason); }
        catch (RuntimeException ex) {
            org.slf4j.LoggerFactory.getLogger(AgentMemoryAdvice.class).warn("记忆操作拒绝审计未写入，原因码={}", reason);
        }
    }

    @Override
    public boolean supports(MethodParameter parameter, Type type, Class<? extends HttpMessageConverter<?>> converter) {
        return parameter.getContainingClass() != AgentConversationController.class || type == AgentConversationCreateRequest.class;
    }

    @Override
    public HttpInputMessage beforeBodyRead(HttpInputMessage input, MethodParameter parameter, Type type,
                                          Class<? extends HttpMessageConverter<?>> converter) throws IOException {
        int max = 8 * 1024 * 1024;
        byte[] raw = input.getBody().readNBytes(max + 1);
        try {
            if (raw.length > max) throw new IllegalArgumentException();
            json.readerFor(parameter.getParameterType()).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION).readValue(raw);
        } catch (RuntimeException ex) {
            throw new HttpMessageNotReadableException("请求包含未知字段或格式错误", input);
        }
        return new HttpInputMessage() {
            @Override public HttpHeaders getHeaders() { return input.getHeaders(); }
            @Override public InputStream getBody() { return new ByteArrayInputStream(raw); }
        };
    }

    @ExceptionHandler(AgentMemoryException.class)
    public ResponseEntity<ApiResponse<Void>> memory(AgentMemoryException error, HttpServletRequest request) {
        record(rejections, request, error.code());
        return ResponseEntity.status(error.status()).body(ApiResponse.failure(error.getMessage()));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> invalidBody(HttpServletRequest request) {
        if (request.getRequestURI().contains("/memory")) record(rejections, request, "INVALID_ENTRY");
        return ResponseEntity.badRequest().body(ApiResponse.failure("INVALID_ENTRY 请求包含未知字段或格式错误"));
    }

    @RestControllerAdvice(assignableTypes = {AgentMemoryController.class, AgentMemoryGrantController.class,
            AgentMemoryMigrationController.class})
    @Order(Ordered.HIGHEST_PRECEDENCE + 1)
    public static class Management {
        private final AgentMemoryRejections rejections;
        public Management(AgentMemoryRejections rejections) { this.rejections = rejections; }
        @ExceptionHandler(AccessDeniedException.class)
        public ResponseEntity<ApiResponse<Void>> forbidden(HttpServletRequest request) {
            record(rejections, request, "SCOPE_DENIED");
            return ResponseEntity.status(403).body(ApiResponse.failure("SCOPE_DENIED 无权访问该记忆范围"));
        }

        @ExceptionHandler({IllegalArgumentException.class, MethodArgumentNotValidException.class,
                org.springframework.beans.TypeMismatchException.class})
        public ResponseEntity<ApiResponse<Void>> invalid(HttpServletRequest request) {
            record(rejections, request, "INVALID_ENTRY");
            return ResponseEntity.badRequest().body(ApiResponse.failure("INVALID_ENTRY 请核对参数和业务范围"));
        }

        @ExceptionHandler(Exception.class)
        public ResponseEntity<ApiResponse<Void>> unavailable(HttpServletRequest request) {
            record(rejections, request, "MEMORY_STORE_UNAVAILABLE");
            return ResponseEntity.status(503).body(ApiResponse.failure("MEMORY_STORE_UNAVAILABLE 记忆服务暂不可用"));
        }
    }
}
