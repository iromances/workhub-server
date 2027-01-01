package cn.aslight.workhub.service.ops.lts;

/**
 * 一次 LTS 读取使用的完整运行时配置快照（REQ-ac608c0d）。字段名与系统配置组 {@code lts.alert} 的键一一对应。
 */
public record LtsAlertRuntimeConfig(
        boolean enabled,
        String region,
        /** 接口地址的基址，不带末尾斜杠，例如 {@code https://lts.cn-north-4.myhuaweicloud.com}。 */
        String endpoint,
        String projectId,
        String ak,
        String sk,
        int connectTimeoutSeconds,
        int requestTimeoutSeconds,
        int pageSize,
        int maxEventsPerRun,
        int lookbackMinutes,
        boolean reconcileCount,
        int maxConcurrency,
        /** {@code JSON} 或 {@code TEXT}：{@code content} 是不是一行 JSON。 */
        String contentFormat,
        String serviceField,
        String levelField,
        String errorLevel,
        String loggerField,
        String messageField,
        String errorTypeField,
        String stackTraceField,
        String traceIdField,
        String requestIdField
) {
    /**
     * 来源绑定摘要用的副本：去掉 AK、SK。密钥不参与摘要，换了密钥不会让旧回执核对失败，也不会把密钥带进摘要。
     */
    public LtsAlertRuntimeConfig withoutSecrets() {
        return new LtsAlertRuntimeConfig(enabled, region, endpoint, projectId, null, null,
                connectTimeoutSeconds, requestTimeoutSeconds, pageSize, maxEventsPerRun, lookbackMinutes,
                reconcileCount, maxConcurrency, contentFormat, serviceField, levelField, errorLevel, loggerField,
                messageField, errorTypeField, stackTraceField, traceIdField, requestIdField);
    }
}
