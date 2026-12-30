package cn.aslight.workhub.model.mcp;

import java.util.List;
import java.util.Map;

/** 资源目录。kubernetesTargets 是启用的 K8s 目标，不含集群令牌；没有登记时为空列表。 */
public record McpCatalogResponse(List<Map<String, Object>> businessLines,
                                 List<Map<String, Object>> environments,
                                 List<Map<String, Object>> databaseTargets,
                                 List<Map<String, Object>> serverTargets,
                                 Map<String, Object> knowledge,
                                 Map<String, Object> gitlab,
                                 List<Map<String, Object>> kubernetesTargets) {
    public McpCatalogResponse(List<Map<String, Object>> businessLines,
                              List<Map<String, Object>> environments,
                              List<Map<String, Object>> databaseTargets,
                              List<Map<String, Object>> serverTargets,
                              Map<String, Object> knowledge,
                              Map<String, Object> gitlab) {
        this(businessLines, environments, databaseTargets, serverTargets, knowledge, gitlab, List.of());
    }

    public List<Map<String, Object>> kubernetesTargets() {
        return kubernetesTargets == null ? List.of() : kubernetesTargets;
    }
}
