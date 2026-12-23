package cn.aslight.workhub.model.intake;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 某个需求类型的审批流配置（REQ-d4ba7da5，Design 3.3）：当前启用的流程、阶段处理人、该类型的全部阶段动作。
 *
 * @param requirementTypeCode 类型码，接口路径里用它：DEVELOPMENT 研发需求、OPERATIONS 数据提取/运维
 * @param requirementType 需求类型，写给人看的，也是需求单与需求上存的值
 * @param flow 该类型最新的一个版本：停用后 enabled 为 false（页面据此区分「已停用」和「从未配置」）；从没配置过时为 null
 * @param handlers 阶段处理人；没保存过时空列表，此时所有动作退回「任何有权限的人」
 * @param actions 该类型的全部阶段动作，配置页按它逐行列出
 */
public record IntakeFlowConfigResponse(String requirementTypeCode,
                                       String requirementType,
                                       Flow flow,
                                       List<Handler> handlers,
                                       List<ActionOption> actions) {

    public record Flow(Long flowId,
                       Integer version,
                       Boolean enabled,
                       List<Node> nodes,
                       String updatedBy,
                       LocalDateTime updatedAt) {
    }

    /**
     * 一个审批节点。
     * @param seq 顺序，从 1 开始
     * @param approveMode OR 或签、AND 会签
     * @param approverSource FIXED 固定成员、DEV_OWNER 这张单的开发负责人
     * @param approvers 固定审批人；DEV_OWNER 节点为空列表
     */
    public record Node(Integer seq,
                       String name,
                       String approveMode,
                       String approverSource,
                       List<IntakeUserRef> approvers) {
    }

    /**
     * 一个阶段动作的处理人配置。
     * @param handlerRole APPLICANT 需求提出人、DEV_OWNER 研发负责人、TEST_OWNER 测试负责人、ANY 任何有权限的人
     */
    public record Handler(String actionCode,
                          String actionName,
                          String handlerRole,
                          String handlerRoleName,
                          String updatedBy,
                          LocalDateTime updatedAt) {
    }

    /** 配置页的一个可选阶段动作。 */
    public record ActionOption(String actionCode, String actionName) {
    }
}
