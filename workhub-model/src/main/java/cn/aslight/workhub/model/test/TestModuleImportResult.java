package cn.aslight.workhub.model.test;

import java.util.List;

/**
 * 从研发任务导入模块的结果（REQ-e28a2785）：哪些是这次新建的，哪些是原来就有的。
 */
public record TestModuleImportResult(Long intakeId,
                                     List<String> involvedSystems,
                                     List<TestModuleImportResult.Item> created,
                                     List<TestModuleImportResult.Item> existing) {

    public record Item(String systemName, String moduleName, Long moduleId) {
    }

    public TestModuleImportResult {
        involvedSystems = involvedSystems == null ? List.of() : List.copyOf(involvedSystems);
        created = created == null ? List.of() : List.copyOf(created);
        existing = existing == null ? List.of() : List.copyOf(existing);
    }
}
