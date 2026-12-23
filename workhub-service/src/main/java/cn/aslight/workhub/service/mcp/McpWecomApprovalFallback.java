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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * REQ-47e72fa4：需求清单没有该审批编号时，读需求的工具回退查企微审批同步表。
 * 这里只收敛查询异常并组装带来源标记的结果；什么时候回退由 McpRuntimeService 决定，
 * 同步表由 WecomApprovalSyncService 从企微同步而来，这里不调企微。
 * v1.2 起同步任务把正文也落库；v1.3 起附件文件也入库，回退结果给出附件 ID，
 * 调用方用 get_intake_attachment、download_intake_attachment 读取。正文或附件还没同步到同步表时如实标明。
 */
@Component
public class McpWecomApprovalFallback {
    /** 结果里的来源标记。需求清单命中的结果不带来源字段。 */
    static final String SOURCE = "WECOM_APPROVAL";
    static final String NOT_IN_INTAKE_LIST = "需求清单未找到该审批编号";
    /** 正文与附件都已同步：三个工具共用。 */
    static final String SYNCED_NOTE = NOT_IN_INTAKE_LIST
            + "；以下为企微审批同步记录的概要、表单正文与附件，该审批单尚未录入需求清单。"
            + "已同步的附件用 attachmentId 经 get_intake_attachment 读取正文、经 download_intake_attachment 下载原件，两者都传 approvalCode。";
    /** 有附件没能从企微同步下来。 */
    static final String PARTIAL_NOTE = SYNCED_NOTE + "部分附件没有原件，请按各附件的 status 与 note 核对原因。";
    /** 企微返回的数据解析失败，没有正文。 */
    static final String FAILED_NOTE = NOT_IN_INTAKE_LIST
            + "；以下为企微审批同步记录的概要，该审批单尚未录入需求清单。表单正文与附件未能同步（企微返回的数据解析失败），可先收录后读取。";
    /** 正文或附件还没同步完：加列之前同步的存量记录在等同步任务补读，或上一轮没做完。 */
    static final String PENDING_NOTE = NOT_IN_INTAKE_LIST
            + "；以下为企微审批同步记录里已同步的内容，该审批单尚未录入需求清单。"
            + "正文或附件还没同步完，没给出的字段与状态不是 SYNCED 的附件稍后再查，或先收录。";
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

    /** 查企微审批同步表的概要、正文与附件。caller 只用于日志。 */
    public Outcome lookup(String approvalCode, String tool, McpCallerContext caller) {
        try {
            WecomApproval.Synced synced = approvals.lookup(approvalCode);
            log.info("MCP tool {} fell back to the synced WeCom approval. code={}, contentStatus={}, caller={}", tool,
                    approvalCode, synced.contentStatus(), caller == null ? "internal" : caller.userName());
            return new Outcome(toMap(synced), null, note(synced.contentStatus()));
        } catch (IllegalArgumentException ex) {
            return new Outcome(null, ex.getMessage(), null);
        }
    }

    static String note(WecomApproval.ContentStatus status) {
        return switch (status) {
            case SYNCED -> SYNCED_NOTE;
            case PARTIAL, INCOMPLETE -> PARTIAL_NOTE;
            case FAILED -> FAILED_NOTE;
            case PENDING -> PENDING_NOTE;
        };
    }

    /**
     * 概要加正文与附件，contentStatus 说明同步到哪一步。重试用完的（INCOMPLETE）对调用方与部分同步没有差别，
     * 都按 PARTIAL 返回。正文没同步或解析失败时只有概要，不给空数组冒充「没有内容」。
     * 附件只给文件名、附件 ID、大小、摘要与状态，不含素材标识。
     */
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
        result.put("contentStatus", synced.contentStatus() == WecomApproval.ContentStatus.INCOMPLETE
                ? WecomApproval.ContentStatus.PARTIAL.name() : synced.contentStatus().name());
        if (content != null) {
            result.put("department", content.department());
            result.put("fields", content.fields());
            result.put("opinions", content.opinions());
            result.put("comments", content.comments());
            result.put("attachments", attachmentItems(content.attachments()));
        }
        return result;
    }

    private static List<Map<String, Object>> attachmentItems(List<WecomApproval.Attachment> attachments) {
        List<Map<String, Object>> items = new ArrayList<>(attachments.size());
        for (WecomApproval.Attachment attachment : attachments) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("fileName", attachment.fileName());
            if (attachment.attachmentId() != null) {
                item.put("attachmentId", attachment.attachmentId());
            }
            if (attachment.fileSize() != null) {
                item.put("fileSize", attachment.fileSize());
            }
            if (attachment.fileSha256() != null) {
                item.put("fileSha256", attachment.fileSha256());
            }
            item.put("status", attachment.status());
            if (attachment.note() != null) {
                item.put("note", attachment.note());
            }
            items.add(item);
        }
        return items;
    }

    /**
     * found 为同步表里的企微审批记录（概要，正文已同步时含正文与附件），带来源标记；没读到时 found 为 null，
     * reason 说明原因（未启用、配置缺失、同步记录里没有、模板未启用）。note 是读到时给调用方的说明。
     */
    public record Outcome(Map<String, Object> found, String reason, String note) {
    }
}
