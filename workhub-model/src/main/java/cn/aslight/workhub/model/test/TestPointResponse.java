package cn.aslight.workhub.model.test;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 需求下的测试点和覆盖情况（REQ-e28a2785）。
 *
 * <p>覆盖率 = 已有用例的已确认测试点 ÷ 已确认的测试点；没有已确认的测试点时 {@code coverageRate} 是空值，页面显示「还没有确认的测试点」。</p>
 */
public record TestPointResponse(Long id,
                                Long intakeId,
                                String title,
                                String description,
                                String moduleName,
                                String requirementSource,
                                String sceneType,
                                String riskLevel,
                                String status,
                                Long caseId,
                                String caseNo,
                                String caseTitle,
                                String source,
                                String origin,
                                Integer sortOrder,
                                String createdBy,
                                LocalDateTime createdAt,
                                LocalDateTime updatedAt) {

    public record Coverage(Long intakeId, long pending, long confirmed, long ignored, long covered, Double coverageRate) {
    }

    /** AI 生成确认时一次落一批测试点用的内部数据。 */
    public record Draft(String title, String description, String moduleName, String requirementSource,
                        String sceneType, String riskLevel, String source, String origin) {
    }

    public static List<String> sceneTypes() {
        return List.of(TestPointEntity.SCENE_NORMAL, TestPointEntity.SCENE_ABNORMAL, TestPointEntity.SCENE_BOUNDARY);
    }

    public static List<String> riskLevels() {
        return List.of(TestPointEntity.RISK_HIGH, TestPointEntity.RISK_MEDIUM, TestPointEntity.RISK_LOW, TestPointEntity.RISK_UNKNOWN);
    }

    public static List<String> statuses() {
        return List.of(TestPointEntity.PENDING, TestPointEntity.CONFIRMED, TestPointEntity.IGNORED);
    }
}
