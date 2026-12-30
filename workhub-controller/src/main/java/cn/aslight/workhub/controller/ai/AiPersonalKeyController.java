package cn.aslight.workhub.controller.ai;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ai.AiPersonalKeyDeleteResponse;
import cn.aslight.workhub.model.ai.AiPersonalKeyResponse;
import cn.aslight.workhub.model.ai.AiPersonalKeySaveRequest;
import cn.aslight.workhub.model.ai.AiPersonalKeyTestRequest;
import cn.aslight.workhub.model.ai.AiPersonalKeyTestResponse;
import cn.aslight.workhub.service.ai.AiPersonalKeyService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.core.Authentication;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 个人 AI 密钥接口（REQ-d3447596）：登录即可，只操作本人数据，与个人访问令牌一致。
 * 请求体里的明文只在本次请求内使用，任何响应都不回显。
 */
@RestController
@RequestMapping("/api/ai/personal-key")
public class AiPersonalKeyController {

    private final AiPersonalKeyService aiPersonalKeyService;

    public AiPersonalKeyController(AiPersonalKeyService aiPersonalKeyService) {
        this.aiPersonalKeyService = aiPersonalKeyService;
    }

    /** 是否已登记、掩码、更新时间、最近使用时间、功能是否开启；本人的私有员工清单与各自当前密钥来源；公共 AI 密钥是否已填写。 */
    @GetMapping
    public ApiResponse<AiPersonalKeyResponse> context(Authentication authentication) {
        return ApiResponse.success(aiPersonalKeyService.context(authentication.getName()));
    }

    /** 登记或替换，版本加一。 */
    @PutMapping
    public ApiResponse<AiPersonalKeyResponse> save(@Valid @RequestBody AiPersonalKeySaveRequest request,
                                                    Authentication authentication,
                                                    HttpServletRequest httpRequest) {
        return ApiResponse.success(aiPersonalKeyService.save(
                authentication.getName(),
                request.apiKey(),
                clientIp(httpRequest)
        ));
    }

    /** 删除。返回归属人为本人的私有员工数，删除后他们在 ZCode 通道无法执行，直到重新登记。 */
    @DeleteMapping
    public ApiResponse<AiPersonalKeyDeleteResponse> delete(Authentication authentication,
                                                            HttpServletRequest httpRequest) {
        return ApiResponse.success(aiPersonalKeyService.delete(authentication.getName(), clientIp(httpRequest)));
    }

    /** 验证草稿密钥：向 AIServer 发一条 max_tokens=1 的请求并返回状态码。不保存，记审计。 */
    @PostMapping("/test")
    public ApiResponse<AiPersonalKeyTestResponse> test(@Valid @RequestBody AiPersonalKeyTestRequest request,
                                                       Authentication authentication,
                                                       HttpServletRequest httpRequest) {
        return ApiResponse.success(aiPersonalKeyService.test(
                authentication.getName(),
                request.apiKey(),
                request.providerConfigId(),
                clientIp(httpRequest)
        ));
    }

    /**
     * 验证已保存的公共 AI 密钥：库里那把直接发最小请求并返回状态码，页面上不用把明文再带回来。
     * 与在「我的」里填写公共密钥是同一批人：能改系统配置的管理员。
     */
    @PostMapping("/public-key/test")
    @PreAuthorize("hasAuthority('system:config:update') or hasAuthority('system:config:manage')")
    public ApiResponse<AiPersonalKeyTestResponse> testPublicKey(Authentication authentication,
                                                                HttpServletRequest httpRequest) {
        return ApiResponse.success(aiPersonalKeyService.testPublicKey(authentication.getName(), clientIp(httpRequest)));
    }

    private String clientIp(HttpServletRequest request) {
        String forwardedFor = request.getHeader("X-Forwarded-For");
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            return forwardedFor.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
