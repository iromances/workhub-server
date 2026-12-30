package cn.aslight.workhub.model.intake;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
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

    /** 序号从 1 开始，由服务端按实时原单定位，调用方不能指定素材或附件表主键。 */
    public record AttachmentLookup(
            @NotBlank @Pattern(regexp = "[0-9]{1,64}", message = "请输入有效的审批编号") String approvalCode,
            @NotBlank @Pattern(regexp = "[0-9a-f]{64}", message = "请重新预览审批单") String fingerprint,
            @Positive(message = "附件序号无效") int position,
            Boolean pdfFirstPage) {
        public AttachmentLookup(String approvalCode, String fingerprint, int position) {
            this(approvalCode, fingerprint, position, null);
        }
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
     * 企微审批单的正文（REQ-47e72fa4 v1.2），都是解析后的展示值：提单部门、表单字段、审批意见、流程备注、附件。
     * v1.3 起附件是同步任务下载入库的文件，见 {@link Attachment}。不含素材标识。
     */
    public record Content(String department, List<IntakeStructuredField> fields, List<String> opinions,
                          List<String> comments, List<Attachment> attachments) {
    }

    /**
     * 企微审批同步入库的一个附件（REQ-47e72fa4 v1.3）。attachmentId 是附件表的主键，用它经
     * get_intake_attachment 读正文、经 download_intake_attachment 下载原件。status 取 SYNCED、FAILED、PENDING、
     * OVERSIZED。OVERSIZED 表示企微明确报 830002，仅显示名称和说明，没有原件或 attachmentId。
     */
    public record Attachment(String fileName, Long attachmentId, Long fileSize, String fileSha256, String status,
                             String note) {
    }

    /** 正文与附件的同步状态，code 是同步表 content_status 的取值。 */
    public enum ContentStatus {
        /** 还没按当前口径读过正文与附件，同步任务会立即补读。 */
        PENDING(0),
        /** 正文与附件都已同步。 */
        SYNCED(1),
        /** 企微返回的数据解析失败，没有正文；详情变化后会再读。 */
        FAILED(2),
        /** 有附件未同步成功，满 1 小时后重试。 */
        PARTIAL(3),
        /** 有附件重试后仍未同步，不再自动重试；详情变化后会再读。 */
        INCOMPLETE(4);

        public final int code;

        ContentStatus(int code) {
            this.code = code;
        }

        public static ContentStatus of(int code) {
            for (ContentStatus status : values()) {
                if (status.code == code) {
                    return status;
                }
            }
            throw new IllegalArgumentException("未知的正文同步状态：" + code);
        }
    }

    /** 同步表里的一张单：概要、正文与同步状态。正文没同步或解析失败时 content 为 null，看 contentStatus 区分。 */
    public record Synced(Summary summary, Content content, ContentStatus contentStatus) {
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

    /**
     * restricted 为 true 表示这个人没有需求录入权限，只能看自己是审批人的单（REQ-d4ba7da5）：
     * 此时按「我」筛，不返回候选审批人；没绑定企微账号时 items 为空。
     */
    public record Page(List<Summary> items, String nextCursor, List<Approver> approvers, Approver me, SyncState sync,
                       boolean restricted) {
        public Page(List<Summary> items, String nextCursor, List<Approver> approvers, Approver me, SyncState sync) {
            this(items, nextCursor, approvers, me, sync, false);
        }

        public Page(List<Summary> items, String nextCursor) {
            this(items, nextCursor, List.of(), null, null, false);
        }
    }

    /** 立即同步的结果。skipped 为 true 表示本轮没有执行，各计数为 0。 */
    public record SyncResult(boolean skipped, String message, Long finishedAt, int created, int updated, int failed,
                             boolean historyComplete, Long historyCoveredUntil) {
    }

    /** position 从 1 开始，按原单顺序定位同名文件。说明项没有附件 ID 或下载地址。 */
    public record AttachmentNotice(int position, String fileName, String note) {}

    /**
     * suggestedOwnerUserName、suggestedTesterUserName（REQ-d4ba7da5）由表单的「开发负责人」「质量负责人」两栏
     * 换算成 WorkHub 账号；没填、没有账号或重名时为空。
     */
    public record Preview(Summary summary, String department, List<IntakeStructuredField> fields,
                          List<String> opinions, List<String> comments, List<String> attachments, String fingerprint,
                          List<AttachmentNotice> attachmentNotices,
                          String suggestedOwnerUserName, String suggestedTesterUserName) {
        public Preview(Summary summary, String department, List<IntakeStructuredField> fields,
                       List<String> opinions, List<String> comments, List<String> attachments, String fingerprint,
                       List<AttachmentNotice> attachmentNotices) {
            this(summary, department, fields, opinions, comments, attachments, fingerprint, attachmentNotices, null, null);
        }

        public Preview(Summary summary, String department, List<IntakeStructuredField> fields,
                       List<String> opinions, List<String> comments, List<String> attachments, String fingerprint) {
            this(summary, department, fields, opinions, comments, attachments, fingerprint, List.of());
        }
    }
}
