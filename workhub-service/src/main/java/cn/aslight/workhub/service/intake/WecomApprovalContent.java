package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.model.intake.WecomApproval;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * 企微审批单的正文（REQ-47e72fa4 v1.2）：提单部门、表单字段、审批意见、流程备注、附件文件名。
 * 同步任务读企微详情后按这里解析并落库，MCP 回退从同步表读；页面预览与收录实时读企微时也走这里，两边口径一致。
 * 只保留展示值：不含素材标识、企业标识和应用密钥，也不含附件文件内容。
 */
final class WecomApprovalContent {
    private static final ObjectMapper JSON = new ObjectMapper();

    private WecomApprovalContent() {
    }

    /** 提单部门的显示名：管理员维护的映射优先，其次企微给的部门名。数据格式异常时抛 IllegalArgumentException。 */
    static WecomApproval.Content parse(JsonNode info, WecomApprovalParser.Parsed parsed, WecomApprovalAccess access) {
        String department = access.displayName("department", info.path("applyer").path("partyid").asString(""),
                parsed.department());
        List<IntakeStructuredField> fields = new ArrayList<>(parsed.fields().size());
        for (WecomApprovalParser.Field field : parsed.fields()) {
            fields.add(new IntakeStructuredField(field.label(), field.value()));
        }
        List<String> names = new ArrayList<>(parsed.media().size());
        for (WecomApprovalParser.Media media : parsed.media()) {
            names.add(safeName(media.filename(), "附件" + (names.size() + 1)));
        }
        return new WecomApproval.Content(department, List.copyOf(fields), parsed.opinions(), parsed.comments(),
                List.copyOf(names));
    }

    static String toJson(WecomApproval.Content content) {
        return JSON.writeValueAsString(content);
    }

    /** 同步表里的正文只会由 toJson 写入；读不出来说明数据被改过，不猜测内容。 */
    static WecomApproval.Content fromJson(String json) {
        try {
            return JSON.readValue(json, WecomApproval.Content.class);
        } catch (JacksonException ex) {
            throw new IllegalStateException("企微审批同步记录的正文无法解析", ex);
        }
    }

    /** 文件名只留最后一段路径并去掉控制字符；为空或是素材标识本身时用兜底名。 */
    static String safeName(String filename, String fallback) {
        if (filename == null || filename.isBlank()) {
            return fallback;
        }
        String name = filename.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "").strip();
        if (name.isBlank() || name.equals(".") || name.equals("..")) {
            return fallback;
        }
        if (name.length() > 255) {
            throw new IllegalArgumentException("企微附件文件名过长，请核对原单");
        }
        return name;
    }
}
