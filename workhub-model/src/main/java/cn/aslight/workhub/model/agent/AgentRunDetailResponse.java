package cn.aslight.workhub.model.agent;

import java.util.List;

public record AgentRunDetailResponse(AgentRunResponse run, AgentConfiguration configuration,
                                     AgentRunSpec spec, AgentProviderBinding providerBinding,
                                     List<AgentEventEntity> events, AiKey aiKey) {
    public AgentRunDetailResponse(AgentRunResponse run, AgentConfiguration configuration,
                                  AgentRunSpec spec, AgentProviderBinding providerBinding,
                                  List<AgentEventEntity> events) {
        this(run, configuration, spec, providerBinding, events, null);
    }

    /** 本轮实际使用的密钥来源与说明文字（REQ-d3447596）：来源 PUBLIC / HOST / PROVIDER / OWNER，说明里只有掩码。 */
    public record AiKey(String source, String label) {
    }
}
