package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.mcp.McpApprovalRequestEntity;

/**
 * 可插拔 MCP 二次授权通知通道接口。
 *
 * <p>首版由 {@link WorkhubWebApprovalNotifier} 实现（生成独立确认页链接与站内审批中心待办）；
 * 后续接入企业微信自建应用后，仅需新增企微应用交互卡片通知实现并切换治理配置即可平替。</p>
 */
public interface McpApprovalNotifier {

    String channelCode();

    String displayName();

    boolean enabled();

    /**
     * 推送待人工二次授权通知，返回给用户核对确认的独立链接。
     */
    String notifyPendingApproval(McpApprovalRequestEntity approval, String baseUrl);
}
