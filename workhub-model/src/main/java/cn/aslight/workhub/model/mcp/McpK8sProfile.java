package cn.aslight.workhub.model.mcp;

/** K8s 目标的读取限额；缺省值与上限由 McpK8sService 统一收敛。 */
public record McpK8sProfile(String key,
                            Integer maxLines,
                            Integer timeoutSeconds,
                            Integer maxBytes,
                            Integer maxEvents) {
}
