package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.intake.IntakeAttachmentSummary;
import cn.aslight.workhub.model.intake.IntakeStructuredData;
import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiGatewayRequest;
import cn.aslight.workhub.service.ai.AiGatewayResult;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 基于 Codex CLI 的结构化增强服务。
 */
@Component
public class CodexCliStructuredExtractor {

    private static final String USE_CASE_CODE = "intake.structured.extract";
    private static final java.util.Set<String> APPROVAL_CODE_LABELS = java.util.Set.of("审批编号", "单号", "审批单号");
    private static final java.util.Set<String> BRANCH_NAME_LABELS = java.util.Set.of("推荐研发分支", "研发分支名", "developmentBranchName");
    // 原生运维审批只需补名，沿用已有网关配置，限制模型输出以免重复识别原单。
    private static final String APPROVAL_NAME_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "requirementName": {
                  "type": ["string", "null"],
                  "description": "根据运维审批正文给出简明的需求名称，无法确定时返回 null。"
                }
              },
              "required": ["requirementName"],
              "additionalProperties": false
            }
            """;
    private static final String OUTPUT_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "category": { "type": ["string", "null"] },
                "approvalTitle": { "type": ["string", "null"] },
                "proposerName": { "type": ["string", "null"] },
                "approvalCode": { "type": ["string", "null"] },
                "submittedTime": { "type": ["string", "null"] },
                "requirementType": { "type": ["string", "null"], "enum": ["数据提取/运维", "研发需求", null] },
                "developmentBranchName": { "type": ["string", "null"] },
                "zentaoUrl": { "type": ["string", "null"] },
                "requirementName": { "type": ["string", "null"] },
                "requirementSummary": { "type": ["string", "null"] },
                "department": { "type": ["string", "null"] },
                "businessLine": { "type": ["string", "null"] },
                "remark": { "type": ["string", "null"] },
                "plannedDueDate": { "type": ["string", "null"] },
                "actualEffort": { "type": ["string", "null"] },
                "actualCompletedTime": { "type": ["string", "null"] },
                "acceptanceTime": { "type": ["string", "null"] },
                "projectHint": { "type": ["string", "null"] },
                "fields": {
                  "type": "array",
                  "items": {
                    "type": "object",
                    "properties": {
                      "label": { "type": "string" },
                      "value": { "type": "string" }
                    },
                    "required": ["label", "value"],
                    "additionalProperties": false
                  }
                }
              },
              "required": [
                "category",
                "approvalTitle",
                "proposerName",
                "approvalCode",
                "submittedTime",
                "requirementType",
                "developmentBranchName",
                "zentaoUrl",
                "requirementName",
                "requirementSummary",
                "department",
                "businessLine",
                "remark",
                "plannedDueDate",
                "actualEffort",
                "actualCompletedTime",
                "acceptanceTime",
                "projectHint",
                "fields"
              ],
              "additionalProperties": false
            }
            """;

    private final AiGatewayClient aiGatewayClient;
    private final ObjectMapper objectMapper;

    public CodexCliStructuredExtractor(AiGatewayClient aiGatewayClient, ObjectMapper objectMapper) {
        this.aiGatewayClient = aiGatewayClient;
        this.objectMapper = objectMapper;
    }

    public boolean isEnabled() {
        return aiGatewayClient.isConfigured(USE_CASE_CODE);
    }

    public CodexCliExtractionResult extract(String sourceChannel,
                                            String rawContent,
                                            List<AttachmentService.AttachmentFileContext> attachments,
                                            List<IntakeAttachmentSummary> attachmentSummaries) {
        return extract(sourceChannel, rawContent, attachments, attachmentSummaries, false);
    }

    CodexCliExtractionResult extract(String sourceChannel, String rawContent,
                                     List<AttachmentService.AttachmentFileContext> attachments,
                                     List<IntakeAttachmentSummary> attachmentSummaries, boolean approvalNameOnly) {
        if (!aiGatewayClient.isConfigured(USE_CASE_CODE)) {
            return CodexCliExtractionResult.failed("AI 场景未配置或已停用: " + USE_CASE_CODE);
        }

        try {
            var memoryImages = attachments == null ? List.<AttachmentService.AttachmentFileContext>of()
                    : attachments.stream().filter(this::isImage).filter(image -> image.fileContent() != null).toList();
            CodexCliInvocation invocation = buildInvocation(
                    sourceChannel,
                    rawContent,
                    attachments,
                    attachmentSummaries
            );
            if (memoryImages.isEmpty() && invocation.imagePaths().isEmpty()
                    && invocation.attachmentSummaries().isEmpty()
                    && isBlank(rawContent)) {
                return CodexCliExtractionResult.skipped();
            }
            AiGatewayResult result = aiGatewayClient.executeStructured(AiGatewayRequest.withVariables(
                    USE_CASE_CODE,
                    invocation.variables(),
                    invocation.workingDirectory(),
                    invocation.addDirs(),
                    invocation.imagePaths(),
                    approvalNameOnly ? APPROVAL_NAME_SCHEMA : OUTPUT_SCHEMA
            ).withImages(memoryImages));
            if (!result.succeeded()) {
                return CodexCliExtractionResult.failed(result.failureSummary());
            }
            IntakeStructuredData extracted = objectMapper.readValue(result.output(), IntakeStructuredData.class);
            if (approvalNameOnly) {
                // 企微原件可能包含其他审批截图，附件中的单号不能替代原生接口的编号。
                return CodexCliExtractionResult.succeeded(extracted);
            }
            // 模型读连续的 0 时会多读或少读一位；编号不符合审批单规则时不采用，交人工核对。
            String approvalCodeIssue = ApprovalCodeRule.check(extracted.approvalCode(), extracted.submittedTime());
            if (approvalCodeIssue != null) {
                return CodexCliExtractionResult.succeeded(withoutApprovalCode(extracted), approvalCodeIssue);
            }
            // 有截图却没读出编号按识别失败处理，原因写在错误摘要里；这次读出的其余字段不采用。
            if (ApprovalCodeRule.isMissing(extracted.approvalCode())
                    && (!memoryImages.isEmpty() || !invocation.imagePaths().isEmpty())) {
                return CodexCliExtractionResult.failed(ApprovalCodeRule.MISSING_CODE_FAILURE);
            }
            return CodexCliExtractionResult.succeeded(extracted);
        } catch (Exception ex) {
            return CodexCliExtractionResult.failed("AI 网关解析异常: " + summarizeException(ex));
        }
    }

    /** 编号未被采用：清空审批编号，以及由它拼出来的研发分支名（分支名随后按提交日期重新生成）。 */
    private IntakeStructuredData withoutApprovalCode(IntakeStructuredData structuredData) {
        List<IntakeStructuredField> fields = new ArrayList<>();
        for (IntakeStructuredField field : structuredData.fields() == null ? List.<IntakeStructuredField>of() : structuredData.fields()) {
            String label = field == null ? null : field.label();
            fields.add(label != null && (APPROVAL_CODE_LABELS.contains(label) || BRANCH_NAME_LABELS.contains(label))
                    ? new IntakeStructuredField(label, "")
                    : field);
        }
        return new IntakeStructuredData(
                structuredData.category(),
                structuredData.approvalTitle(),
                structuredData.proposerName(),
                structuredData.developmentOwnerUserName(),
                null,
                structuredData.submittedTime(),
                structuredData.requirementType(),
                null,
                structuredData.zentaoUrl(),
                structuredData.requirementName(),
                structuredData.requirementSummary(),
                structuredData.department(),
                structuredData.businessLine(),
                structuredData.businessLineCode(),
                structuredData.remark(),
                structuredData.plannedDueDate(),
                structuredData.plannedDevelopmentStartDate(),
                structuredData.plannedTestingStartDate(),
                structuredData.plannedReleaseDate(),
                structuredData.developmentStartedDate(),
                structuredData.actualEffort(),
                structuredData.testingStartedDate(),
                structuredData.actualCompletedTime(),
                structuredData.scheduledAcceptanceDate(),
                structuredData.actualTestingEffort(),
                structuredData.actualTestingCompletedDate(),
                structuredData.acceptanceTime(),
                structuredData.releasedTime(),
                structuredData.closedTime(),
                structuredData.closeReason(),
                structuredData.projectHint(),
                fields,
                structuredData.attachmentSummaries(),
                structuredData.sqlDraft()
        );
    }

    CodexCliInvocation buildInvocation(String sourceChannel,
                                       String rawContent,
                                       List<AttachmentService.AttachmentFileContext> attachments,
                                       List<IntakeAttachmentSummary> attachmentSummaries) {
        Path workingDirectory = Path.of("").toAbsolutePath().normalize();
        List<AttachmentService.AttachmentFileContext> safeAttachments = attachments == null ? List.of() : attachments;
        List<IntakeAttachmentSummary> safeSummaries = attachmentSummaries == null ? List.of() : attachmentSummaries;

        List<String> imagePaths = new ArrayList<>();
        Set<String> addDirs = new LinkedHashSet<>();
        for (AttachmentService.AttachmentFileContext attachment : safeAttachments) {
            if (!isImage(attachment) || attachment.fileContent() != null) {
                continue;
            }
            Path imagePath = Path.of(attachment.storagePath()).toAbsolutePath().normalize();
            imagePaths.add(imagePath.toString());
            if (!imagePath.startsWith(workingDirectory)) {
                Path parent = imagePath.getParent();
                if (parent != null) {
                    addDirs.add(parent.toString());
                }
            }
        }
        return new CodexCliInvocation(
                workingDirectory,
                List.copyOf(addDirs),
                imagePaths,
                safeSummaries,
                buildVariables(sourceChannel, rawContent, safeAttachments, safeSummaries)
        );
    }

    Map<String, Object> buildVariables(String sourceChannel,
                                       String rawContent,
                                       List<AttachmentService.AttachmentFileContext> attachments,
                                       List<IntakeAttachmentSummary> attachmentSummaries) {
        List<AttachmentService.AttachmentFileContext> safeAttachments = attachments == null ? List.of() : attachments;
        List<IntakeAttachmentSummary> safeSummaries = attachmentSummaries == null ? List.of() : attachmentSummaries;

        StringBuilder attachmentList = new StringBuilder();
        if (!safeAttachments.isEmpty()) {
            attachmentList.append("\n上传文件清单：\n");
            for (AttachmentService.AttachmentFileContext attachment : safeAttachments) {
                attachmentList.append("- [")
                        .append(attachment.category())
                        .append("] ")
                        .append(defaultValue(attachment.fileName()))
                        .append(" (")
                        .append(defaultValue(attachment.contentType()))
                        .append(")\n");
            }
        }

        StringBuilder attachmentSummaryText = new StringBuilder();
        if (!safeSummaries.isEmpty()) {
            attachmentSummaryText.append("\n非图片附件文本摘要：\n");
            for (IntakeAttachmentSummary summary : safeSummaries) {
                attachmentSummaryText.append("### 文件：")
                        .append(defaultValue(summary.fileName()))
                        .append('\n')
                        .append("类型：")
                        .append(defaultValue(summary.fileType()))
                        .append('\n')
                        .append("正文摘要：\n")
                        .append(defaultValue(summary.summaryText()))
                        .append("\n\n");
            }
        }
        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("sourceChannel", defaultValue(sourceChannel));
        variables.put("manualNotes", defaultValue(rawContent));
        variables.put("attachmentList", attachmentList.toString());
        variables.put("attachmentSummaries", attachmentSummaryText.toString());
        return variables;
    }

    private boolean isImage(AttachmentService.AttachmentFileContext attachment) {
        String contentType = attachment.contentType();
        if (contentType != null && contentType.startsWith("image/")) {
            return true;
        }
        String fileName = attachment.fileName() == null ? "" : attachment.fileName().toLowerCase();
        return fileName.endsWith(".png")
                || fileName.endsWith(".jpg")
                || fileName.endsWith(".jpeg")
                || fileName.endsWith(".gif")
                || fileName.endsWith(".bmp")
                || fileName.endsWith(".webp");
    }

    private String defaultValue(String value) {
        return value == null ? "" : value.trim();
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private String summarizeException(Exception ex) {
        String message = ex.getMessage();
        if (message == null || message.isBlank()) {
            return ex.getClass().getSimpleName();
        }
        return message.length() <= 120 ? message : message.substring(0, 120);
    }

    public record CodexCliInvocation(Path workingDirectory,
                                     List<String> addDirs,
                                     List<String> imagePaths,
                                     List<IntakeAttachmentSummary> attachmentSummaries,
                                     Map<String, Object> variables) {
    }

    public record CodexCliExtractionResult(boolean attempted,
                                           IntakeStructuredData structuredData,
                                           String failureSummary,
                                           String approvalCodeIssue) {

        public CodexCliExtractionResult(boolean attempted, IntakeStructuredData structuredData, String failureSummary) {
            this(attempted, structuredData, failureSummary, null);
        }

        static CodexCliExtractionResult skipped() {
            return new CodexCliExtractionResult(false, null, null, null);
        }

        static CodexCliExtractionResult succeeded(IntakeStructuredData structuredData) {
            return new CodexCliExtractionResult(true, structuredData, null, null);
        }

        /** 编号未被采用时带回给用户看的说明，结构化数据里的审批编号已清空。 */
        static CodexCliExtractionResult succeeded(IntakeStructuredData structuredData, String approvalCodeIssue) {
            return new CodexCliExtractionResult(true, structuredData, null, approvalCodeIssue);
        }

        static CodexCliExtractionResult failed(String failureSummary) {
            return new CodexCliExtractionResult(true, null, failureSummary, null);
        }
    }
}
