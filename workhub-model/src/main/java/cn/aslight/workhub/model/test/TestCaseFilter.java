package cn.aslight.workhub.model.test;

import java.util.List;

/**
 * 用例列表的筛选（REQ-e28a2785）。业务线必填。
 *
 * <p>归属节点这样表达：选中模块时给 {@code moduleIds}（含下级时把下级的编号一起给）；
 * 选中系统或业务线时 {@code leafLevel} 为真、{@code systemName} 分别是系统名或空串，表示只看直接挂在这一级的用例。</p>
 */
public record TestCaseFilter(String businessLineCode,
                             String systemName,
                             List<Long> moduleIds,
                             boolean leafLevel,
                             Long intakeId,
                             String status,
                             String priority,
                             String caseType,
                             String keyword,
                             Integer limit,
                             Long offset) {

    public static TestCaseFilter of(String businessLineCode, String systemName, List<Long> moduleIds, boolean leafLevel,
                                    Long intakeId, String status, String priority, String caseType, String keyword,
                                    int page, int pageSize) {
        int safePage = Math.max(page, 1);
        int size = Math.min(Math.max(pageSize, 1), 200);
        return new TestCaseFilter(businessLineCode, blankToNull(systemName), moduleIds, leafLevel, intakeId,
                blankToNull(status), blankToNull(priority), blankToNull(caseType), blankToNull(keyword), size,
                (long) (safePage - 1) * size);
    }

    /** 导出用：不分页，最多 {@code maxRows} 行。 */
    public TestCaseFilter unpaged(int maxRows) {
        return new TestCaseFilter(businessLineCode, systemName, moduleIds, leafLevel, intakeId, status, priority,
                caseType, keyword, maxRows, 0L);
    }

    public boolean hasModuleIds() {
        return moduleIds != null && !moduleIds.isEmpty();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
