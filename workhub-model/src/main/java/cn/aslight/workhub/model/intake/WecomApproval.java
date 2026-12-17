package cn.aslight.workhub.model.intake;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 原生审批导入接口。预览不向浏览器传递素材标识或上游凭据。 */
public final class WecomApproval {
    private WecomApproval() {
    }

    /** alreadyImported 为空时保留原有的全部可见单据。 */
    public record Search(String templateType, Long startTime, Long endTime, @Size(max = 4096) String cursor,
                         Boolean alreadyImported) {
        public Search(String templateType, Long startTime, Long endTime, String cursor) {
            this(templateType, startTime, endTime, cursor, null);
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

    public record Page(List<Summary> items, String nextCursor) {
    }

    public record Preview(Summary summary, String department, List<IntakeStructuredField> fields,
                          List<String> opinions, List<String> comments, List<String> attachments, String fingerprint) {
    }
}
