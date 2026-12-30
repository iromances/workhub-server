package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;
import java.util.List;

/** 连通性测试结果。observations 是只读探测得到的摘要，例如集群版本或未找到的工作负载。 */
public record McpK8sConnectionTestResponse(boolean success,
                                           long durationMs,
                                           String message,
                                           List<String> observations,
                                           LocalDateTime testedAt) {
}
