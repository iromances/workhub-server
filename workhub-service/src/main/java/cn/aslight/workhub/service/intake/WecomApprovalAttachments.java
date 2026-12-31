package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.WecomApprovalSyncMapper;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.model.intake.WecomApprovalRecordEntity;
import cn.aslight.workhub.service.attachment.AttachmentService;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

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

    /** 只读取当前审批记录中仍被同一素材引用的文件。AttachmentService 会校验实际内容的完整性。 */
    byte[] read(Long approvalId, WecomApprovalContent.StoredAttachment item, int limit) {
        if (approvalId == null || item.attachmentId() == null || item.fileSize() == null
                || item.fileSize() <= 0 || item.fileSize() > limit) {
            throw new IllegalArgumentException("审批附件不可用或超过 20 MB");
        }
        var file = attachments.loadAsResource(item.attachmentId());
        var entity = file.entity();
        if (!owns(entity) || !approvalId.equals(entity.getBizId()) || !item.attachmentId().equals(entity.getId())
                || !item.fileSize().equals(entity.getFileSize()) || !Objects.equals(item.fileSha256(), entity.getFileSha256())) {
            throw new IllegalArgumentException("审批附件已变更，请重新预览");
        }
        try {
            return file.resource().getContentAsByteArray();
        } catch (IOException ex) {
            throw new IllegalArgumentException("审批附件读取失败，请重新预览");
        }
    }

    /** 只允许已识别的二进制格式内嵌预览，不采信扩展名或上游 Content-Type。 */
    static String previewType(byte[] bytes) {
        String header = new String(bytes, 0, Math.min(12, bytes.length), StandardCharsets.ISO_8859_1);
        if (header.startsWith("\u0089PNG\r\n\u001a\n")) {
            return "image/png";
        }
        if (header.startsWith("\u00ff\u00d8\u00ff")) {
            return "image/jpeg";
        }
        if (header.startsWith("GIF87a") || header.startsWith("GIF89a")) {
            return "image/gif";
        }
        if (header.startsWith("RIFF") && header.startsWith("WEBP", 8)) {
            return "image/webp";
        }
        if (header.startsWith("%PDF-")) {
            return "application/pdf";
        }
        return "application/octet-stream";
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
