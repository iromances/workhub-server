package cn.aslight.workhub.model.im;

import jakarta.validation.constraints.NotNull;

/** 「开放到 IM」的请求（REQ-f28567e3，Design 3.4）：PUT /api/agents/{agentId}/im/shared，{shared:true|false}。 */
public record ImSharedRequest(@NotNull Boolean shared) {
}
