package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.mcp.McpApprovalRequestEntity;
import org.springframework.stereotype.Component;

/**
 * 首版二次授权通知通道：WorkHub 站内审批中心与独立确认链接。
 */
@Component
public class WorkhubWebApprovalNotifier implements McpApprovalNotifier {

    public static final String CODE = "WORKHUB_WEB";

    @Override
    public String channelCode() {
        return CODE;
    }

    @Override
    public String displayName() {
        return "WorkHub 独立审批确认页";
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public String notifyPendingApproval(McpApprovalRequestEntity approval, String baseUrl) {
        return buildApprovalUrl(baseUrl, approval.getApprovalNo());
    }

    public static String buildApprovalUrl(String baseUrl, String approvalNo) {
        String normalizedBase = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "");
        if (normalizedBase.isEmpty()) {
            return "/mcp/approvals/" + approvalNo;
        }
        return normalizedBase + "/mcp/approvals/" + approvalNo;
    }
}
