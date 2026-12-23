package cn.aslight.workhub.model.intake;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;

/**
 * 保存阶段处理人的请求（REQ-d4ba7da5，Design 3.3）。handlers 必须覆盖该需求类型的全部阶段动作，多一个少一个都报错。
 * handlerRole 取 APPLICANT、DEV_OWNER、TEST_OWNER、ANY。
 */
public record IntakeStageHandlerSaveRequest(@NotEmpty(message = "阶段处理人不能为空") @Valid List<Item> handlers) {

    public record Item(@NotBlank(message = "动作码不能为空") String actionCode,
                       @NotBlank(message = "请选择处理人") String handlerRole) {
    }
}
