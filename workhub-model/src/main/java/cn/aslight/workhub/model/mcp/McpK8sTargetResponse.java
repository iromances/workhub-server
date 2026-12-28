package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;
import java.util.List;

public record McpK8sTargetResponse(Long id,
                                   String targetKey,
                                   Long clusterId,
                                   String clusterName,
                                   String name,
                                   List<String> businessLineCodes,
                                   List<String> businessLineLabels,
                                   String environmentCode,
                                   String namespace,
                                   List<String> workloads,
                                   List<McpK8sProfile> profiles,
                                   Boolean enabled,
                                   String remark,
                                   LocalDateTime createdAt,
                                   LocalDateTime updatedAt) {
}
