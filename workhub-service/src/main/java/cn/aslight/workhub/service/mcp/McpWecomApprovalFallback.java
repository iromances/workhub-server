package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.service.intake.WecomApprovalService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * REQ-47e72fa4：需求清单没有该审批编号时，读需求的工具回退读企微审批单。
 * 这里只判定调用者、收敛读取异常并组装带来源标记的结果；什么时候回退由 McpRuntimeService 决定，
 * 企微的读取、解析和权限沿用 WecomApprovalService。
 */
@Component
public class McpWecomApprovalFallback {
    /** 结果里的来源标记。需求清单命中的结果不带来源字段。 */
    static final String SOURCE = "WECOM_APPROVAL";
    static final String SUMMARY_NOTE = "需求清单未找到该审批编号；以下为企微审批单概要，尚未录入需求清单。"
            + "正文用 get_intake_detail 传 approvalCode 读取。";
    static final String DETAIL_NOTE = "需求清单未找到该审批编号；以下为企微原单，尚未录入需求清单。"
            + "附件只提供文件名，正文需收录后经 get_intake_attachment 读取。";
    private static final ZoneId CHINA = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss");
    private static final Logger log = LoggerFactory.getLogger(McpWecomApprovalFallback.class);

    private final WecomApprovalService approvals;

    public McpWecomApprovalFallback(WecomApprovalService approvals) {
        this.approvals = approvals;
    }

    /** 企微审批编号是纯数字，其余编号（如 SP-2026…）不可能在企微，不回退。 */
    public static boolean appliesTo(String approvalCode) {
        return WecomApprovalService.isApprovalCode(approvalCode);
    }

    /** 读企微原单正文：表单字段、审批意见、流程备注和附件名。 */
    public Outcome detail(McpCallerContext caller, String approvalCode, String tool) {
        return attempt(caller, approvalCode, tool,
                () -> detail(approvals.read(approvalCode, operator(caller))));
    }

    /** 只读概要：先查同步表，同步表没有这张单时实时读一张。 */
    public Outcome summary(McpCallerContext caller, String approvalCode, String tool) {
        return attempt(caller, approvalCode, tool,
                () -> summary(approvals.lookup(approvalCode, operator(caller))));
    }

    /** 平台内部调用没有操作人，与后台同步一样只校验开关和配置；外部调用按账号校验。 */
    private static String operator(McpCallerContext caller) {
        return caller == null || !caller.isExternal() ? null : caller.userName();
    }

    /** 未启用、无权限、企微接口失败或单据不可读都收敛为原因；其余异常照常抛出。 */
    private Outcome attempt(McpCallerContext caller, String approvalCode, String tool, Supplier<Map<String, Object>> read) {
        try {
            Map<String, Object> found = read.get();
            log.info("MCP tool {} fell back to the WeCom approval. code={}, caller={}", tool, approvalCode,
                    caller == null ? "internal" : caller.userName());
            return new Outcome(found, null);
        } catch (IllegalArgumentException | AccessDeniedException ex) {
            return new Outcome(null, ex.getMessage());
        }
    }

    static Map<String, Object> detail(WecomApproval.Preview preview) {
        Map<String, Object> result = summary(preview.summary());
        result.put("department", preview.department());
        result.put("fields", preview.fields());
        result.put("opinions", preview.opinions());
        result.put("comments", preview.comments());
        result.put("attachments", preview.attachments());
        return result;
    }

    static Map<String, Object> summary(WecomApproval.Summary summary) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", SOURCE);
        result.put("inIntakeList", false);
        result.put("approvalCode", summary.approvalCode());
        result.put("templateType", summary.templateType());
        result.put("templateName", summary.templateName());
        result.put("applyTime", summary.applyTime());
        result.put("appliedAt", TIME.format(Instant.ofEpochSecond(summary.applyTime()).atZone(CHINA)));
        result.put("status", summary.status());
        result.put("statusLabel", summary.status() == 2 ? "已通过" : "审批中");
        result.put("applicant", summary.applicant());
        return result;
    }

    /**
     * found 为读到的企微审批单，带来源标记；没读到时 found 为 null，reason 说明原因
     * （未启用、无权限、企微接口失败、单据不存在或不在可读取范围）。
     */
    public record Outcome(Map<String, Object> found, String reason) {
    }
}
