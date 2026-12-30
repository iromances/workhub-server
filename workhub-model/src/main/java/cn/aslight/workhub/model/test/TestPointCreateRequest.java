package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 手工加一个测试点（REQ-e28a2785）。只有标题必填，其余都可以后补。
 */
public record TestPointCreateRequest(@NotBlank @Size(max = 300) String title,
                                     @Size(max = 5000) String description,
                                     @Size(max = 128) String moduleName,
                                     @Size(max = 500) String requirementSource,
                                     @Size(max = 16) String sceneType,
                                     @Size(max = 16) String riskLevel) {
}
