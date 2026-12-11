package cn.aslight.workhub.model.agent;

import java.util.List;

public record AgentRunDetailResponse(AgentRunResponse run, AgentConfiguration configuration,
                                     AgentRunSpec spec, AgentProviderBinding providerBinding,
                                     List<AgentEventEntity> events) {
}
