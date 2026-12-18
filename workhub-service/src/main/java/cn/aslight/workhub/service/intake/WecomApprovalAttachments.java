package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.WecomApprovalSyncMapper;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.model.intake.WecomApprovalRecordEntity;
import cn.aslight.workhub.service.attachment.AttachmentService;
import org.springframework.stereotype.Service;

/**
 * 未收录企微审批的附件（REQ-47e72fa4 v1.3）。文件由同步任务从企微下载后存进附件表，
 * 业务类型 {@link AttachmentService#WECOM_APPROVAL_ATTACHMENT}，业务 ID 指向企微审批同步表的主键。
 * 同步任务用它入库与清理；MCP 的两个附件工具用它校验归属。
 */
@Service
public class WecomApprovalAttachments {
    private static final String NOT_APPROVAL_ATTACHMENT = "附件不属于企微审批同步记录";
    private final AttachmentService attachments;
    private final WecomApprovalSyncMapper approvals;
    private final WecomApprovalAccess access;

    public WecomApprovalAttachments(AttachmentService attachments, WecomApprovalSyncMapper approvals,
                                    WecomApprovalAccess access) {
        this.attachments = attachments;
        this.approvals = approvals;
        this.access = access;
    }

    /** 是不是未收录企微审批的附件。 */
    public static boolean owns(AttachmentEntity attachment) {
        return attachment != null && AttachmentService.WECOM_APPROVAL_ATTACHMENT.equals(attachment.getBizType());
    }

    /**
     * 校验归属并返回所属的同步单，与 MCP 回退查同步表同一口径：企微审批导入已启用、审批模板仍启用。
     * 传了审批编号时必须与同步单一致。不满足时抛 IllegalArgumentException。
     */
    public WecomApprovalRecordEntity require(AttachmentEntity attachment, String approvalCode) {
        if (!owns(attachment) || attachment.getBizId() == null || attachment.getBizId() <= 0) {
            throw new IllegalArgumentException(NOT_APPROVAL_ATTACHMENT);
        }
        WecomApprovalRecordEntity row = approvals.findById(attachment.getBizId());
        if (row == null) {
            throw new IllegalArgumentException("附件所属的企微审批同步记录不存在");
        }
        if (approvalCode != null && !approvalCode.equals(row.getApprovalCode())) {
            throw new IllegalArgumentException("附件不属于该审批编号");
        }
        if (!access.require().templates().containsKey(row.getTemplateType())) {
            throw new IllegalArgumentException("该审批单的审批模板未启用");
        }
        return row;
    }

    /** 同步任务下载到一个附件后入库，返回附件 ID、大小与摘要。 */
    public AttachmentService.StoredAttachment store(Long approvalId, String fileName, String contentType, byte[] bytes) {
        return attachments.saveWecomApprovalAttachment(approvalId, fileName, contentType, bytes);
    }

    /** 删除详情里已不再引用的附件文件。 */
    public void delete(Long approvalId, Long attachmentId) {
        attachments.deleteWecomApprovalAttachment(approvalId, attachmentId);
    }
}
