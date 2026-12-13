package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.mcp.McpApprovalRequestEntity;
import org.springframework.stereotype.Component;

/**
 * 企业微信应用交互卡片通知通道预留占位。
 */
@Component
public class WecomCardApprovalNotifierPlaceholder implements McpApprovalNotifier {

    public static final String CODE = "WECOM_CARD";

    @Override
    public String channelCode() {
        return CODE;
    }

    @Override
    public String displayName() {
        return "企业微信应用交互卡片（预留扩展）";
    }

    @Override
    public boolean enabled() {
        return false;
    }

    @Override
    public String notifyPendingApproval(McpApprovalRequestEntity approval, String baseUrl) {
        return WorkhubWebApprovalNotifier.buildApprovalUrl(baseUrl, approval.getApprovalNo());
    }
}
