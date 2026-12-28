package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;
import java.util.List;

public record McpK8sClusterResponse(Long id,
                                    String name,
                                    String apiBaseUrl,
                                    Boolean caCertConfigured,
                                    Boolean tokenConfigured,
                                    Boolean enabled,
                                    Integer targetCount,
                                    String remark,
                                    LocalDateTime createdAt,
                                    LocalDateTime updatedAt) {
}
