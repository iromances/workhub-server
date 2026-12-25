package cn.aslight.workhub.controller.im;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.service.im.ImAgentClientException;
import cn.aslight.workhub.service.im.ImAgentClientException.Category;
import cn.aslight.workhub.service.im.ImBindingService;
import cn.aslight.workhub.service.im.ImIdentityService;
import org.springframework.context.MessageSourceResolvable;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindingResult;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.Map;

/**
 * Agent 接入相关接口（cn.aslight.workhub.controller.im 包）专用的异常处理（REQ-f28567e3 T-03）。
 * 失败时 HTTP 状态表达含义，响应沿用 ApiResponse，data 里带机器可读的 errorCode（Design 3.2）。
 * 只作用于本包的控制器，不改 {@code GlobalExceptionHandler} 的现有映射；
 * 这里没有接住的异常（例如方法权限的 AccessDeniedException）仍由全局处理器返回。
 */
@RestControllerAdvice(basePackages = "cn.aslight.workhub.controller.im")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ImExceptionHandler {

    @ExceptionHandler(ImIntegrationException.class)
    public ResponseEntity<ApiResponse<Map<String, String>>> integration(ImIntegrationException ex) {
        return ResponseEntity.status(ex.status())
                .body(new ApiResponse<>(1, ex.getMessage(), ImIntegrationException.errorData(ex.code())));
    }

    /** 登录态的账号对应：该平台用户或该账号已经对应过，409（Design 3.4）。 */
    @ExceptionHandler(ImIdentityService.AlreadyMappedException.class)
    public ResponseEntity<ApiResponse<Map<String, String>>> alreadyMapped(ImIdentityService.AlreadyMappedException ex) {
        return integration(ImIntegrationException.identityAlreadyMapped(ex.getMessage()));
    }

    /**
     * 绑定操作失败（T-05）。服务层看不到接口层的错误码类，抛的是自己的 BindingException，由这里换算成
     * Design 3.2 的 HTTP 状态和 errorCode。
     */
    @ExceptionHandler(ImBindingService.BindingException.class)
    public ResponseEntity<ApiResponse<Map<String, String>>> binding(ImBindingService.BindingException ex) {
        return integration(switch (ex.code()) {
            case OWNER_NOT_FOUND -> ImIntegrationException.ownerNotFound(ex.getMessage());
            case OWNER_FORBIDDEN -> ImIntegrationException.ownerForbidden(ex.getMessage());
            case AGENT_ALREADY_BOUND -> ImIntegrationException.agentAlreadyBound(ex.getMessage());
            case TOKEN_INVALID -> ImIntegrationException.tokenInvalid(ex.getMessage());
            case AGENT_NOT_FOUND -> ImIntegrationException.agentNotFound(ex.getMessage());
        });
    }

    /**
     * 调接入平台失败。密钥被平台拒掉是 422 AGENT_TOKEN_INVALID；其余类别（连不上、超时、平台报错、返回认不出）都按调不通处理，
     * 502 AGENT_UNREACHABLE。异常消息里不含密钥和平台返回的原文，可以直接返回。
     */
    @ExceptionHandler(ImAgentClientException.class)
    public ResponseEntity<ApiResponse<Map<String, String>>> client(ImAgentClientException ex) {
        return integration(ex.category() == Category.TOKEN_INVALID
                ? ImIntegrationException.tokenInvalid(ex.getMessage())
                : ImIntegrationException.unreachable(ex.getMessage()));
    }

    /** 参数不合法：400，errorCode 为 AGENT_VALIDATION_FAILED。消息与全局处理器的写法一致。 */
    @ExceptionHandler({MethodArgumentNotValidException.class, BindException.class, HttpMessageNotReadableException.class,
            MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class,
            HandlerMethodValidationException.class, IllegalArgumentException.class})
    public ResponseEntity<ApiResponse<Map<String, String>>> invalid(Exception ex) {
        return integration(ImIntegrationException.invalid(message(ex)));
    }

    private static String message(Exception ex) {
        if (ex instanceof MethodArgumentNotValidException validation) {
            return fieldError(validation.getBindingResult());
        }
        if (ex instanceof BindException binding) {
            return fieldError(binding.getBindingResult());
        }
        if (ex instanceof HttpMessageNotReadableException) {
            return "请求体格式不合法";
        }
        if (ex instanceof MissingServletRequestParameterException missing) {
            return missing.getParameterName() + " 不能为空";
        }
        if (ex instanceof MethodArgumentTypeMismatchException mismatch) {
            return mismatch.getName() + " 格式不正确";
        }
        if (ex instanceof HandlerMethodValidationException validation) {
            // 直接标在请求参数上的约束（例如 @RequestParam 上的 @Size）
            return validation.getAllErrors().stream()
                    .findFirst()
                    .map(MessageSourceResolvable::getDefaultMessage)
                    .orElse("参数不合法");
        }
        return ex.getMessage() == null ? "参数不合法" : ex.getMessage();
    }

    private static String fieldError(BindingResult binding) {
        return binding.getFieldErrors().stream()
                .findFirst()
                .map(error -> error.getField() + " " + error.getDefaultMessage())
                .orElse("参数校验失败");
    }
}
