package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;
import java.util.List;

/**
 * AI 生成任务与 TestHub 桥接导入的模型类合集（REQ-e28a2785，Design 3.5 ③⑤）。都是简单数据。
 * 模型给的文本和 TestHub 读到的文本都是不可信文本：入库前按长度截断，前端一律按纯文本渲染。
 */
public final class TestGenerationModels {
    private TestGenerationModels() {
    }

    public static final String TEST_POINT = "TEST_POINT";
    public static final String TEST_CASE = "TEST_CASE";

    public static final String PENDING = "PENDING";
    public static final String RUNNING = "RUNNING";
    public static final String SUCCESS = "SUCCESS";
    public static final String FAILED = "FAILED";

    /** 发起一次生成。出用例时要给已确认的测试点；找不到模块时的兜底归属只在出用例时有用。 */
    public record StartRequest(@NotNull Long intakeId,
                               @NotBlank @Size(max = 16) String taskType,
                               @Size(max = 100) List<Long> testPointIds,
                               @Size(max = 20) List<Long> skillIds,
                               @Size(max = 128) String systemName,
                               Long moduleId) {
    }

    /** 发起时的输入，原样记在任务上：后台执行时据此拼变量，页面接着上次看时也用它。 */
    public record Input(List<Long> testPointIds, List<Long> skillIds, String systemName, Long moduleId) {
    }

    /** 确认采用：只落选中的条目，序号是结果里的下标。 */
    public record ConfirmRequest(@NotEmpty @Size(max = 500) List<Integer> indexes,
                                 @Size(max = 128) String systemName,
                                 Long moduleId) {
    }

    /** 模型给的一步。 */
    public record CaseStep(String action, String expected) {
    }

    /** 模型给的测试点，还没落库。 */
    public record GeneratedTestPoint(String title, String description, String moduleName, String requirementSource,
                                     String sceneType, String riskLevel) {
    }

    /** 模型给的用例，还没落库。{@code testPointRef} 是它对应的测试点编号（发起时传给模型的那个数字）。 */
    public record GeneratedCase(String testPointRef, String title, String moduleName, String priority, String caseType,
                                String preconditions, List<CaseStep> steps, String expectedResult, String dataRequirements) {
    }

    /** 模型的输出。出测试点的任务只有 testPoints，出用例的任务只有 cases。 */
    public record GenerationResult(List<String> clarifyQuestions, List<String> hiddenRisks, String coverageSummary,
                                   List<GeneratedTestPoint> testPoints, List<GeneratedCase> cases) {
    }

    /** 任务详情。{@code confirmedCount} 为空表示还没确认过。 */
    public record TaskResponse(Long id, Long intakeId, String taskType, String status, List<Long> skillIds, String skillNote,
                               Input input, GenerationResult result, String errorMessage, Integer confirmedCount,
                               String confirmedBy, LocalDateTime confirmedAt, String createdBy, LocalDateTime createdAt,
                               Long version) {
    }

    public record ConfirmResult(int createdCount, int confirmedCount) {
    }

    /** TestHub 桥接的一次请求。账号密码只在这次请求的内存里用，不落库、不写日志。 */
    public record TestHubImportRequest(@NotBlank @Size(max = 200) String baseUrl,
                                       @NotBlank @Size(max = 64) String username,
                                       @NotBlank @Size(max = 128) String password,
                                       @Size(max = 64) String project,
                                       @NotBlank @Size(max = 32) String businessLineCode,
                                       @Size(max = 128) String systemName,
                                       Long moduleId,
                                       Long intakeId,
                                       boolean previewOnly) {
    }

    public record ImportStep(Integer no, String action, String expected) {
    }

    /** 从 TestHub 读出来、已经映射成 WorkHub 口径的一条用例。{@code origin} 是它在 TestHub 的来源编号。 */
    public record ImportCase(String origin, String title, String preconditions, List<ImportStep> steps, String expectedResult,
                             String dataRequirements, String priority, String caseType) {
    }

    public record ImportFailure(String title, String reason) {
    }

    /** 导入结果。预览时 {@code sample} 是给页面看的前若干条；真导入时全部落库，只回计数。 */
    public record ImportResult(boolean preview, int total, int imported, int skipped, int failed,
                               List<ImportFailure> failures, List<ImportCase> sample) {
    }
}
