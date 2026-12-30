package cn.aslight.workhub.model.test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 模块树节点（REQ-e28a2785）。{@code caseCount} 是直接挂在这个节点下的在用用例数，不含下级。
 */
public record TestModuleResponse(Long id,
                                 String businessLineCode,
                                 String systemName,
                                 Long parentId,
                                 String moduleName,
                                 String path,
                                 Integer depth,
                                 Integer sortOrder,
                                 String status,
                                 long caseCount,
                                 long version,
                                 LocalDateTime createdAt,
                                 LocalDateTime updatedAt,
                                 List<TestModuleResponse> children) {

    public TestModuleResponse {
        children = children == null ? List.of() : List.copyOf(children);
    }

    /** 建一个带空子节点列表的节点，等树拼好后用 {@link #withChildren} 挂上。 */
    public static TestModuleResponse leaf(Long id, String businessLineCode, String systemName, Long parentId,
                                          String moduleName, String path, Integer depth, Integer sortOrder,
                                          String status, long caseCount, long version,
                                          LocalDateTime createdAt, LocalDateTime updatedAt) {
        return new TestModuleResponse(id, businessLineCode, systemName, parentId, moduleName, path, depth, sortOrder,
                status, caseCount, version, createdAt, updatedAt, List.of());
    }

    public TestModuleResponse withChildren(List<TestModuleResponse> nested) {
        return new TestModuleResponse(id, businessLineCode, systemName, parentId, moduleName, path, depth, sortOrder,
                status, caseCount, version, createdAt, updatedAt, nested);
    }

    /** 停用的节点不进树：停用前已要求它下面没有在用用例和启用的下级。 */
    public boolean enabled() {
        return TestModuleEntity.ENABLED.equals(status);
    }

    /** 从指定的父编号开始，按顺序把直接下级收进 {@code bucket}。 */
    public static List<TestModuleResponse> nest(List<TestModuleResponse> nodes, Long parentId) {
        List<TestModuleResponse> result = new ArrayList<>();
        for (TestModuleResponse node : nodes) {
            if (parentId.equals(node.parentId())) {
                result.add(node.withChildren(nest(nodes, node.id())));
            }
        }
        return result;
    }
}
