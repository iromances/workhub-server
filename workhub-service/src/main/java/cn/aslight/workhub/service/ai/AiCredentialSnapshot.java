package cn.aslight.workhub.service.ai;

/**
 * 写入 pm_agent_run.ai_credential_json 的快照（REQ-d3447596）：来源、掩码与个人密钥版本，不含密钥。
 * 执行开始时解析一次，这一轮内不再变；轮次详情据此显示这一轮用的是哪把密钥。
 */
public record AiCredentialSnapshot(String source, String mask, int version) {
    public static AiCredentialSnapshot of(ResolvedAiKey key) {
        return new AiCredentialSnapshot(key.source(), key.mask(), key.version());
    }

    /** 还原为不带密钥的来源说明。 */
    public ResolvedAiKey describe() {
        return new ResolvedAiKey(source, null, mask, version);
    }
}
