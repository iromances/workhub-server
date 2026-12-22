package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.WecomApprovalSyncMapper;
import cn.aslight.workhub.integration.wecom.WecomContactClient;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.model.intake.WecomApprovalRecordEntity;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** REQ-47e72fa4 v1.3：未录入需求清单的企微审批附件的归属校验，以及入库、清理的委派。 */
class WecomApprovalAttachmentsTest {
    private static final String GROUP = "wecom.approval";

    private final AttachmentService attachments = mock(AttachmentService.class);
    private final WecomApprovalSyncMapper approvals = mock(WecomApprovalSyncMapper.class);
    private final SysConfigService config = mock(SysConfigService.class);
    private final WecomApprovalAttachments service =
            new WecomApprovalAttachments(attachments, approvals,
                    new WecomApprovalAccess(config, new WecomApprovalDirectory(mock(WecomContactClient.class))));
    private final AttachmentEntity attachment = new AttachmentEntity();
    private final WecomApprovalRecordEntity row = new WecomApprovalRecordEntity();

    @BeforeEach
    void setUp() {
        attachment.setId(501L);
        attachment.setBizType(AttachmentService.WECOM_APPROVAL_ATTACHMENT);
        attachment.setBizId(7L);
        row.setId(7L);
        row.setApprovalCode("2026121800011");
        row.setTemplateType("DEVELOPMENT");
        when(config.findPlainValue(GROUP, "enabled")).thenReturn("true");
        when(config.findPlainValue(GROUP, "developmentTemplateId")).thenReturn("dev");
        when(config.requirePlainValue(GROUP, "corpId")).thenReturn("demo");
        when(config.requireSecretValue(GROUP, "secret")).thenReturn("mock-only");
        when(approvals.findById(7L)).thenReturn(row);
    }

    @Test
    void requiresTheAttachmentToBelongToASyncedApprovalOfAnEnabledTemplate() {
        assertSame(row, service.require(attachment, null), "不传审批编号时只校验附件确实是某张同步单的");
        assertSame(row, service.require(attachment, "2026121800011"));
        assertEquals("附件不属于该审批编号",
                assertThrows(IllegalArgumentException.class, () -> service.require(attachment, "2026121800012")).getMessage());
        assertEquals("附件不属于该审批编号",
                assertThrows(IllegalArgumentException.class, () -> service.require(attachment, "SP-1")).getMessage());

        // 与 MCP 回退查同步表同一口径：这张单的模板停用、全部模板停用、功能关闭后都不再提供
        when(config.findPlainValue(GROUP, "operationsTemplateId")).thenReturn("ops");
        when(config.findPlainValue(GROUP, "developmentTemplateId")).thenReturn(null);
        assertEquals("该审批单的审批模板未启用",
                assertThrows(IllegalArgumentException.class, () -> service.require(attachment, null)).getMessage());
        when(config.findPlainValue(GROUP, "operationsTemplateId")).thenReturn(null);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.require(attachment, null))
                .getMessage().contains("至少启用一个模板"));
        when(config.findPlainValue(GROUP, "developmentTemplateId")).thenReturn("dev");
        when(config.findPlainValue(GROUP, "enabled")).thenReturn("false");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.require(attachment, null))
                .getMessage().contains("尚未启用"));
    }

    @Test
    void rejectsAttachmentsOfOtherBusinessAndAttachmentsWhoseSyncRowIsGone() {
        assertTrue(WecomApprovalAttachments.owns(attachment));
        assertFalse(WecomApprovalAttachments.owns(null));
        attachment.setBizType(AttachmentService.INTAKE_ATTACHMENT);
        assertFalse(WecomApprovalAttachments.owns(attachment), "需求附件不走这条校验");
        assertEquals("附件不属于企微审批同步记录",
                assertThrows(IllegalArgumentException.class, () -> service.require(attachment, null)).getMessage());
        verifyNoInteractions(approvals, config);

        attachment.setBizType(AttachmentService.WECOM_APPROVAL_ATTACHMENT);
        attachment.setBizId(null);
        assertEquals("附件不属于企微审批同步记录",
                assertThrows(IllegalArgumentException.class, () -> service.require(attachment, null)).getMessage());
        attachment.setBizId(8L);
        assertEquals("附件所属的企微审批同步记录不存在",
                assertThrows(IllegalArgumentException.class, () -> service.require(attachment, null)).getMessage());
    }

    @Test
    void delegatesStoringAndDeletingToTheAttachmentService() {
        byte[] bytes = {1, 2, 3};
        var saved = new AttachmentService.StoredAttachment(501L, 3L, "abc");
        when(attachments.saveWecomApprovalAttachment(7L, "需求说明.pdf", "application/pdf", bytes)).thenReturn(saved);
        assertSame(saved, service.store(7L, "需求说明.pdf", "application/pdf", bytes));

        service.delete(7L, 501L);
        verify(attachments).deleteWecomApprovalAttachment(7L, 501L);
    }
}
