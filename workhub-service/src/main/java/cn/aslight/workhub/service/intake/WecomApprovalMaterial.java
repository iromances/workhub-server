package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.project.BusinessLineEntity;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** 仅从已复核的原单填充正式字段。表单正文中的换行和同名文本不能改变归属或编号。 */
final class WecomApprovalMaterial {
    static final String SOURCE = "企微审批导入";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss");

    private WecomApprovalMaterial() {
    }

    static boolean imported(IntakeRecordEntity record) {
        return SOURCE.equals(record.getSourceType()) && record.getExternalMessageId() != null
                && record.getExternalMessageId().startsWith("WECOM:");
    }

    static List<IntakeStructuredField> apply(IntakeRecordEntity entity, WecomApproval.Preview preview,
                                             BusinessLineEntity line) {
        var summary = preview.summary();
        LocalDateTime submitted = LocalDateTime.ofInstant(Instant.ofEpochSecond(summary.applyTime()),
                ZoneId.of("Asia/Shanghai"));
        entity.setApprovalCode(summary.approvalCode());
        entity.setApprovalTitle(summary.templateName());
        entity.setApprovalStatus(summary.status() == 2 ? "已通过" : "审批中");
        entity.setSubmittedAt(submitted);
        entity.setProposerName(summary.applicant());
        entity.setDepartment(preview.department());
        entity.setRequirementType("DEVELOPMENT".equals(summary.templateType()) ? "研发需求" : "数据提取/运维");
        entity.setBusinessLineCode(line.getBusinessLineCode());
        entity.setBusinessLine(line.getBusinessLineName());
        String name = value(preview, "需求名称", "需求标题", "事项名称");
        if (name != null && name.length() <= 255) {
            entity.setRequirementName(name);
        }
        entity.setRequirementSummary(value(preview, "需求简介", "需求描述", "需求说明", "需求内容", "事项说明"));
        entity.setRemark(value(preview, "备注", "补充说明"));

        List<IntakeStructuredField> fields = new ArrayList<>();
        fields.add(new IntakeStructuredField("审批编号", summary.approvalCode()));
        fields.add(new IntakeStructuredField("审批标题", summary.templateName()));
        fields.add(new IntakeStructuredField("审批状态", entity.getApprovalStatus()));
        fields.add(new IntakeStructuredField("提交时间", submitted.format(TIME)));
        fields.add(new IntakeStructuredField("提出人", summary.applicant()));
        fields.add(new IntakeStructuredField("所在部门", preview.department()));
        fields.add(new IntakeStructuredField("需求类型", entity.getRequirementType()));
        fields.addAll(preview.fields());
        preview.opinions().forEach(item -> fields.add(new IntakeStructuredField("审批意见", item)));
        preview.comments().forEach(item -> fields.add(new IntakeStructuredField("流程备注", item)));
        preview.attachments().forEach(item -> fields.add(new IntakeStructuredField("企微附件", item)));
        String raw = fields.stream().map(field -> field.label() + "：" + field.value()).collect(Collectors.joining("\n"));
        if (raw.getBytes(StandardCharsets.UTF_8).length > 65535) {
            throw new IllegalArgumentException("审批正文超过存储上限，请核对原单");
        }
        entity.setRawContent(raw);
        return fields;
    }

    private static String value(WecomApproval.Preview preview, String... names) {
        Set<String> labels = Set.of(names);
        return preview.fields().stream().filter(field -> labels.contains(field.label()))
                .map(IntakeStructuredField::value).filter(text -> text != null && !text.isBlank())
                .findFirst().orElse(null);
    }
}
