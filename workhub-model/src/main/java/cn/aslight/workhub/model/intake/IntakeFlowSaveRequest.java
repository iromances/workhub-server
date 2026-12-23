package cn.aslight.workhub.model.intake;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 保存节点链的请求（REQ-d4ba7da5，Design 3.3）。每次保存产生一个新版本并启用它。
 * nodes 的顺序就是审批顺序；approverSource 取 FIXED（固定成员）或 DEV_OWNER（这张单的开发负责人，不填 approvers）。
 */
public record IntakeFlowSaveRequest(@NotEmpty(message = "至少配置一个审批节点") @Valid List<Node> nodes) {

    public record Node(@NotBlank(message = "节点名不能为空") @Size(max = 64, message = "节点名最长 64 个字符") String name,
                       @NotBlank(message = "请选择审批方式") String approveMode,
                       @NotBlank(message = "请选择审批人来源") String approverSource,
                       List<@Size(max = 64) String> approvers) {
    }
}
