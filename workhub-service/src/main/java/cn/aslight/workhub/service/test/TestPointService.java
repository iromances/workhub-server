package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestPointMapper;
import cn.aslight.workhub.model.intake.IntakeHistoryEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.test.StatusCount;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestPointCreateRequest;
import cn.aslight.workhub.model.test.TestPointEntity;
import cn.aslight.workhub.model.test.TestPointResponse;
import cn.aslight.workhub.service.auth.PermissionContextService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 需求下的测试点（REQ-e28a2785，Design 3.4）。
 *
 * <p>测试点是「要验证什么」的清单：待确认 → 已确认或忽略，两者都能改回待确认。确认和批量操作会在需求的修改历史里留一条。</p>
 */
@Service
public class TestPointService {
    private static final String HISTORY_TYPE = "TEST_POINT";

    private final TestPointMapper points;
    private final TestCaseMapper cases;
    private final IntakeMapper intakes;
    private final IntakeHistoryMapper intakeHistories;
    private final PermissionContextService permissions;

    public TestPointService(TestPointMapper points, TestCaseMapper cases, IntakeMapper intakes,
                            IntakeHistoryMapper intakeHistories, PermissionContextService permissions) {
        this.points = points;
        this.cases = cases;
        this.intakes = intakes;
        this.intakeHistories = intakeHistories;
        this.permissions = permissions;
    }

    @Transactional(readOnly = true)
    public List<TestPointResponse> list(Long intakeId) {
        requireIntake(intakeId);
        List<TestPointEntity> rows = points.findByIntakeId(intakeId);
        Map<Long, TestCaseEntity> linked = new HashMap<>();
        for (TestPointEntity row : rows) {
            if (row.getCaseId() != null && !linked.containsKey(row.getCaseId())) {
                linked.put(row.getCaseId(), cases.findById(row.getCaseId()));
            }
        }
        List<TestPointResponse> result = new ArrayList<>();
        for (TestPointEntity row : rows) {
            TestCaseEntity linkedCase = row.getCaseId() == null ? null : linked.get(row.getCaseId());
            result.add(new TestPointResponse(row.getId(), row.getIntakeId(), row.getTitle(), row.getDescription(),
                    row.getModuleName(), row.getRequirementSource(), row.getSceneType(), row.getRiskLevel(), row.getStatus(),
                    row.getCaseId(), linkedCase == null ? null : linkedCase.getCaseNo(),
                    linkedCase == null ? null : linkedCase.getTitle(), row.getSource(), row.getOrigin(), row.getSortOrder(),
                    row.getCreatedBy(), row.getCreatedAt(), row.getUpdatedAt()));
        }
        return result;
    }

    /** 覆盖情况：已确认的测试点里有多少已经有用例。没有已确认的测试点时覆盖率是空值。 */
    @Transactional(readOnly = true)
    public TestPointResponse.Coverage coverage(Long intakeId) {
        requireIntake(intakeId);
        long confirmed = 0;
        long pending = 0;
        long ignored = 0;
        for (StatusCount count : points.countByStatus(intakeId)) {
            long total = count.getTotal() == null ? 0 : count.getTotal();
            if (TestPointEntity.CONFIRMED.equals(count.getStatus())) {
                confirmed = total;
            } else if (TestPointEntity.IGNORED.equals(count.getStatus())) {
                ignored = total;
            } else {
                pending += total;
            }
        }
        long covered = confirmed == 0 ? 0 : points.countCovered(intakeId);
        return new TestPointResponse.Coverage(intakeId, pending, confirmed, ignored, covered,
                confirmed == 0 ? null : rounded(covered * 100.0 / confirmed));
    }

    @Transactional
    public TestPointResponse create(Long intakeId, TestPointCreateRequest request, String operator) {
        permissions.requireActiveUser(operator);
        requireIntake(intakeId);
        TestPointEntity entity = new TestPointEntity();
        entity.setTitle(request.title().trim());
        entity.setDescription(blankToNull(request.description()));
        entity.setModuleName(blankToNull(request.moduleName()));
        entity.setRequirementSource(blankToNull(request.requirementSource()));
        entity.setSceneType(normalize(request.sceneType(), TestPointResponse.sceneTypes(), "场景类型", TestPointEntity.SCENE_NORMAL));
        entity.setRiskLevel(normalize(request.riskLevel(), TestPointResponse.riskLevels(), "风险等级", TestPointEntity.RISK_UNKNOWN));
        entity.setStatus(TestPointEntity.PENDING);
        entity.setSource(TestPointEntity.SOURCE_MANUAL);
        entity.setSortOrder(points.maxSortOrder(intakeId) + 1);
        insert(intakeId, entity, operator);
        recordIntakeHistory(intakeId, "新增测试点：" + entity.getTitle(), null, operator);
        return toResponse(entity);
    }

    /**
     * AI 生成确认时一次落一批测试点（REQ-e28a2785 3.5 ③）。{@code status} 是落库时的状态，通常是已确认。
     * 返回落库的条数；长度超限的条目截断，不因为一条坏数据让整批失败。
     */
    @Transactional
    public int createDrafts(Long intakeId, List<TestPointResponse.Draft> drafts, String status, String operator,
                            String historySummary) {
        permissions.requireActiveUser(operator);
        requireIntake(intakeId);
        int sortOrder = points.maxSortOrder(intakeId);
        int inserted = 0;
        for (TestPointResponse.Draft draft : drafts) {
            if (draft == null || draft.title() == null || draft.title().isBlank()) {
                continue;
            }
            TestPointEntity entity = new TestPointEntity();
            entity.setTitle(cut(draft.title().trim(), 300));
            entity.setDescription(cut(blankToNull(draft.description()), 5000));
            entity.setModuleName(cut(blankToNull(draft.moduleName()), 128));
            entity.setRequirementSource(cut(blankToNull(draft.requirementSource()), 500));
            String sceneType = normalizeOrNull(draft.sceneType(), TestPointResponse.sceneTypes());
            String riskLevel = normalizeOrNull(draft.riskLevel(), TestPointResponse.riskLevels());
            entity.setSceneType(sceneType == null ? TestPointEntity.SCENE_NORMAL : sceneType);
            entity.setRiskLevel(riskLevel == null ? TestPointEntity.RISK_UNKNOWN : riskLevel);
            entity.setStatus(TestPointResponse.statuses().contains(status) ? status : TestPointEntity.PENDING);
            entity.setSource(draft.source() == null ? TestPointEntity.SOURCE_AI : draft.source());
            entity.setOrigin(cut(blankToNull(draft.origin()), 64));
            entity.setSortOrder(++sortOrder);
            insert(intakeId, entity, operator);
            inserted++;
        }
        if (inserted > 0) {
            recordIntakeHistory(intakeId, historySummary, null, operator);
        }
        return inserted;
    }

    /** 确认、忽略、改回待确认。只动这个需求下的测试点。 */
    @Transactional
    public int changeStatus(Long intakeId, List<Long> pointIds, String status, String operator, String historySummary) {
        permissions.requireActiveUser(operator);
        String target = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        if (!TestPointResponse.statuses().contains(target)) {
            throw new IllegalArgumentException("测试点状态只能是待确认、已确认、忽略");
        }
        requireIntake(intakeId);
        int changed = 0;
        for (Long pointId : new LinkedHashSet<>(pointIds)) {
            changed += points.updateStatus(pointId, intakeId, target);
        }
        if (changed > 0) {
            recordIntakeHistory(intakeId, historySummary, null, operator);
        }
        return changed;
    }

    /** 生成用例后把测试点和用例连上。 */
    @Transactional
    public void attachCase(Long pointId, Long caseId, String operator) {
        TestPointEntity point = points.findById(pointId);
        if (point == null) {
            throw new IllegalArgumentException("测试点不存在：" + pointId);
        }
        points.updateCaseId(pointId, point.getIntakeId(), caseId);
    }

    private void insert(Long intakeId, TestPointEntity entity, String operator) {
        entity.setIntakeId(intakeId);
        entity.setCreatedBy(operator);
        points.insert(entity);
    }

    private IntakeRecordEntity requireIntake(Long intakeId) {
        IntakeRecordEntity intake = intakes.findById(intakeId);
        if (intake == null) {
            throw new IllegalArgumentException("需求不存在：" + intakeId);
        }
        return intake;
    }

    private void recordIntakeHistory(Long intakeId, String summary, String detail, String operator) {
        IntakeHistoryEntity entity = new IntakeHistoryEntity();
        entity.setIntakeId(intakeId);
        entity.setActionType(HISTORY_TYPE);
        entity.setActionSummary(summary);
        entity.setDetailText(detail);
        entity.setOperatorUserName(operator == null || operator.isBlank() ? "system" : operator);
        intakeHistories.insert(entity);
    }

    private static TestPointResponse toResponse(TestPointEntity row) {
        return new TestPointResponse(row.getId(), row.getIntakeId(), row.getTitle(), row.getDescription(), row.getModuleName(),
                row.getRequirementSource(), row.getSceneType(), row.getRiskLevel(), row.getStatus(), row.getCaseId(),
                null, null, row.getSource(), row.getOrigin(), row.getSortOrder(),
                row.getCreatedBy(), row.getCreatedAt(), row.getUpdatedAt());
    }

    /** 表单里的枚举值：留空取默认值，写了但不认识就报错。 */
    private static String normalize(String raw, List<String> allowed, String label, String fallback) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (value.isEmpty()) {
            return fallback;
        }
        if (!allowed.contains(value)) {
            throw new IllegalArgumentException(label + "只能是：" + String.join("、", allowed));
        }
        return value;
    }

    /** AI 生成的枚举值：留空或不认识都取默认值，不让一条坏数据打断整批。 */
    private static String normalizeOrNull(String raw, List<String> allowed) {
        String value = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        return allowed.contains(value) ? value : null;
    }

    private static String blankToNull(String value) {
        String normalized = value == null ? "" : value.trim();
        return normalized.isEmpty() ? null : normalized;
    }

    private static String cut(String value, int max) {
        return value != null && value.length() > max ? value.substring(0, max) : value;
    }

    /** 覆盖率保留一位小数，单位是百分比。 */
    private static double rounded(double value) {
        return Math.round(value * 10.0) / 10.0;
    }
}
