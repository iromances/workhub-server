package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.service.intake.WecomApprovalService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REQ-47e72fa4：需求清单没有该审批编号时，读需求的工具回退查企微审批同步表。
 * 这里只收敛查询异常并组装带来源标记的结果；什么时候回退由 McpRuntimeService 决定，
 * 同步表由 WecomApprovalSyncService 从企微同步而来，这里不调企微。
 * v1.2：同步任务把正文也落库了，回退结果除概要外还给表单字段、审批意见、流程备注、提单部门和附件文件名；
 * 正文还没同步到同步表时只给概要，并如实标明。
 */
@Component
public class McpWecomApprovalFallback {
    /** 结果里的来源标记。需求清单命中的结果不带来源字段。 */
    static final String SOURCE = "WECOM_APPROVAL";
    static final String NOT_IN_INTAKE_LIST = "需求清单未找到该审批编号";
    /** 正文已同步：三个工具共用。 */
    static final String CONTENT_NOTE = NOT_IN_INTAKE_LIST
            + "；以下为企微审批同步记录的概要与表单正文，该审批单尚未录入需求清单。附件只同步了文件名，文件内容需收录后读取。";
    /** 正文还没同步到同步表：加正文列之前同步的存量记录在等同步任务补读，或上一轮正文解析失败。 */
    static final String SUMMARY_NOTE = NOT_IN_INTAKE_LIST
            + "；以下为企微审批同步记录的概要，该审批单尚未录入需求清单。表单正文尚未同步，可稍后重试或先收录。";
    /** 企微审批单状态（sp_status）的显示名。没收录的取值不猜测，只给数字。 */
    private static final Map<Integer, String> STATUS_LABELS = Map.of(
            1, "审批中", 2, "已通过", 3, "已驳回", 4, "已撤销", 6, "通过后撤销", 7, "已删除", 10, "已支付");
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

    /** 查企微审批同步表的概要与正文。caller 只用于日志。 */
    public Outcome lookup(String approvalCode, String tool, McpCallerContext caller) {
        try {
            WecomApproval.Synced synced = approvals.lookup(approvalCode);
            log.info("MCP tool {} fell back to the synced WeCom approval. code={}, contentSynced={}, caller={}", tool,
                    approvalCode, synced.content() != null, caller == null ? "internal" : caller.userName());
            return new Outcome(toMap(synced), null,
                    synced.content() == null ? SUMMARY_NOTE : CONTENT_NOTE);
        } catch (IllegalArgumentException ex) {
            return new Outcome(null, ex.getMessage(), null);
        }
    }

    /** 概要加正文。正文未同步时只有概要，contentSynced=false 标明，不给空数组冒充「没有内容」。 */
    static Map<String, Object> toMap(WecomApproval.Synced synced) {
        WecomApproval.Summary summary = synced.summary();
        WecomApproval.Content content = synced.content();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("source", SOURCE);
        result.put("inIntakeList", false);
        result.put("approvalCode", summary.approvalCode());
        result.put("templateType", summary.templateType());
        result.put("templateName", summary.templateName());
        result.put("applyTime", summary.applyTime());
        result.put("appliedAt", TIME.format(Instant.ofEpochSecond(summary.applyTime()).atZone(CHINA)));
        result.put("status", summary.status());
        result.put("statusLabel", STATUS_LABELS.get(summary.status()));
        result.put("applicant", summary.applicant());
        result.put("contentSynced", content != null);
        if (content != null) {
            result.put("department", content.department());
            result.put("fields", content.fields());
            result.put("opinions", content.opinions());
            result.put("comments", content.comments());
            result.put("attachments", content.attachments());
        }
        return result;
    }

    /**
     * found 为同步表里的企微审批记录（概要，正文已同步时含正文），带来源标记；没读到时 found 为 null，
     * reason 说明原因（未启用、配置缺失、同步记录里没有、模板未启用）。note 是读到时给调用方的说明。
     */
    public record Outcome(Map<String, Object> found, String reason, String note) {
    }
}
