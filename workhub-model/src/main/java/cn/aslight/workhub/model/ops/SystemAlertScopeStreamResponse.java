package cn.aslight.workhub.model.ops;

public record SystemAlertScopeStreamResponse(Long id,
                                             String logGroupId,
                                             String logStreamId) {
}
