package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 用例的一步（REQ-e28a2785）：做什么、预期看到什么。{@code no} 由后端按顺序重排，前端传什么都可以。
 */
public record TestCaseStep(Integer no,
                           @NotBlank @Size(max = 1000) String action,
                           @Size(max = 1000) String expected) {
}
