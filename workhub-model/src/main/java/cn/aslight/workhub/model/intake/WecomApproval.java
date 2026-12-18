package cn.aslight.workhub.model.intake;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 原生审批导入接口。预览不向浏览器传递素材标识或上游凭据。 */
public final class WecomApproval {
    private WecomApproval() {
    }

    /**
     * approverUserid 为空表示不限审批人；mineOnly 为 true 时按当前登录人绑定的企微账号筛选，优先于 approverUserid。
     * alreadyImported 为空时保留全部单据。
     */
    public record Search(String templateType, Long startTime, Long endTime, @Size(max = 4096) String cursor,
                         Boolean alreadyImported,
                         @Size(max = 64) @Pattern(regexp = "|[A-Za-z0-9_.@-]{1,64}", message = "审批人账号无效") String approverUserid,
                         Boolean mineOnly) {
        public Search(String templateType, Long startTime, Long endTime, String cursor) {
            this(templateType, startTime, endTime, cursor, null, null, null);
        }

        public Search(String templateType, Long startTime, Long endTime, String cursor, Boolean alreadyImported) {
            this(templateType, startTime, endTime, cursor, alreadyImported, null, null);
        }
    }

    public record Lookup(@NotBlank @Pattern(regexp = "[0-9]{1,64}", message = "请输入有效的审批编号") String approvalCode) {
    }

    public record Import(@NotBlank @Pattern(regexp = "[0-9]{1,64}", message = "请输入有效的审批编号") String approvalCode,
                         @NotBlank @Pattern(regexp = "[0-9a-f]{64}", message = "请重新预览审批单") String fingerprint,
                         @NotBlank(message = "请选择业务线") @Size(max = 32) String businessLineCode,
                         @NotBlank(message = "请选择研发负责人") @Size(max = 64) String developmentOwnerUserName,
                         String developmentStandard, @Size(max = 64) String aiAgentId) {
    }

    public record Summary(String approvalCode, String templateType, String templateName, long applyTime,
                          int status, String applicant, boolean alreadyImported) {
    }

    /**
     * 企微审批单的正文（REQ-47e72fa4 v1.2），都是解析后的展示值：提单部门、表单字段、审批意见、流程备注、附件文件名。
     * 同步表按这个结构保存 JSON；不含素材标识和附件文件内容。
     */
    public record Content(String department, List<IntakeStructuredField> fields, List<String> opinions,
                          List<String> comments, List<String> attachments) {
    }

    /** 同步表里的一张单：概要加正文。正文还没同步到同步表时 content 为 null。 */
    public record Synced(Summary summary, Content content) {
    }

    /** 同步表里查出来的一行，id 用于翻页定位。组件顺序须与 Mapper 的列顺序一致。 */
    public record Stored(String approvalCode, String templateType, String templateName, long applyTime, int status,
                         String applicantName, boolean alreadyImported, long id) {
    }

    /** 审批人及出现的单数。组件顺序须与 Mapper 的列顺序一致。 */
    public record ApproverCount(String userid, long count) {
    }

    /** 绑定了某企微账号的 WorkHub 用户。组件顺序须与 Mapper 的列顺序一致。 */
    public record WecomUser(String userid, String userName, String displayName) {
    }

    public record Approver(String userid, String name) {
    }

    /** 同步状态。时间为 Unix 秒；从没同步过时 lastFinishedAt 为 null。 */
    public record SyncState(Long lastFinishedAt, String lastStatus, String lastMessage, boolean historyComplete,
                            Long historyCoveredUntil, boolean running) {
    }

    public record Page(List<Summary> items, String nextCursor, List<Approver> approvers, Approver me, SyncState sync) {
        public Page(List<Summary> items, String nextCursor) {
            this(items, nextCursor, List.of(), null, null);
        }
    }

    /** 立即同步的结果。skipped 为 true 表示本轮没有执行，各计数为 0。 */
    public record SyncResult(boolean skipped, String message, Long finishedAt, int created, int updated, int failed,
                             boolean historyComplete, Long historyCoveredUntil) {
    }

    public record Preview(Summary summary, String department, List<IntakeStructuredField> fields,
                          List<String> opinions, List<String> comments, List<String> attachments, String fingerprint) {
    }
}
