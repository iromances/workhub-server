package cn.aslight.workhub.model.ai;

/** 验证结果：可用与否、上游状态码、所用接入的模型与耗时。连接失败时 statusCode 为空。不含密钥。 */
public record AiPersonalKeyTestResponse(boolean ok, Integer statusCode, String providerName, String model,
                                        long durationMs, String message) {
}
