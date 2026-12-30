package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.DevelopmentAnalysisMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.test.TestCaseHistoryMapper;
import cn.aslight.workhub.dao.test.TestCaseLinkMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestCaseSeqMapper;
import cn.aslight.workhub.dao.test.TestModuleMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.test.IdCount;
import cn.aslight.workhub.model.test.NameCount;
import cn.aslight.workhub.model.test.TestCaseBatchLinkRequest;
import cn.aslight.workhub.model.test.TestCaseDraft;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestCaseFilter;
import cn.aslight.workhub.model.test.TestCaseForm;
import cn.aslight.workhub.model.test.TestCaseHistoryEntity;
import cn.aslight.workhub.model.test.TestCaseHistoryResponse;
import cn.aslight.workhub.model.test.TestCaseImportResult;
import cn.aslight.workhub.model.test.TestCaseLinkRequest;
import cn.aslight.workhub.model.test.TestCaseLinkRow;
import cn.aslight.workhub.model.test.TestCaseReuseResponse;
import cn.aslight.workhub.model.test.TestCaseResponse;
import cn.aslight.workhub.model.test.TestCaseStep;
import cn.aslight.workhub.model.test.TestCaseUpdateRequest;
import cn.aslight.workhub.model.test.TestModuleEntity;
import cn.aslight.workhub.service.auth.PermissionContextService;
import com.fasterxml.jackson.core.JacksonException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 用例库（REQ-e28a2785，Design 3.3、3.4）。
 *
 * <p>每条用例有编号、归属（业务线 / 系统 / 模块树的任意一级）、分步表格和修改记录；可以挂多个需求并区分新写和复用。</p>
 */
@Service
public class TestCaseService {
    private static final int MAX_IMPORT_ROWS = 5000;
    private static final int HISTORY_LIMIT = 100;
    private static final String STALE = "这条用例刚被别人改过，请刷新后重试";
    private static final TypeReference<List<TestCaseStep>> STEP_LIST = new TypeReference<>() {
    };
    private static final TypeReference<List<TestCaseHistoryResponse.FieldChange>> CHANGE_LIST = new TypeReference<>() {
    };

    private final TestCaseMapper cases;
    private final TestCaseLinkMapper links;
    private final TestCaseHistoryMapper histories;
    private final TestCaseSeqMapper seqs;
    private final TestModuleMapper modules;
    private final IntakeMapper intakes;
    private final DevelopmentAnalysisMapper analyses;
    private final BusinessLineMapper lines;
    private final ObjectMapper objectMapper;
    private final PermissionContextService permissions;
    private final TestCaseExcelService excel;

    public TestCaseService(TestCaseMapper cases, TestCaseLinkMapper links, TestCaseHistoryMapper histories,
                           TestCaseSeqMapper seqs, TestModuleMapper modules, IntakeMapper intakes,
                           DevelopmentAnalysisMapper analyses, BusinessLineMapper lines, ObjectMapper objectMapper,
                           PermissionContextService permissions, TestCaseExcelService excel) {
        this.cases = cases;
        this.links = links;
        this.histories = histories;
        this.seqs = seqs;
        this.modules = modules;
        this.intakes = intakes;
        this.analyses = analyses;
        this.lines = lines;
        this.objectMapper = objectMapper;
        this.permissions = permissions;
        this.excel = excel;
    }

    public record Page(long total, List<TestCaseResponse> items) {
    }

    /** 用例所在的节点。 */
    private record Owner(String businessLineCode, String systemName, Long moduleId) {
    }

    // ---- 查 ----

    @Transactional(readOnly = true)
    public Page page(TestCaseFilter filter) {
        requireText(filter.businessLineCode(), "请选择业务线");
        return new Page(cases.count(filter), toResponses(cases.findPage(filter)));
    }

    @Transactional(readOnly = true)
    public TestCaseResponse detail(Long id) {
        TestCaseEntity entity = requireCase(id);
        List<TestCaseResponse.LinkedIntake> linked = new ArrayList<>();
        for (TestCaseLinkRow row : links.findByCaseId(id)) {
            IntakeRecordEntity intake = intakes.findById(row.getIntakeId());
            linked.add(new TestCaseResponse.LinkedIntake(row.getIntakeId(), row.getLinkType(),
                    intake == null ? null : intake.getRequirementName()));
        }
        return toResponse(entity, modulePath(entity.getModuleId()), linked);
    }

    @Transactional(readOnly = true)
    public List<TestCaseHistoryResponse> history(Long id) {
        requireCase(id);
        List<TestCaseHistoryResponse> result = new ArrayList<>();
        for (TestCaseHistoryEntity entity : histories.findByCaseId(id, HISTORY_LIMIT)) {
            result.add(TestCaseHistoryResponse.of(entity, readChanges(entity.getDetailJson())));
        }
        return result;
    }

    /** 「按系统复用」：需求涉及的每个系统下有哪些模块、各有多少在用用例和回归集用例，数字都不含下级。 */
    @Transactional(readOnly = true)
    public TestCaseReuseResponse reuseCandidates(Long intakeId) {
        TestIntakeContext.Snapshot snapshot = TestIntakeContext.load(intakes, analyses, objectMapper, intakeId);
        String businessLineCode = snapshot.intake().getBusinessLineCode();
        List<TestCaseReuseResponse.SystemCandidates> systems = new ArrayList<>();
        for (String systemName : snapshot.involvedSystems()) {
            List<TestModuleEntity> rows = modules.findByOwner(businessLineCode, systemName).stream()
                    .filter(row -> TestModuleEntity.ENABLED.equals(row.getStatus())).toList();
            List<Long> moduleIds = rows.stream().map(TestModuleEntity::getId).toList();
            Map<Long, Long> totals = moduleIds.isEmpty() ? Map.of() : byId(cases.countActiveByModuleIds(moduleIds));
            Map<Long, Long> regressions = moduleIds.isEmpty() ? Map.of() : byId(cases.countRegressionByModuleIds(moduleIds));
            Map<Long, TestModuleEntity> byId = new HashMap<>();
            rows.forEach(row -> byId.put(row.getId(), row));
            List<TestCaseReuseResponse.ModuleCandidates> candidates = new ArrayList<>();
            for (TestModuleEntity row : rows) {
                candidates.add(new TestCaseReuseResponse.ModuleCandidates(row.getId(), row.getParentId(), row.getPath(),
                        row.getModuleName(), modulePath(row.getId(), byId), totals.getOrDefault(row.getId(), 0L),
                        regressions.getOrDefault(row.getId(), 0L)));
            }
            systems.add(new TestCaseReuseResponse.SystemCandidates(systemName,
                    cases.countActiveAtSystemLevel(businessLineCode, systemName), candidates));
        }
        return new TestCaseReuseResponse(intakeId, businessLineCode,
                cases.countActiveAtSystemLevel(businessLineCode, ""), systems);
    }

    /** 某个需求下挂着的全部用例（新写和复用），给「测试」页签和轮次用。 */
    @Transactional(readOnly = true)
    public List<TestCaseEntity> findByIntake(Long intakeId) {
        return cases.findByIntakeId(intakeId);
    }

    /** 用例库左树每个节点的数字：直接挂在该节点下的在用用例数。键是「业务线::系统」，系统为空表示业务线级。 */
    @Transactional(readOnly = true)
    public Map<String, Long> leafCounts(String businessLineCode) {
        requireText(businessLineCode, "请选择业务线");
        Map<String, Long> counts = new HashMap<>();
        for (NameCount count : cases.countActiveAtLeafLevel(businessLineCode)) {
            counts.put(businessLineCode + "::" + (count.getName() == null ? "" : count.getName()),
                    count.getTotal() == null ? 0L : count.getTotal());
        }
        return counts;
    }

    // ---- 增改 ----

    @Transactional
    public TestCaseResponse create(TestCaseForm form, String operator) {
        permissions.requireActiveUser(operator);
        Owner owner = resolveOwner(form.businessLineCode(), form.systemName(), form.moduleId());
        TestCaseDraft draft = new TestCaseDraft(owner.businessLineCode(), owner.systemName(), owner.moduleId(),
                form.title(), form.preconditions(), form.steps(), form.expectedResult(), form.dataRequirements(),
                TestCaseStateRules.normalizePriority(form.priority(), "P1"),
                TestCaseStateRules.normalizeType(form.caseType(), TestCaseEntity.CASE_TYPES.get(0)),
                TestCaseEntity.DRAFT, TestCaseEntity.SOURCE_MANUAL, null,
                form.ownerUserName() == null || form.ownerUserName().isBlank() ? operator : form.ownerUserName().trim());
        TestCaseEntity entity = insertDraft(draft, operator);
        return detail(entity.getId());
    }

    @Transactional
    public TestCaseResponse update(Long id, TestCaseUpdateRequest request, String operator) {
        permissions.requireActiveUser(operator);
        TestCaseEntity existing = requireCase(id);
        if (!TestCaseStateRules.contentEditable(existing.getStatus())) {
            throw new IllegalArgumentException("已废弃的用例不能再修改，要改先把状态改回草稿");
        }
        TestCaseForm form = request.form();
        Owner owner = resolveOwner(form.businessLineCode(), form.systemName(), form.moduleId());
        TestCaseDraft draft = new TestCaseDraft(owner.businessLineCode(), owner.systemName(), owner.moduleId(),
                form.title(), form.preconditions(), form.steps(), form.expectedResult(), form.dataRequirements(),
                TestCaseStateRules.normalizePriority(form.priority(), existing.getPriority()),
                TestCaseStateRules.normalizeType(form.caseType(), existing.getCaseType()),
                existing.getStatus(), existing.getSource(), existing.getOrigin(),
                form.ownerUserName() == null || form.ownerUserName().isBlank()
                        ? existing.getOwnerUserName() : form.ownerUserName().trim());
        List<TestCaseHistoryResponse.FieldChange> changes = diff(existing, draft);
        if (changes.isEmpty()) {
            return detail(id);
        }
        if (TestCaseEntity.REVIEWED.equals(existing.getStatus())) {
            changes.add(new TestCaseHistoryResponse.FieldChange("status", "状态",
                    TestCaseEntity.statusLabel(TestCaseEntity.REVIEWED), TestCaseEntity.statusLabel(TestCaseEntity.DRAFT)));
            draft = new TestCaseDraft(draft.businessLineCode(), draft.systemName(), draft.moduleId(), draft.title(),
                    draft.preconditions(), draft.steps(), draft.expectedResult(), draft.dataRequirements(), draft.priority(),
                    draft.caseType(), TestCaseEntity.DRAFT, draft.source(), draft.origin(), draft.ownerUserName());
        }
        TestCaseEntity entity = copy(draft, operator);
        entity.setId(id);
        entity.setCaseNo(existing.getCaseNo());
        entity.setCreatedBy(existing.getCreatedBy());
        entity.setCreatedAt(existing.getCreatedAt());
        entity.setVersion(request.expectedVersion());
        if (cases.update(entity) != 1) {
            throw new IllegalArgumentException(STALE);
        }
        recordHistory(id, TestCaseHistoryEntity.ACTION_UPDATE, "修改用例：" + names(changes), changes, operator);
        return detail(id);
    }

    @Transactional
    public TestCaseResponse changeStatus(Long id, String status, Long expectedVersion, String operator) {
        permissions.requireActiveUser(operator);
        TestCaseEntity existing = requireCase(id);
        String target = TestCaseStateRules.normalizeStatus(status);
        if (target.equals(existing.getStatus())) {
            return detail(id);
        }
        if (!TestCaseStateRules.canTransit(existing.getStatus(), target)) {
            throw new IllegalArgumentException("用例不能从「" + TestCaseEntity.statusLabel(existing.getStatus())
                    + "」直接变成「" + TestCaseEntity.statusLabel(target) + "」");
        }
        if (cases.updateStatus(id, target, operator, expectedVersion) != 1) {
            throw new IllegalArgumentException(STALE);
        }
        recordHistory(id, TestCaseHistoryEntity.ACTION_STATUS,
                "状态：" + TestCaseEntity.statusLabel(existing.getStatus()) + " → " + TestCaseEntity.statusLabel(target),
                List.of(new TestCaseHistoryResponse.FieldChange("status", "状态", TestCaseEntity.statusLabel(existing.getStatus()),
                        TestCaseEntity.statusLabel(target))), operator);
        return detail(id);
    }

    /** 评审结束时批量流转状态并逐条记修改记录。 */
    @Transactional
    public int changeStatusBatch(List<Long> ids, String status, String operator) {
        int changed = cases.updateStatusBatch(ids, status, operator);
        for (Long id : ids) {
            recordHistory(id, TestCaseHistoryEntity.ACTION_REVIEW, "评审结束，状态改为「" + TestCaseEntity.statusLabel(status) + "」",
                    List.of(new TestCaseHistoryResponse.FieldChange("status", "状态", null, TestCaseEntity.statusLabel(status))), operator);
        }
        return changed;
    }

    // ---- 挂需求 ----

    @Transactional
    public TestCaseResponse link(Long id, TestCaseLinkRequest request, String operator) {
        permissions.requireActiveUser(operator);
        linkOne(requireCase(id), request.intakeId(), TestCaseStateRules.normalizeLinkType(request.linkType()), operator, true);
        return detail(id);
    }

    @Transactional
    public TestCaseResponse unlink(Long id, Long intakeId, String operator) {
        permissions.requireActiveUser(operator);
        requireCase(id);
        if (links.delete(id, intakeId) == 0) {
            throw new IllegalArgumentException("这条用例没有挂在这个需求上");
        }
        recordHistory(id, TestCaseHistoryEntity.ACTION_UPDATE, "解除需求关联：#" + intakeId,
                List.of(new TestCaseHistoryResponse.FieldChange("intakes", "关联需求", String.valueOf(intakeId), null)), operator);
        return detail(id);
    }

    /** 「按系统复用」勾选后批量挂到需求上，返回这次新挂上的条数；已经挂过的跳过。 */
    @Transactional
    public int linkBatch(TestCaseBatchLinkRequest request, String operator) {
        permissions.requireActiveUser(operator);
        String linkType = TestCaseStateRules.normalizeLinkType(request.linkType());
        requireIntake(request.intakeId());
        Set<Long> existing = new LinkedHashSet<>(links.findLinkedCaseIds(request.intakeId(), request.caseIds()));
        int linked = 0;
        for (Long caseId : new LinkedHashSet<>(request.caseIds())) {
            if (existing.contains(caseId)) {
                continue;
            }
            linkOne(requireCase(caseId), request.intakeId(), linkType, operator, false);
            linked++;
        }
        return linked;
    }

    // ---- Excel ----

    @Transactional
    public TestCaseImportResult importExcel(InputStream in, String businessLineCode, String systemName, Long moduleId,
                                            String operator) {
        permissions.requireActiveUser(operator);
        Owner owner = resolveOwner(businessLineCode, systemName, moduleId);
        List<TestCaseExcelService.ImportRow> rows;
        try {
            rows = excel.read(in);
        } catch (IOException ex) {
            throw new IllegalArgumentException("读不了这个文件，请用 .xlsx 格式的导入模板");
        }
        if (rows.size() > MAX_IMPORT_ROWS) {
            throw new IllegalArgumentException("一次最多导入 " + MAX_IMPORT_ROWS + " 条用例");
        }
        int success = 0;
        List<TestCaseImportResult.Failure> failures = new ArrayList<>();
        for (TestCaseExcelService.ImportRow row : rows) {
            try {
                insertDraft(draftOf(row, owner, operator), operator).getId();
                success++;
            } catch (IllegalArgumentException ex) {
                failures.add(new TestCaseImportResult.Failure(row.row(), ex.getMessage()));
            }
        }
        return new TestCaseImportResult(success, failures.size(), failures);
    }

    @Transactional(readOnly = true)
    public byte[] export(TestCaseFilter filter) throws IOException {
        requireText(filter.businessLineCode(), "请选择业务线");
        return excel.write(toResponses(cases.findPage(filter.unpaged(MAX_IMPORT_ROWS))));
    }

    public byte[] template() throws IOException {
        return excel.template();
    }

    // ---- 给评审、生成、桥接用的入口 ----

    public TestCaseEntity requireCase(Long id) {
        TestCaseEntity entity = cases.findById(id);
        if (entity == null) {
            throw new IllegalArgumentException("用例不存在：" + id);
        }
        return entity;
    }

    /** 按内部数据建一条用例：规范化、取号、落库、记修改记录。导入、TestHub 桥接、AI 生成确认都走这里。 */
    @Transactional
    public TestCaseEntity createDraft(TestCaseDraft draft, String operator) {
        Owner owner = resolveOwner(draft.businessLineCode(), draft.systemName(), draft.moduleId());
        return insertDraft(new TestCaseDraft(owner.businessLineCode(), owner.systemName(), owner.moduleId(),
                draft.title(), draft.preconditions(), draft.steps(), draft.expectedResult(), draft.dataRequirements(),
                draft.priority(), draft.caseType(), draft.status(), draft.source(), draft.origin(), draft.ownerUserName()), operator);
    }

    /** 挂到需求上，已经挂过的不动。生成确认和桥接导入用。 */
    @Transactional
    public void linkQuietly(Long caseId, Long intakeId, String linkType, String operator) {
        TestCaseEntity entity = requireCase(caseId);
        if (links.find(caseId, intakeId) == null) {
            linkOne(entity, intakeId, TestCaseStateRules.normalizeLinkType(linkType), operator, false);
        }
    }

    /** 桥接导入前先核对归属（业务线、系统、模块）能不能用：不能用直接抛错，免得白跑一趟远端。 */
    public void requireOwner(String businessLineCode, String systemName, Long moduleId) {
        resolveOwner(businessLineCode, systemName, moduleId);
    }

    @Transactional
    public void recordHistory(Long caseId, String actionType, String summary,
                              List<TestCaseHistoryResponse.FieldChange> changes, String operator) {
        TestCaseHistoryEntity entity = new TestCaseHistoryEntity();
        entity.setCaseId(caseId);
        entity.setActionType(actionType);
        entity.setChangeSummary(summary.length() > 500 ? summary.substring(0, 500) : summary);
        try {
            entity.setDetailJson(objectMapper.writeValueAsString(changes));
        } catch (JacksonException ex) {
            throw new IllegalStateException("用例修改记录序列化失败", ex);
        }
        entity.setOperatorUserName(operator);
        histories.insert(entity);
    }

    /** 模块级用例的显示路径「模块 / 子模块」。 */
    public String modulePath(Long moduleId) {
        return moduleId == null || moduleId == 0 ? null : modulePath(moduleId, new HashMap<>());
    }

    public List<TestCaseStep> stepsOf(TestCaseEntity entity) {
        return readSteps(entity.getStepsJson());
    }

    public TestCaseResponse toResponse(TestCaseEntity entity) {
        return toResponse(entity, modulePath(entity.getModuleId()), List.of());
    }

    // ---- 内部 ----

    private TestCaseEntity insertDraft(TestCaseDraft draft, String operator) {
        TestCaseEntity entity = copy(draft, operator);
        entity.setCaseNo(nextCaseNo());
        entity.setCreatedBy(operator);
        if (entity.getCreatedAt() == null) {
            entity.setCreatedAt(LocalDateTime.now());
        }
        cases.insert(entity);
        recordHistory(entity.getId(), TestCaseEntity.SOURCE_MANUAL.equals(draft.source())
                ? TestCaseHistoryEntity.ACTION_CREATE : TestCaseHistoryEntity.ACTION_IMPORT, "新建用例", List.of(), operator);
        return entity;
    }

    private TestCaseEntity copy(TestCaseDraft draft, String operator) {
        List<TestCaseStep> steps = normalizeSteps(draft.steps());
        String title = requireText(draft.title(), "请填写用例标题");
        if (title.length() > 300) {
            throw new IllegalArgumentException("用例标题最多 300 字");
        }
        TestCaseEntity entity = new TestCaseEntity();
        entity.setBusinessLineCode(draft.businessLineCode());
        entity.setSystemName(draft.systemName());
        entity.setModuleId(draft.moduleId() == null ? 0L : draft.moduleId());
        entity.setTitle(title);
        entity.setPreconditions(blankToNull(draft.preconditions()));
        entity.setStepsJson(writeSteps(steps));
        entity.setExpectedResult(blankToNull(draft.expectedResult()));
        entity.setDataRequirements(blankToNull(draft.dataRequirements()));
        entity.setPriority(draft.priority());
        entity.setCaseType(draft.caseType());
        entity.setStatus(draft.status() == null ? TestCaseEntity.DRAFT : draft.status());
        entity.setSource(draft.source() == null ? TestCaseEntity.SOURCE_MANUAL : draft.source());
        entity.setOrigin(blankToNull(draft.origin()));
        entity.setOwnerUserName(draft.ownerUserName() == null || draft.ownerUserName().isBlank()
                ? operator : draft.ownerUserName());
        entity.setUpdatedBy(operator);
        entity.setUpdatedAt(LocalDateTime.now());
        entity.setVersion(0L);
        return entity;
    }

    private TestCaseDraft draftOf(TestCaseExcelService.ImportRow row, Owner owner, String operator) {
        List<String> actions = TestCaseExcelService.splitSteps(row.cell(TestCaseExcelService.STEPS));
        List<String> expected = TestCaseExcelService.splitStepExpected(row.cell(TestCaseExcelService.STEP_EXPECTED), actions.size());
        List<TestCaseStep> steps = new ArrayList<>();
        for (int index = 0; index < actions.size(); index++) {
            steps.add(new TestCaseStep(index + 1, actions.get(index), expected.get(index)));
        }
        return new TestCaseDraft(owner.businessLineCode(), owner.systemName(), owner.moduleId(), row.cell(TestCaseExcelService.TITLE),
                row.cell(TestCaseExcelService.PRECONDITIONS), steps, row.cell(TestCaseExcelService.EXPECTED), null,
                TestCaseStateRules.normalizePriority(row.cell(TestCaseExcelService.PRIORITY), "P1"),
                TestCaseStateRules.normalizeType(row.cell(TestCaseExcelService.TYPE), TestCaseEntity.CASE_TYPES.get(0)),
                TestCaseEntity.DRAFT, TestCaseEntity.SOURCE_IMPORT, null, operator);
    }

    private void linkOne(TestCaseEntity entity, Long intakeId, String linkType, String operator, boolean rejectDuplicate) {
        if (entity.deprecated()) {
            throw new IllegalArgumentException("已废弃的用例不能再挂到需求上");
        }
        requireIntake(intakeId);
        if (links.find(entity.getId(), intakeId) != null) {
            if (rejectDuplicate) {
                throw new IllegalArgumentException("这条用例已经挂在这个需求上");
            }
            return;
        }
        TestCaseLinkRow row = new TestCaseLinkRow();
        row.setCaseId(entity.getId());
        row.setIntakeId(intakeId);
        row.setLinkType(linkType);
        row.setCreatedBy(operator);
        links.insert(row);
        recordHistory(entity.getId(), TestCaseHistoryEntity.ACTION_UPDATE,
                "关联需求 #" + intakeId + "（" + (TestCaseEntity.LINK_REUSE.equals(linkType) ? "复用" : "新写") + "）",
                List.of(new TestCaseHistoryResponse.FieldChange("intakes", "关联需求", null, String.valueOf(intakeId))), operator);
    }

    private Owner resolveOwner(String businessLineCode, String systemName, Long moduleId) {
        if (moduleId != null && moduleId > 0) {
            TestModuleEntity module = modules.findById(moduleId);
            if (module == null) {
                throw new IllegalArgumentException("所属模块不存在：" + moduleId);
            }
            if (!TestModuleEntity.ENABLED.equals(module.getStatus())) {
                throw new IllegalArgumentException("所属模块「" + module.getModuleName() + "」已停用");
            }
            return new Owner(module.getBusinessLineCode(), module.getSystemName(), module.getId());
        }
        requireText(businessLineCode, "请选择业务线");
        BusinessLineEntity line = lines.findByCode(businessLineCode);
        if (line == null || Boolean.FALSE.equals(line.getEnabled())) {
            throw new IllegalArgumentException("业务线不存在或已停用：" + businessLineCode);
        }
        String system = systemName == null ? "" : systemName.trim();
        if (system.length() > 128) {
            throw new IllegalArgumentException("系统名最多 128 字");
        }
        return new Owner(businessLineCode, system, 0L);
    }

    private IntakeRecordEntity requireIntake(Long intakeId) {
        IntakeRecordEntity intake = intakes.findById(intakeId);
        if (intake == null) {
            throw new IllegalArgumentException("需求不存在：" + intakeId);
        }
        return intake;
    }

    private List<TestCaseHistoryResponse.FieldChange> diff(TestCaseEntity existing, TestCaseDraft draft) {
        List<TestCaseHistoryResponse.FieldChange> changes = new ArrayList<>();
        addChange(changes, "title", existing.getTitle(), requireText(draft.title(), "请填写用例标题"));
        addChange(changes, "preconditions", existing.getPreconditions(), blankToNull(draft.preconditions()));
        addChange(changes, "steps", stepsLabel(readSteps(existing.getStepsJson())), stepsLabel(normalizeSteps(draft.steps())));
        addChange(changes, "expectedResult", existing.getExpectedResult(), blankToNull(draft.expectedResult()));
        addChange(changes, "dataRequirements", existing.getDataRequirements(), blankToNull(draft.dataRequirements()));
        addChange(changes, "priority", TestCaseEntity.priorityLabel(existing.getPriority()), TestCaseEntity.priorityLabel(draft.priority()));
        addChange(changes, "caseType", TestCaseEntity.typeLabel(existing.getCaseType()), TestCaseEntity.typeLabel(draft.caseType()));
        addChange(changes, "systemName", existing.getSystemName(), draft.systemName() == null ? "" : draft.systemName());
        addChange(changes, "moduleId", existing.getModuleId() == null ? 0L : existing.getModuleId(),
                draft.moduleId() == null ? 0L : draft.moduleId());
        addChange(changes, "ownerUserName", existing.getOwnerUserName(), draft.ownerUserName());
        return changes;
    }

    private static void addChange(List<TestCaseHistoryResponse.FieldChange> changes, String field, Object before, Object after) {
        if (!Objects.equals(before == null ? "" : before, after == null ? "" : after)) {
            changes.add(new TestCaseHistoryResponse.FieldChange(field,
                    TestCaseHistoryResponse.FIELD_LABELS.getOrDefault(field, field), before, after));
        }
    }

    private static String stepsLabel(List<TestCaseStep> steps) {
        return steps.size() + " 步";
    }

    private static String names(List<TestCaseHistoryResponse.FieldChange> changes) {
        List<String> names = new ArrayList<>();
        for (TestCaseHistoryResponse.FieldChange change : changes) {
            names.add(change.label());
        }
        return String.join("、", names);
    }

    private List<TestCaseStep> normalizeSteps(List<TestCaseStep> steps) {
        if (steps == null || steps.isEmpty()) {
            throw new IllegalArgumentException("操作步骤至少要有一步");
        }
        if (steps.size() > 20) {
            throw new IllegalArgumentException("操作步骤最多 20 步");
        }
        List<TestCaseStep> normalized = new ArrayList<>();
        int index = 0;
        for (TestCaseStep step : steps) {
            String action = step == null ? "" : step.action() == null ? "" : step.action().trim();
            if (action.isEmpty()) {
                throw new IllegalArgumentException("第 " + (index + 1) + " 步没有写操作内容");
            }
            if (action.length() > 1000) {
                throw new IllegalArgumentException("第 " + (index + 1) + " 步的操作内容超过 1000 字");
            }
            String expected = step.expected() == null ? "" : step.expected().trim();
            if (expected.length() > 1000) {
                throw new IllegalArgumentException("第 " + (index + 1) + " 步的预期超过 1000 字");
            }
            normalized.add(new TestCaseStep(++index, action, expected));
        }
        return normalized;
    }

    private String writeSteps(List<TestCaseStep> steps) {
        try {
            return objectMapper.writeValueAsString(steps);
        } catch (JacksonException ex) {
            throw new IllegalStateException("操作步骤序列化失败", ex);
        }
    }

    private List<TestCaseStep> readSteps(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, STEP_LIST);
        } catch (JacksonException ex) {
            throw new IllegalStateException("操作步骤解析失败", ex);
        }
    }

    private List<TestCaseHistoryResponse.FieldChange> readChanges(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, CHANGE_LIST);
        } catch (JacksonException ex) {
            return List.of();
        }
    }

    private String nextCaseNo() {
        String period = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
        seqs.insertSeq(period);
        Integer last = seqs.lockSeq(period);
        int next = (last == null ? 0 : last) + 1;
        if (next > 9999) {
            throw new IllegalArgumentException("这个月的用例编号已经用到 9999，不能再新建");
        }
        seqs.updateSeq(period, next);
        return "TC" + period + String.format("%04d", next);
    }

    private List<TestCaseResponse> toResponses(List<TestCaseEntity> entities) {
        Map<Long, String> paths = new HashMap<>();
        List<TestCaseResponse> result = new ArrayList<>();
        for (TestCaseEntity entity : entities) {
            String path = entity.getModuleId() == null || entity.getModuleId() == 0 ? null
                    : paths.computeIfAbsent(entity.getModuleId(), this::modulePath);
            result.add(toResponse(entity, path, List.of()));
        }
        return result;
    }

    private String modulePath(Long moduleId, Map<Long, TestModuleEntity> cache) {
        List<String> names = new ArrayList<>();
        TestModuleEntity current = cache.computeIfAbsent(moduleId, modules::findById);
        int guard = 0;
        while (current != null && guard++ <= TestModuleEntity.MAX_DEPTH) {
            names.add(0, current.getModuleName());
            if (current.getParentId() == null || current.getParentId() == 0) {
                break;
            }
            current = cache.computeIfAbsent(current.getParentId(), modules::findById);
        }
        return String.join(" / ", names);
    }

    private TestCaseResponse toResponse(TestCaseEntity entity, String modulePath,
                                        List<TestCaseResponse.LinkedIntake> linked) {
        return new TestCaseResponse(entity.getId(), entity.getCaseNo(), entity.getBusinessLineCode(),
                entity.getSystemName(), entity.getModuleId(), modulePath, entity.getTitle(), entity.getPreconditions(),
                readSteps(entity.getStepsJson()), entity.getExpectedResult(), entity.getDataRequirements(),
                entity.getPriority(), entity.getCaseType(), entity.getStatus(), entity.getSource(), entity.getOrigin(),
                entity.getOwnerUserName(), linked, entity.getVersion(), entity.getCreatedBy(), entity.getCreatedAt(),
                entity.getUpdatedBy(), entity.getUpdatedAt());
    }

    private static Map<Long, Long> byId(List<IdCount> counts) {
        Map<Long, Long> result = new HashMap<>();
        if (counts == null) {
            return result;
        }
        for (IdCount count : counts) {
            if (count.getId() != null && count.getTotal() != null) {
                result.put(count.getId(), count.getTotal());
            }
        }
        return result;
    }

    private static String requireText(String value, String message) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException(message);
        }
        return normalized;
    }

    private static String blankToNull(String value) {
        String normalized = value == null ? "" : value.trim();
        return normalized.isEmpty() ? null : normalized;
    }
}
