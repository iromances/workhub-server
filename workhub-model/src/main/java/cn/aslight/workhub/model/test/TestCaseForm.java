package cn.aslight.workhub.model.test;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 新建用例的表单（REQ-e28a2785）。优先级、类型传编码（P0–P3、FUNCTION / API / UI / PERFORMANCE / SECURITY），
 * 留空分别是 P1 和 FUNCTION。
 */
public record TestCaseForm(@NotBlank @Size(max = 32) String businessLineCode,
                           @Size(max = 128) String systemName,
                           Long moduleId,
                           @NotBlank @Size(max = 300) String title,
                           @Size(max = 5000) String preconditions,
                           @NotNull @Size(min = 1, max = 20) List<@Valid TestCaseStep> steps,
                           @Size(max = 5000) String expectedResult,
                           @Size(max = 2000) String dataRequirements,
                           @Size(max = 8) String priority,
                           @Size(max = 16) String caseType,
                           @Size(max = 64) String ownerUserName) {
}
