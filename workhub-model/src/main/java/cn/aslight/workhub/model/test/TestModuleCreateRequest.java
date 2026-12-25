package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 模块树的新建请求（REQ-e28a2785）：业务线和系统决定是哪棵树，{@code parentId} 为空或 0 表示顶层。
 */
public record TestModuleCreateRequest(@NotBlank @Size(max = 32) String businessLineCode,
                                      @NotBlank @Size(max = 128) String systemName,
                                      Long parentId,
                                      @NotBlank @Size(max = 128) String moduleName) {
}
