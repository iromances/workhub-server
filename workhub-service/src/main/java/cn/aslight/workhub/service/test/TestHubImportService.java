package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.test.TestCaseDraft;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseStep;
import cn.aslight.workhub.model.test.TestGenerationModels;
import cn.aslight.workhub.model.test.TestGenerationModels.ImportCase;
import cn.aslight.workhub.model.test.TestGenerationModels.ImportFailure;
import cn.aslight.workhub.model.test.TestGenerationModels.ImportStep;
import cn.aslight.workhub.model.test.TestGenerationModels.TestHubImportRequest;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.test.TestHubClient.RawCase;
import cn.aslight.workhub.service.test.TestHubClient.RawStep;
import cn.aslight.workhub.service.test.TestHubClient.Session;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 从 TestHub 一次性导入 AI 用例（REQ-e28a2785，Design 3.5 ⑤）。
 *
 * <p>登录 → 读 AI 用例列表 → 逐条映射 → 登出。凭据只在这一次调用的内存里用。
 * 导入的用例是草稿、来源记为导入，{@code origin} 记 {@code testhub:generated-case:{编号}}，按它去重：以前导过的跳过。
 * 预览只读回来给页面看，不写用例库。每条用例自己一个事务：一条不合格不影响其余，返回成功、跳过、失败的明细。</p>
 */
@Service
public class TestHubImportService {
    static final String ORIGIN_PREFIX = "testhub:generated-case:";
    /** 预览时给页面看的前若干条。 */
    static final int SAMPLE_SIZE = 20;
    private static final int MAX_STEPS = 20;
    private static final int MAX_STEP_CHARS = 1000;
    /** 前置条件、预期结果、数据要求三列是 TEXT，留出余量。 */
    private static final int MAX_TEXT_CHARS = 20000;
    private static final Pattern PROJECT = Pattern.compile("\\d{1,18}");

    private final TestHubClient testhub;
    private final TestCaseService caseService;
    private final TestCaseMapper caseMapper;
    private final IntakeMapper intakes;
    private final PermissionContextService permissions;

    public TestHubImportService(TestHubClient testhub, TestCaseService caseService, TestCaseMapper caseMapper,
                                IntakeMapper intakes, PermissionContextService permissions) {
        this.testhub = testhub;
        this.caseService = caseService;
        this.caseMapper = caseMapper;
        this.intakes = intakes;
        this.permissions = permissions;
    }

    public TestGenerationModels.ImportResult importCases(TestHubImportRequest request, String operator) {
        permissions.requireActiveUser(operator);
        URI base = TestHubClient.base(request.baseUrl());
        String username = request.username() == null ? "" : request.username().strip();
        if (username.isEmpty()) throw new IllegalArgumentException("请填写 TestHub 账号");
        if (request.password() == null || request.password().isEmpty()) throw new IllegalArgumentException("请填写 TestHub 密码");
        String project = request.project() == null ? "" : request.project().strip();
        if (!project.isEmpty() && !PROJECT.matcher(project).matches()) {
            throw new IllegalArgumentException("项目过滤请填 TestHub 里的项目编号（一个数字），或者留空");
        }
        // 真导入前先确认归属可用；预览不写库，不用查
        if (!request.previewOnly()) {
            caseService.requireOwner(request.businessLineCode(), request.systemName(), request.moduleId());
            if (request.intakeId() != null) requireIntake(request.intakeId());
        }

        Session session = testhub.login(base, username, request.password());
        List<RawCase> raw;
        try {
            raw = testhub.generatedCases(base, session.accessToken(), project);
        } finally {
            testhub.logout(base, session.refreshToken());
        }
        List<ImportCase> mapped = new ArrayList<>();
        for (RawCase item : raw) {
            ImportCase mappedCase = map(item);
            if (mappedCase != null) mapped.add(mappedCase);
        }
        if (request.previewOnly()) {
            return new TestGenerationModels.ImportResult(true, mapped.size(), 0, 0, 0, List.of(),
                    mapped.subList(0, Math.min(SAMPLE_SIZE, mapped.size())));
        }

        Set<String> existing = new HashSet<>();
        if (!mapped.isEmpty()) {
            for (String origin : caseMapper.findOrigins(mapped.stream().map(ImportCase::origin).toList())) {
                if (origin != null) existing.add(origin);
            }
        }
        int imported = 0;
        int skipped = 0;
        List<ImportFailure> failures = new ArrayList<>();
        for (ImportCase item : mapped) {
            if (existing.contains(item.origin())) {
                skipped++;
                continue;
            }
            String problem = problemOf(item);
            if (problem != null) {
                failures.add(new ImportFailure(item.title() == null ? "（无标题）" : item.title(), problem));
                continue;
            }
            TestCaseEntity entity = caseService.createDraft(new TestCaseDraft(request.businessLineCode(),
                    blankOrNull(request.systemName()), request.moduleId() != null && request.moduleId() > 0 ? request.moduleId() : null,
                    item.title().strip(), cap(item.preconditions()), stepsOf(item), cap(item.expectedResult()), cap(item.dataRequirements()),
                    item.priority(), item.caseType(), TestCaseEntity.DRAFT, TestCaseEntity.SOURCE_IMPORT, item.origin(), operator), operator);
            if (request.intakeId() != null) {
                caseService.linkQuietly(entity.getId(), request.intakeId(), TestCaseEntity.LINK_NEW, operator);
            }
            imported++;
        }
        return new TestGenerationModels.ImportResult(false, mapped.size(), imported, skipped, failures.size(), failures, List.of());
    }

    /** TestHub 的字段对到 WorkHub 的口径：优先级「紧急 / 高 / 中 / 低」对应 P0–P3，类型「功能 / 接口」对应功能 / 接口。 */
    static ImportCase map(RawCase raw) {
        if (raw == null || raw.id() == null) return null;
        List<ImportStep> steps = new ArrayList<>();
        for (RawStep step : raw.steps() == null ? List.<RawStep>of() : raw.steps()) {
            if (step == null) continue;
            steps.add(new ImportStep(step.stepNumber(), step.action(), step.expected()));
        }
        return new ImportCase(ORIGIN_PREFIX + raw.id(), raw.title(), raw.preconditions(), steps, raw.expectedResult(),
                raw.dataRequirements(), priority(raw.priority()), type(raw.caseType()));
    }

    /** 用例库的规矩：有标题、至少一步、每步有操作内容、最多 20 步。不合规的返回原因，不落库。 */
    static String problemOf(ImportCase item) {
        if (item.title() == null || item.title().isBlank()) return "没有标题";
        if (item.title().strip().length() > 300) return "标题超过 300 字";
        if (item.steps() == null || item.steps().isEmpty()) return "没有操作步骤";
        if (item.steps().size() > MAX_STEPS) return "操作步骤超过 " + MAX_STEPS + " 步";
        for (int index = 0; index < item.steps().size(); index++) {
            ImportStep step = item.steps().get(index);
            if (step == null || step.action() == null || step.action().isBlank()) return "第 " + (index + 1) + " 步没有写操作内容";
            if (step.action().strip().length() > MAX_STEP_CHARS) return "第 " + (index + 1) + " 步的操作内容超过 " + MAX_STEP_CHARS + " 字";
            if (step.expected() != null && step.expected().strip().length() > MAX_STEP_CHARS) {
                return "第 " + (index + 1) + " 步的预期超过 " + MAX_STEP_CHARS + " 字";
            }
        }
        return null;
    }

    private static List<TestCaseStep> stepsOf(ImportCase item) {
        List<TestCaseStep> steps = new ArrayList<>();
        for (ImportStep step : item.steps()) {
            steps.add(new TestCaseStep(steps.size() + 1, step.action().strip(), step.expected() == null ? "" : step.expected().strip()));
        }
        return steps;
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

    private IntakeRecordEntity requireIntake(Long intakeId) {
        IntakeRecordEntity intake = intakes.findById(intakeId);
        if (intake == null) throw new IllegalArgumentException("需求不存在：" + intakeId);
        return intake;
    }

    private static String blankOrNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    /** TestHub 给的长文本按列宽截断。 */
    private static String cap(String text) {
        return TestRoundService.cut(text, MAX_TEXT_CHARS);
    }
}
