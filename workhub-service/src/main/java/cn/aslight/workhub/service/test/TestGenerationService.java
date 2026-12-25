package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.DevelopmentAnalysisMapper;
import cn.aslight.workhub.dao.intake.IntakeClarificationAnalysisMapper;
import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestGenerationTaskMapper;
import cn.aslight.workhub.dao.test.TestModuleMapper;
import cn.aslight.workhub.dao.test.TestPointMapper;
import cn.aslight.workhub.model.intake.IntakeClarificationAnalysisEntity;
import cn.aslight.workhub.model.intake.IntakeClarificationItem;
import cn.aslight.workhub.model.intake.IntakeHistoryEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.skill.SkillEntity;
import cn.aslight.workhub.model.skill.SkillModels;
import cn.aslight.workhub.model.test.TestCaseDraft;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseStep;
import cn.aslight.workhub.model.test.TestGenerationModels;
import cn.aslight.workhub.model.test.TestGenerationModels.GeneratedCase;
import cn.aslight.workhub.model.test.TestGenerationModels.GeneratedTestPoint;
import cn.aslight.workhub.model.test.TestGenerationModels.GenerationResult;
import cn.aslight.workhub.model.test.TestGenerationTaskEntity;
import cn.aslight.workhub.model.test.TestModuleEntity;
import cn.aslight.workhub.model.test.TestPointEntity;
import cn.aslight.workhub.model.test.TestPointResponse;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiGatewayRequest;
import cn.aslight.workhub.service.ai.AiGatewayResult;
import cn.aslight.workhub.service.ai.AiUseCaseDefinitions;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.skill.SkillPromptService;
import cn.aslight.workhub.service.skill.SkillResolveService;
import cn.aslight.workhub.service.skill.SkillService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * AI 生成任务（REQ-e28a2785，Design 3.5 ②③）：出测试点、出用例。
 *
 * <p>任务在后台调 AI 场景，专业经验在技能里（场景引用的技能加发起人临时加选的）。任务本身不产生任何测试点或用例：
 * 模型输出先记在任务上给人看，确认后选中的条目才落库。同一需求同一类型有未结束的任务时不重复发起。</p>
 */
@Service
public class TestGenerationService {
    static final String OUTPUT_SCHEMA_POINTS = """
            {
              "type": "object",
              "properties": {
                "clarifyQuestions": { "type": "array", "items": { "type": "string" } },
                "hiddenRisks": { "type": "array", "items": { "type": "string" } },
                "coverageSummary": { "type": ["string", "null"] },
                "testPoints": {
                  "type": "array",
                  "items": {
                    "type": "object",
                    "properties": {
                      "title": { "type": "string" },
                      "description": { "type": ["string", "null"] },
                      "moduleName": { "type": ["string", "null"] },
                      "requirementSource": { "type": ["string", "null"] },
                      "sceneType": { "type": "string", "enum": ["NORMAL", "ABNORMAL", "BOUNDARY"] },
                      "riskLevel": { "type": "string", "enum": ["HIGH", "MEDIUM", "LOW"] }
                    },
                    "required": ["title"],
                    "additionalProperties": false
                  }
                }
              },
              "required": ["testPoints", "clarifyQuestions", "hiddenRisks"],
              "additionalProperties": false
            }
            """;
    static final String OUTPUT_SCHEMA_CASES = """
            {
              "type": "object",
              "properties": {
                "clarifyQuestions": { "type": "array", "items": { "type": "string" } },
                "hiddenRisks": { "type": "array", "items": { "type": "string" } },
                "coverageSummary": { "type": ["string", "null"] },
                "cases": {
                  "type": "array",
                  "items": {
                    "type": "object",
                    "properties": {
                      "testPointRef": { "type": ["string", "null"] },
                      "title": { "type": "string" },
                      "moduleName": { "type": ["string", "null"] },
                      "priority": { "type": "string", "enum": ["P0", "P1", "P2", "P3"] },
                      "caseType": { "type": "string", "enum": ["FUNCTION", "API", "UI", "PERFORMANCE", "SECURITY"] },
                      "preconditions": { "type": ["string", "null"] },
                      "steps": {
                        "type": "array",
                        "items": {
                          "type": "object",
                          "properties": {
                            "action": { "type": "string" },
                            "expected": { "type": ["string", "null"] }
                          },
                          "required": ["action"],
                          "additionalProperties": false
                        }
                      },
                      "expectedResult": { "type": ["string", "null"] },
                      "dataRequirements": { "type": ["string", "null"] }
                    },
                    "required": ["title", "steps"],
                    "additionalProperties": false
                  }
                }
              },
              "required": ["cases", "clarifyQuestions", "hiddenRisks"],
              "additionalProperties": false
            }
            """;
    private static final String NO_SKILLS_NOTE = "本次没有用到技能";
    private static final String PARSE_FAILED = "模型输出不是约定的格式，无法采用";
    /** 场景没登记、接入没配或停用：这类内部异常的原文可能带通道细节，只给一句能看懂的。 */
    private static final String SCENE_UNAVAILABLE = "AI 场景没有配置好，或者模型接入不可用，请管理员检查场景配置";
    private static final int MAX_ERROR_CHARS = 500;
    /** 需求正文给模型的长度上限；再长的由模型按澄清结论和任务拆解补足。 */
    static final int MAX_REQUIREMENT_CHARS = 20000;
    static final int MAX_STEP_CHARS = 1000;
    static final int MAX_STEPS = 20;
    static final String POINT_EDIT = "test:point:edit";
    static final String CASE_EDIT = "test:case:edit";
    private static final int MAX_SKILLS = 20;
    private static final int MAX_TEXT_FIELD_CHARS = 20000;
    private static final TypeReference<List<Long>> LONG_LIST = new TypeReference<>() {
    };
    private static final Logger log = LoggerFactory.getLogger(TestGenerationService.class);

    private final TestGenerationTaskMapper tasks;
    private final IntakeMapper intakes;
    private final DevelopmentAnalysisMapper analyses;
    private final IntakeClarificationAnalysisMapper clarifications;
    private final IntakeHistoryMapper histories;
    private final TestPointMapper pointMapper;
    private final TestPointService pointService;
    private final TestCaseService caseService;
    private final TestModuleMapper modules;
    private final SkillService skillService;
    private final SkillResolveService skillResolver;
    private final AiGatewayClient gateway;
    private final TaskExecutor executor;
    private final PermissionContextService permissions;
    private final ObjectMapper json;

    public TestGenerationService(TestGenerationTaskMapper tasks, IntakeMapper intakes, DevelopmentAnalysisMapper analyses,
                                 IntakeClarificationAnalysisMapper clarifications, IntakeHistoryMapper histories,
                                 TestPointMapper pointMapper, TestPointService pointService, TestCaseService caseService,
                                 TestModuleMapper modules, SkillService skillService, SkillResolveService skillResolver,
                                 AiGatewayClient gateway,
                                 @Qualifier("workhubTaskExecutor") TaskExecutor executor,
                                 PermissionContextService permissions, ObjectMapper json) {
        this.tasks = tasks;
        this.intakes = intakes;
        this.analyses = analyses;
        this.clarifications = clarifications;
        this.histories = histories;
        this.pointMapper = pointMapper;
        this.pointService = pointService;
        this.caseService = caseService;
        this.modules = modules;
        this.skillService = skillService;
        this.skillResolver = skillResolver;
        this.gateway = gateway;
        this.executor = executor;
        this.permissions = permissions;
        this.json = json;
    }

    /** 这个需求某一类型最近的一次任务；没有就返回空。页面打开时接着上次看。 */
    @Transactional(readOnly = true)
    public TestGenerationModels.TaskResponse latest(Long intakeId, String taskType, String operator) {
        permissions.requireActiveUser(operator);
        if (intakeId == null || intakes.findById(intakeId) == null) throw new IllegalArgumentException("需求不存在：" + intakeId);
        TestGenerationTaskEntity task = tasks.findLatest(intakeId, normalizeType(taskType));
        return task == null ? null : toResponse(task);
    }

    @Transactional(readOnly = true)
    public TestGenerationModels.TaskResponse detail(Long id, String operator) {
        permissions.requireActiveUser(operator);
        return toResponse(requireTask(id));
    }

    /** 发起一次生成。同一需求同一类型有未结束的任务时，直接返回那条。 */
    public TestGenerationModels.TaskResponse start(TestGenerationModels.StartRequest request, String operator) {
        permissions.requireActiveUser(operator);
        String type = normalizeType(request.taskType());
        requireTypePermission(type, operator);
        IntakeRecordEntity intake = requireIntake(request.intakeId());
        List<Long> pointIds = List.of();
        if (TestGenerationModels.TEST_CASE.equals(type)) {
            pointIds = requireConfirmedPoints(intake.getId(), request.testPointIds());
        }
        List<Long> skillIds = visibleSkills(request.skillIds(), operator);
        TestGenerationTaskEntity open = tasks.findOpen(intake.getId(), type);
        if (open != null) return toResponse(open);

        TestGenerationTaskEntity task = new TestGenerationTaskEntity();
        task.setIntakeId(intake.getId());
        task.setTaskType(type);
        task.setStatus(TestGenerationModels.PENDING);
        task.setInputJson(write(new TestGenerationModels.Input(pointIds, skillIds, blankToNull(request.systemName()),
                request.moduleId())));
        task.setCreatedBy(operator);
        tasks.insert(task);
        // 不放在事务里：插入自己提交，后台线程一上来就能读到这一行
        executor.execute(() -> execute(task.getId(), operator));
        return toResponse(task);
    }

    /** 后台执行：领任务、调 AI 场景、把结果或失败原因记回任务。 */
    void execute(Long id, String operator) {
        if (tasks.start(id) != 1) return;
        try {
            TestGenerationTaskEntity task = tasks.findById(id);
            String useCase = useCase(task.getTaskType());
            TestGenerationModels.Input input = read(task.getInputJson(), TestGenerationModels.Input.class);
            IntakeRecordEntity intake = requireIntake(task.getIntakeId());
            List<SkillResolveService.Resolved> resolved = skillResolver.forScene(useCase, input.skillIds(), operator);
            tasks.recordSkills(id, write(resolved.stream().map(SkillResolveService.Resolved::id).toList()));
            Map<String, Object> variables = buildVariables(task.getTaskType(), intake, input.testPointIds(), resolved);
            AiGatewayResult result = gateway.executeStructured(AiGatewayRequest.withVariables(useCase, variables, null,
                    List.of(), List.of(), schema(task.getTaskType())));
            if (!result.succeeded()) {
                tasks.fail(id, cut(result.failureSummary() == null ? "模型调用失败" : result.failureSummary(), MAX_ERROR_CHARS));
                return;
            }
            GenerationResult parsed = json.readerFor(GenerationResult.class)
                    .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(result.output());
            if (parsed == null || (TestGenerationModels.TEST_CASE.equals(task.getTaskType()) && parsed.cases() == null)
                    || (TestGenerationModels.TEST_POINT.equals(task.getTaskType()) && parsed.testPoints() == null)) {
                throw new IllegalArgumentException(PARSE_FAILED);
            }
            tasks.succeed(id, write(normalize(parsed)));
        } catch (Exception ex) {
            // 失败只记一句能看懂的原因，不把模型原文、通道细节写进任务
            String message = ex instanceof IllegalArgumentException ? ex.getMessage()
                    : ex instanceof IllegalStateException ? SCENE_UNAVAILABLE : PARSE_FAILED;
            log.warn("AI generation task failed. taskId={}, errorType={}", id, ex.getClass().getSimpleName());
            tasks.fail(id, cut(message == null || message.isBlank() ? PARSE_FAILED : message, MAX_ERROR_CHARS));
        }
    }

    /**
     * 确认采用：只有选中的条目落库。出测试点：落成已确认的测试点并写需求历史；出用例：进用例库（草稿、来源 AI）、
     * 挂到需求、回填测试点。序号越界或任务没成功就拒绝。
     */
    @Transactional
    public TestGenerationModels.ConfirmResult confirm(Long id, TestGenerationModels.ConfirmRequest request, String operator) {
        permissions.requireActiveUser(operator);
        TestGenerationTaskEntity task = requireTask(id);
        requireTypePermission(task.getTaskType(), operator);
        if (!TestGenerationModels.SUCCESS.equals(task.getStatus())) {
            throw new IllegalArgumentException("任务还没有生成成功，不能确认");
        }
        if (task.getConfirmedCount() != null) {
            throw new IllegalArgumentException("这次生成已经确认过了，不能重复确认");
        }
        GenerationResult result = requireResult(task);
        boolean cases = TestGenerationModels.TEST_CASE.equals(task.getTaskType());
        int size = cases ? nvl(result.cases()).size() : nvl(result.testPoints()).size();
        List<Integer> indexes = normalizeIndexes(request.indexes(), size);
        TestGenerationModels.Input input = read(task.getInputJson(), TestGenerationModels.Input.class);
        int created = cases
                ? confirmCases(task, input, nvl(result.cases()), indexes, request, operator)
                : confirmPoints(task, nvl(result.testPoints()), indexes, operator);
        if (tasks.confirm(id, indexes.size(), operator) != 1) {
            throw new IllegalArgumentException("这次生成刚被别人确认过了，请刷新后重试");
        }
        return new TestGenerationModels.ConfirmResult(created, indexes.size());
    }

    private int confirmPoints(TestGenerationTaskEntity task, List<GeneratedTestPoint> items, List<Integer> indexes, String operator) {
        List<TestPointResponse.Draft> drafts = new ArrayList<>();
        for (int index : indexes) {
            GeneratedTestPoint item = items.get(index);
            String title = cut(item == null ? null : item.title(), 300);
            if (title == null) continue;
            drafts.add(new TestPointResponse.Draft(title, cut(item.description(), 5000), cut(item.moduleName(), 128),
                    cut(item.requirementSource(), 500), item.sceneType(), item.riskLevel(), TestPointEntity.SOURCE_AI,
                    "generation:" + task.getId() + ":" + index));
        }
        // createDrafts 自己会写一条需求修改历史
        return pointService.createDrafts(task.getIntakeId(), drafts, TestPointEntity.CONFIRMED, operator,
                "AI 生成测试点 " + items.size() + " 条，确认 " + drafts.size() + " 条");
    }

    private int confirmCases(TestGenerationTaskEntity task, TestGenerationModels.Input input, List<GeneratedCase> items,
                             List<Integer> indexes, TestGenerationModels.ConfirmRequest request, String operator) {
        String businessLine = requireIntake(task.getIntakeId()).getBusinessLineCode();
        TestIntakeContext.Snapshot context = TestIntakeContext.load(intakes, analyses, json, task.getIntakeId());
        Owner fallback = fallbackOwner(businessLine, input, request);
        List<TestPointEntity> points = new ArrayList<>();
        for (Long pointId : nvl(input.testPointIds())) {
            TestPointEntity point = pointId == null ? null : pointMapper.findById(pointId);
            if (point != null && Objects.equals(point.getIntakeId(), task.getIntakeId())) points.add(point);
        }
        // 先把每一条都算好：用例服务的校验在事务里，半路抛异常会让整批回滚，所以不合格的条目在这里就剔除
        List<Planned> planned = new ArrayList<>();
        for (int index : indexes) {
            Planned plan = plan(task.getId(), items.get(index), index, context, fallback, points);
            if (plan != null) planned.add(plan);
        }
        int created = 0;
        // 一个测试点只记一条用例：多条用例都指向它时，第一条算数
        Set<Long> attached = new HashSet<>();
        for (Planned plan : planned) {
            TestCaseEntity entity = caseService.createDraft(plan.draft(), operator);
            caseService.linkQuietly(entity.getId(), task.getIntakeId(), TestCaseEntity.LINK_NEW, operator);
            if (plan.pointId() != null && attached.add(plan.pointId())) {
                pointService.attachCase(plan.pointId(), entity.getId(), operator);
            }
            created++;
        }
        if (created > 0) {
            IntakeHistoryEntity entry = new IntakeHistoryEntity();
            entry.setIntakeId(task.getIntakeId());
            entry.setActionType("TEST_CASE_GENERATE");
            entry.setActionSummary("确认 AI 生成的用例");
            entry.setDetailText("AI 生成用例 " + items.size() + " 条，确认 " + created + " 条；来源是草稿，进用例评审后再使用");
            entry.setOperatorUserName(operator);
            histories.insert(entry);
        }
        return created;
    }

    /** 一条模型给的用例能不能落库：标题、步骤、优先级、类型都按用例库的规矩规范化；缺标题或没有一步的不要。 */
    private Planned plan(Long taskId, GeneratedCase item, int index, TestIntakeContext.Snapshot context, Owner fallback,
                         List<TestPointEntity> points) {
        if (item == null) return null;
        String title = cut(item.title(), 300);
        List<TestCaseStep> steps = new ArrayList<>();
        for (TestGenerationModels.CaseStep step : nvl(item.steps())) {
            if (step == null) continue;
            String action = cut(step.action(), MAX_STEP_CHARS);
            if (action == null) continue;
            steps.add(new TestCaseStep(steps.size() + 1, action, cut(step.expected(), MAX_STEP_CHARS)));
            if (steps.size() == MAX_STEPS) break;
        }
        if (title == null || steps.isEmpty()) return null;
        Owner owner = resolveOwner(context, fallback, item.moduleName());
        TestCaseDraft draft = new TestCaseDraft(owner.businessLineCode(), owner.systemName(), owner.moduleId(), title,
                cut(item.preconditions(), MAX_TEXT_FIELD_CHARS), steps, cut(item.expectedResult(), MAX_TEXT_FIELD_CHARS),
                cut(item.dataRequirements(), MAX_TEXT_FIELD_CHARS), priority(item.priority()), type(item.caseType()),
                TestCaseEntity.DRAFT, TestCaseEntity.SOURCE_AI, "generation:" + taskId + ":" + index, null);
        return new Planned(draft, pointId(item.testPointRef(), points));
    }

    /** 用例里的模块名能在需求涉及系统的模块树里找到同名模块就归到那里，找不到归到确认时指定的兜底节点。 */
    private Owner resolveOwner(TestIntakeContext.Snapshot context, Owner fallback, String moduleName) {
        String name = cut(moduleName, 128);
        if (name != null && !context.involvedSystems().isEmpty()) {
            TestModuleEntity module = modules.findEnabledByNameInSystems(context.intake().getBusinessLineCode(),
                    context.involvedSystems(), name);
            if (module != null) return new Owner(module.getBusinessLineCode(), module.getSystemName(), module.getId());
        }
        return fallback;
    }

    private Owner fallbackOwner(String businessLine, TestGenerationModels.Input input, TestGenerationModels.ConfirmRequest request) {
        Long moduleId = request.moduleId() != null && request.moduleId() > 0 ? request.moduleId()
                : input.moduleId() != null && input.moduleId() > 0 ? input.moduleId() : null;
        if (moduleId != null) {
            TestModuleEntity module = modules.findById(moduleId);
            if (module == null) throw new IllegalArgumentException("所属模块不存在：" + moduleId);
            if (!TestModuleEntity.ENABLED.equals(module.getStatus())) {
                throw new IllegalArgumentException("所属模块「" + module.getModuleName() + "」已停用");
            }
            if (!Objects.equals(module.getBusinessLineCode(), businessLine)) {
                throw new IllegalArgumentException("所属模块不在需求的业务线下");
            }
            return new Owner(module.getBusinessLineCode(), module.getSystemName(), module.getId());
        }
        String system = blankToNull(request.systemName()) != null ? request.systemName().trim()
                : blankToNull(input.systemName()) == null ? "" : input.systemName().trim();
        if (system.length() > 128) throw new IllegalArgumentException("系统名最多 128 字");
        return new Owner(businessLine, system, 0L);
    }

    private Map<String, Object> buildVariables(String taskType, IntakeRecordEntity intake, List<Long> pointIds,
                                               List<SkillResolveService.Resolved> resolved) {
        TestIntakeContext.Snapshot context = TestIntakeContext.load(intakes, analyses, json, intake.getId());
        String requirement = cut(requirementText(intake), MAX_REQUIREMENT_CHARS);
        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("requirementTitle", firstNonBlank(intake.getRequirementName(), intake.getApprovalTitle(), "未命名需求"));
        variables.put("requirementSummary", requirement == null ? "（需求没有正文）" : requirement);
        variables.put("clarification", clarificationText(clarifications.findLatestByIntakeId(intake.getId())));
        variables.put("workItems", workItemsText(context.workItems()));
        variables.put("involvedSystems", context.involvedSystems().isEmpty() ? "（未识别）" : String.join("、", context.involvedSystems()));
        if (TestGenerationModels.TEST_CASE.equals(taskType)) {
            variables.put("testPoints", testPointsText(pointIds));
        }
        variables.put("skills", SkillPromptService.text(resolved));
        return variables;
    }

    private String testPointsText(List<Long> pointIds) {
        List<TestPointEntity> points = new ArrayList<>();
        for (Long pointId : nvl(pointIds)) {
            TestPointEntity point = pointId == null ? null : pointMapper.findById(pointId);
            if (point != null) points.add(point);
        }
        StringBuilder text = new StringBuilder();
        int no = 0;
        for (TestPointEntity point : points) {
            text.append(++no).append(". ").append(nvl(point.getTitle()));
            if (point.getDescription() != null && !point.getDescription().isBlank()) text.append("：").append(point.getDescription().strip());
            if (point.getModuleName() != null && !point.getModuleName().isBlank()) text.append("（模块：").append(point.getModuleName()).append("）");
            text.append('\n');
        }
        return text.isEmpty() ? "（没有已确认的测试点）" : text.toString();
    }

    /** 澄清结论拼给模型：每项「标题：回复（状态）」；没回复的写明没回复，模型不要把问题当结论。 */
    String clarificationText(IntakeClarificationAnalysisEntity analysis) {
        if (analysis == null || analysis.getItemsJson() == null || analysis.getItemsJson().isBlank()) return "（没有澄清记录）";
        List<IntakeClarificationItem> items;
        try {
            items = json.readerForListOf(IntakeClarificationItem.class)
                    .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(analysis.getItemsJson());
        } catch (Exception ex) {
            return "（澄清记录读不出来）";
        }
        StringBuilder text = new StringBuilder();
        for (IntakeClarificationItem item : items == null ? List.<IntakeClarificationItem>of() : items) {
            if (item == null || item.title() == null || item.title().isBlank()) continue;
            text.append("- ").append(item.title().strip());
            if (item.responseText() != null && !item.responseText().isBlank()) text.append("：").append(item.responseText().strip());
            else text.append("：（还没回复）");
            if (item.status() != null && !item.status().isBlank()) text.append("（状态：").append(item.status()).append("）");
            text.append('\n');
        }
        return text.isEmpty() ? "（没有澄清记录）" : cut(text.toString(), MAX_TEXT_FIELD_CHARS);
    }

    static String workItemsText(List<TestIntakeContext.WorkItem> workItems) {
        if (workItems == null || workItems.isEmpty()) return "（没有已确认的研发任务）";
        StringBuilder text = new StringBuilder();
        for (TestIntakeContext.WorkItem item : workItems) {
            if (item == null || item.title() == null || item.title().isBlank()) continue;
            text.append("- ").append(item.title().strip());
            List<String> parts = new ArrayList<>();
            if (item.moduleName() != null && !item.moduleName().isBlank()) parts.add("模块：" + item.moduleName());
            if (item.systemTags() != null && !item.systemTags().isEmpty()) parts.add("系统：" + String.join("、", item.systemTags()));
            if (!parts.isEmpty()) text.append("（").append(String.join("；", parts)).append("）");
            text.append('\n');
        }
        return text.isEmpty() ? "（没有已确认的研发任务）" : cut(text.toString(), MAX_TEXT_FIELD_CHARS);
    }

    /** 确认的序号：去重升序；越界的直接拒绝，不悄悄丢。 */
    static List<Integer> normalizeIndexes(List<Integer> indexes, int size) {
        if (indexes == null || indexes.isEmpty()) throw new IllegalArgumentException("先勾选要采用的条目");
        LinkedHashSet<Integer> unique = new LinkedHashSet<>();
        for (Integer index : indexes) {
            if (index == null || index < 0 || index >= size) {
                throw new IllegalArgumentException("选中的条目序号超出范围：" + index);
            }
            unique.add(index);
        }
        return unique.stream().sorted().toList();
    }

    private static String requirementText(IntakeRecordEntity intake) {
        List<String> parts = new ArrayList<>();
        if (intake.getRequirementSummary() != null && !intake.getRequirementSummary().isBlank()) parts.add(intake.getRequirementSummary().strip());
        if (intake.getRequirementDigest() != null && !intake.getRequirementDigest().isBlank()) parts.add(intake.getRequirementDigest().strip());
        if (intake.getRemark() != null && !intake.getRemark().isBlank()) parts.add("备注：" + intake.getRemark().strip());
        return parts.isEmpty() ? null : String.join("\n\n", parts);
    }

    private List<Long> requireConfirmedPoints(Long intakeId, List<Long> pointIds) {
        if (pointIds == null || pointIds.isEmpty()) throw new IllegalArgumentException("出用例要先选已确认的测试点");
        LinkedHashSet<Long> unique = new LinkedHashSet<>();
        for (Long pointId : pointIds) {
            if (pointId == null) continue;
            TestPointEntity point = pointMapper.findById(pointId);
            if (point == null || !Objects.equals(point.getIntakeId(), intakeId)) {
                throw new IllegalArgumentException("测试点不存在，或者不属于这个需求：" + pointId);
            }
            if (!TestPointEntity.CONFIRMED.equals(point.getStatus())) {
                throw new IllegalArgumentException("只能用已确认的测试点出用例，「" + point.getTitle() + "」还没确认");
            }
            unique.add(pointId);
        }
        if (unique.isEmpty()) throw new IllegalArgumentException("出用例要先选已确认的测试点");
        return List.copyOf(unique);
    }

    private List<Long> visibleSkills(List<Long> skillIds, String operator) {
        if (skillIds == null || skillIds.isEmpty()) return List.of();
        LinkedHashSet<Long> unique = new LinkedHashSet<>();
        for (Long skillId : skillIds) {
            if (skillId != null) unique.add(skillId);
        }
        if (unique.size() > MAX_SKILLS) throw new IllegalArgumentException("一次最多加选 " + MAX_SKILLS + " 个技能");
        for (Long skillId : unique) {
            // 公司技能和自己的私人技能才看得见；别人的私人技能在这里就被拒
            SkillModels.Detail skill = skillService.detail(skillId, operator);
            if (!SkillEntity.ENABLED.equals(skill.status())) {
                throw new IllegalArgumentException("技能「" + skill.name() + "」没有启用，不能加选");
            }
        }
        return List.copyOf(unique);
    }

    /** 模型回的 testPointRef 是发起时传给它的编号（从 1 起）；对不上、或者那个测试点已经有用例，就不连。 */
    private static Long pointId(String testPointRef, List<TestPointEntity> points) {
        if (testPointRef == null || testPointRef.isBlank()) return null;
        int no;
        try {
            no = Integer.parseInt(testPointRef.strip());
        } catch (NumberFormatException ex) {
            return null;
        }
        if (no < 1 || no > points.size()) return null;
        TestPointEntity point = points.get(no - 1);
        return point.getCaseId() == null ? point.getId() : null;
    }

    private static String priority(String raw) {
        try {
            return TestCaseStateRules.normalizePriority(raw, "P1");
        } catch (IllegalArgumentException ex) {
            return "P1";
        }
    }

    private static String type(String raw) {
        try {
            return TestCaseStateRules.normalizeType(raw, TestCaseEntity.CASE_TYPES.get(0));
        } catch (IllegalArgumentException ex) {
            return TestCaseEntity.CASE_TYPES.get(0);
        }
    }

    private static GenerationResult normalize(GenerationResult result) {
        return new GenerationResult(clean(result.clarifyQuestions()), clean(result.hiddenRisks()),
                cut(result.coverageSummary(), MAX_TEXT_FIELD_CHARS), result.testPoints() == null ? List.of() : result.testPoints(),
                result.cases() == null ? List.of() : result.cases());
    }

    /** 模型给的清单每条截到 1000 字、最多 50 条，去掉空串和控制字符。 */
    private static List<String> clean(List<String> items) {
        List<String> cleaned = new ArrayList<>();
        for (String item : items == null ? List.<String>of() : items) {
            String text = cut(item, 1000);
            if (text != null) cleaned.add(text);
            if (cleaned.size() == 50) break;
        }
        return cleaned;
    }

    private static String useCase(String taskType) {
        return TestGenerationModels.TEST_CASE.equals(taskType) ? AiUseCaseDefinitions.TEST_CASE_GENERATE : AiUseCaseDefinitions.TEST_POINT_GENERATE;
    }

    private static String schema(String taskType) {
        return TestGenerationModels.TEST_CASE.equals(taskType) ? OUTPUT_SCHEMA_CASES : OUTPUT_SCHEMA_POINTS;
    }

    private static String normalizeType(String taskType) {
        String type = taskType == null ? "" : taskType.trim().toUpperCase(Locale.ROOT);
        if (!TestGenerationModels.TEST_POINT.equals(type) && !TestGenerationModels.TEST_CASE.equals(type)) {
            throw new IllegalArgumentException("任务类型只能是出测试点（TEST_POINT）或出用例（TEST_CASE）");
        }
        return type;
    }

    private GenerationResult requireResult(TestGenerationTaskEntity task) {
        GenerationResult result = task.getResultJson() == null ? null : read(task.getResultJson(), GenerationResult.class);
        if (result == null) throw new IllegalArgumentException("这次生成没有留下结果");
        return result;
    }

    private TestGenerationTaskEntity requireTask(Long id) {
        TestGenerationTaskEntity task = id == null ? null : tasks.findById(id);
        if (task == null) throw new IllegalArgumentException("生成任务不存在：" + id);
        return task;
    }

    /**
     * 出测试点要「维护测试点」，出用例要「维护用例」。接口上按两者任一放行（页面两个入口都在同一个对话框里），
     * 所以落到哪一种由任务类型决定，在这里再卡一次：只有测试点权限的人不能借「出用例」往用例库里写。
     */
    private void requireTypePermission(String taskType, String operator) {
        String code = TestGenerationModels.TEST_CASE.equals(taskType) ? CASE_EDIT : POINT_EDIT;
        SysUserEntity user = permissions.requireActiveUser(operator);
        List<String> codes = user == null ? List.of() : permissions.permissionCodes(user.getId());
        if (codes == null || !codes.contains(code)) {
            throw new AccessDeniedException(TestGenerationModels.TEST_CASE.equals(taskType)
                    ? "没有「维护用例」权限，不能生成或采用用例" : "没有「维护测试点」权限，不能生成或采用测试点");
        }
    }

    private IntakeRecordEntity requireIntake(Long intakeId) {
        IntakeRecordEntity intake = intakeId == null ? null : intakes.findById(intakeId);
        if (intake == null) throw new IllegalArgumentException("需求不存在：" + intakeId);
        return intake;
    }

    private TestGenerationModels.TaskResponse toResponse(TestGenerationTaskEntity task) {
        List<Long> skillIds = task.getSkillIdsJson() == null ? List.of() : read(task.getSkillIdsJson(), LONG_LIST);
        boolean settled = TestGenerationModels.SUCCESS.equals(task.getStatus()) || TestGenerationModels.FAILED.equals(task.getStatus());
        String note = settled && task.getSkillIdsJson() != null && skillIds.isEmpty() ? NO_SKILLS_NOTE : null;
        return new TestGenerationModels.TaskResponse(task.getId(), task.getIntakeId(), task.getTaskType(), task.getStatus(), skillIds,
                note, task.getInputJson() == null ? null : read(task.getInputJson(), TestGenerationModels.Input.class),
                task.getResultJson() == null ? null : read(task.getResultJson(), GenerationResult.class), task.getErrorMessage(),
                task.getConfirmedCount(), task.getConfirmedBy(), task.getConfirmedAt(), task.getCreatedBy(), task.getCreatedAt(),
                task.getVersion() == null ? 0L : task.getVersion());
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("生成任务的内容序列化失败", ex);
        }
    }

    private <T> T read(String text, Class<T> type) {
        try {
            return json.readerFor(type).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(text);
        } catch (Exception ex) {
            throw new IllegalStateException("生成任务里保存的内容读不出来", ex);
        }
    }

    private <T> T read(String text, TypeReference<T> type) {
        try {
            return json.readValue(text, type);
        } catch (Exception ex) {
            throw new IllegalStateException("生成任务里保存的内容读不出来", ex);
        }
    }

    /** AI 给的文本是不可信文本：去掉控制字符，按长度截断。 */
    private static String cut(String text, int max) {
        return TestRoundService.cut(text, max);
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value;
        }
        return "";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static <T> List<T> nvl(List<T> list) {
        return list == null ? List.of() : list;
    }

    private record Owner(String businessLineCode, String systemName, Long moduleId) {
    }

    private record Planned(TestCaseDraft draft, Long pointId) {
    }
}
