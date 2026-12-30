package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.DevelopmentAnalysisMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.project.ProjectInvolvedSystemMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestModuleMapper;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.project.ProjectInvolvedSystemEntity;
import cn.aslight.workhub.model.test.IdCount;
import cn.aslight.workhub.model.test.TestModuleCreateRequest;
import cn.aslight.workhub.model.test.TestModuleEntity;
import cn.aslight.workhub.model.test.TestModuleImportResult;
import cn.aslight.workhub.model.test.TestModuleMoveRequest;
import cn.aslight.workhub.model.test.TestModuleResponse;
import cn.aslight.workhub.model.test.TestModuleUpdateRequest;
import cn.aslight.workhub.service.auth.PermissionContextService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 测试模块树（REQ-e28a2785，Design 3.3、3.4）。
 *
 * <p>模块树按「业务线 + 系统」各一棵，最多四层。节点上的 {@code path} 只含祖先：
 * 顶层是 {@code /}，顶层节点 5 的下级是 {@code /5/}。</p>
 *
 * <p>不删除，只停用。停用前要求它下面没有启用的下级，也没有直接挂在它下面的在用用例。</p>
 */
@Service
public class TestModuleService {
    private static final String ROOT_PATH = "/";
    private static final String NAME_CONFLICT = "同一级下已经有叫「%s」的模块";
    private static final String STALE = "这个模块刚被别人改过，请刷新后重试";

    private final TestModuleMapper modules;
    private final TestCaseMapper cases;
    private final ProjectInvolvedSystemMapper involvedSystems;
    private final IntakeMapper intakes;
    private final DevelopmentAnalysisMapper analyses;
    private final BusinessLineMapper lines;
    private final ObjectMapper objectMapper;
    private final PermissionContextService permissions;

    public TestModuleService(TestModuleMapper modules, TestCaseMapper cases,
                             ProjectInvolvedSystemMapper involvedSystems, IntakeMapper intakes,
                             DevelopmentAnalysisMapper analyses, BusinessLineMapper lines,
                             ObjectMapper objectMapper, PermissionContextService permissions) {
        this.modules = modules;
        this.cases = cases;
        this.involvedSystems = involvedSystems;
        this.intakes = intakes;
        this.analyses = analyses;
        this.lines = lines;
        this.objectMapper = objectMapper;
        this.permissions = permissions;
    }

    /** 整棵树。默认只返回启用的节点；维护时要找回停用的节点就带上 {@code includeDisabled}。 */
    @Transactional(readOnly = true)
    public List<TestModuleResponse> tree(String businessLineCode, String systemName, boolean includeDisabled) {
        List<TestModuleEntity> rows = systemName == null || systemName.isBlank()
                ? modules.findByBusinessLineCode(businessLineCode)
                : modules.findByOwner(businessLineCode, systemName.trim());
        List<TestModuleEntity> visible = includeDisabled ? rows
                : rows.stream().filter(row -> TestModuleEntity.ENABLED.equals(row.getStatus())).toList();
        Map<Long, Long> counts = caseCounts(visible);
        List<TestModuleResponse> nodes = new ArrayList<>();
        for (TestModuleEntity row : visible) {
            nodes.add(TestModuleResponse.leaf(row.getId(), row.getBusinessLineCode(), row.getSystemName(),
                    row.getParentId(), row.getModuleName(), row.getPath(), row.getDepth(), row.getSortOrder(),
                    row.getStatus(), counts.getOrDefault(row.getId(), 0L), row.getVersion(),
                    row.getCreatedAt(), row.getUpdatedAt()));
        }
        return TestModuleResponse.nest(nodes, TestModuleEntity.ROOT_PARENT_ID);
    }

    /** 某个业务线下可以作为用例归属的系统：涉及系统目录里的、建过模块的、直接挂过用例的，合并去重。 */
    @Transactional(readOnly = true)
    public List<String> systems(String businessLineCode) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        for (ProjectInvolvedSystemEntity system : involvedSystems.findSelectableByBusinessLineCode(businessLineCode)) {
            if (system.getSystemName() != null && !system.getSystemName().isBlank()) {
                names.add(system.getSystemName().trim());
            }
        }
        names.addAll(modules.findSystemNames(businessLineCode));
        names.addAll(cases.findSystemNames(businessLineCode));
        return new ArrayList<>(names);
    }

    @Transactional
    public TestModuleResponse create(TestModuleCreateRequest request, String operator) {
        permissions.requireActiveUser(operator);
        requireEnabledBusinessLine(request.businessLineCode());
        String systemName = requireText(request.systemName(), "请选择系统");
        String moduleName = requireText(request.moduleName(), "请填写模块名称");
        long parentId = request.parentId() == null ? TestModuleEntity.ROOT_PARENT_ID : request.parentId();
        TestModuleEntity parent = resolveParent(parentId, request.businessLineCode(), systemName);
        requireNoEnabledSibling(request.businessLineCode(), systemName, parentId, moduleName, null);

        TestModuleEntity entity = new TestModuleEntity();
        entity.setBusinessLineCode(request.businessLineCode());
        entity.setSystemName(systemName);
        entity.setParentId(parentId);
        entity.setModuleName(moduleName);
        entity.setPath(parentPath(parent));
        entity.setDepth(parent == null ? 1 : parent.getDepth() + 1);
        entity.setSortOrder((int) modules.countEnabledChildren(parentId));
        entity.setStatus(TestModuleEntity.ENABLED);
        entity.setCreatedBy(operator);
        modules.insert(entity);
        // 版本号由数据库默认成 0，插入后不会回填到对象里，这里补上供返回
        entity.setVersion(0L);
        return toResponse(entity, 0L);
    }

    @Transactional
    public TestModuleResponse rename(Long id, TestModuleUpdateRequest request, String operator) {
        permissions.requireActiveUser(operator);
        TestModuleEntity entity = requireModule(id);
        String moduleName = requireText(request.moduleName(), "请填写模块名称");
        requireNoEnabledSibling(entity.getBusinessLineCode(), entity.getSystemName(), entity.getParentId(), moduleName, id);
        int sortOrder = request.sortOrder() == null ? entity.getSortOrder() : request.sortOrder();
        if (modules.rename(id, moduleName, sortOrder, request.expectedVersion()) != 1) {
            throw new IllegalArgumentException(STALE);
        }
        return toResponse(requireModule(id), directCaseCount(id));
    }

    /** 移到另一个父节点下。自己连同全部下级一起改路径和层级；移动后最深不能超过四层。 */
    @Transactional
    public TestModuleResponse move(Long id, TestModuleMoveRequest request, String operator) {
        permissions.requireActiveUser(operator);
        TestModuleEntity entity = requireModule(id);
        long newParentId = request.parentId();
        TestModuleEntity newParent = resolveParent(newParentId, entity.getBusinessLineCode(), entity.getSystemName());
        String selfPrefix = selfPrefix(entity);
        if (newParent != null && (newParent.getId().equals(id) || (newParent.getPath()).startsWith(selfPrefix))) {
            throw new IllegalArgumentException("不能移到它自己或它的下级下面");
        }
        int newDepth = newParent == null ? 1 : newParent.getDepth() + 1;
        int depthDelta = newDepth - entity.getDepth();
        List<TestModuleEntity> descendants = modules.findDescendants(entity.getBusinessLineCode(),
                entity.getSystemName(), selfPrefix);
        int deepest = entity.getDepth();
        for (TestModuleEntity descendant : descendants) {
            deepest = Math.max(deepest, descendant.getDepth());
        }
        if (deepest + depthDelta > TestModuleEntity.MAX_DEPTH) {
            throw new IllegalArgumentException("移动后会超过 " + TestModuleEntity.MAX_DEPTH + " 层");
        }
        if (TestModuleEntity.ENABLED.equals(entity.getStatus())) {
            requireNoEnabledSibling(entity.getBusinessLineCode(), entity.getSystemName(), newParentId,
                    entity.getModuleName(), id);
        }
        String newPath = parentPath(newParent);
        if (modules.move(id, newParentId, newPath, newDepth, request.expectedVersion()) != 1) {
            throw new IllegalArgumentException(STALE);
        }
        modules.shiftDescendants(entity.getBusinessLineCode(), entity.getSystemName(), selfPrefix,
                selfPrefix(newPath, id), depthDelta);
        return toResponse(requireModule(id), directCaseCount(id));
    }

    @Transactional
    public TestModuleResponse disable(Long id, long expectedVersion, String operator) {
        permissions.requireActiveUser(operator);
        TestModuleEntity entity = requireModule(id);
        if (!TestModuleEntity.ENABLED.equals(entity.getStatus())) {
            throw new IllegalArgumentException("这个模块已经是停用状态");
        }
        long children = modules.countEnabledChildren(id);
        if (children > 0) {
            throw new IllegalArgumentException("它下面还有 " + children + " 个启用中的下级模块，先停用它们");
        }
        long caseCount = directCaseCount(id);
        if (caseCount > 0) {
            throw new IllegalArgumentException("它下面还有 " + caseCount + " 条在用的用例，先把用例移走");
        }
        if (modules.updateStatus(id, TestModuleEntity.DISABLED, expectedVersion) != 1) {
            throw new IllegalArgumentException(STALE);
        }
        return toResponse(requireModule(id), 0L);
    }

    @Transactional
    public TestModuleResponse enable(Long id, long expectedVersion, String operator) {
        permissions.requireActiveUser(operator);
        TestModuleEntity entity = requireModule(id);
        if (TestModuleEntity.ENABLED.equals(entity.getStatus())) {
            throw new IllegalArgumentException("这个模块已经是启用状态");
        }
        if (!Objects.equals(entity.getParentId(), TestModuleEntity.ROOT_PARENT_ID)) {
            TestModuleEntity parent = modules.findById(entity.getParentId());
            if (parent == null || !TestModuleEntity.ENABLED.equals(parent.getStatus())) {
                throw new IllegalArgumentException("先启用它的上级模块");
            }
        }
        requireNoEnabledSibling(entity.getBusinessLineCode(), entity.getSystemName(), entity.getParentId(),
                entity.getModuleName(), id);
        if (modules.updateStatus(id, TestModuleEntity.ENABLED, expectedVersion) != 1) {
            throw new IllegalArgumentException(STALE);
        }
        return toResponse(requireModule(id), 0L);
    }

    /**
     * 把需求研发任务里填的「模块」导入成各涉及系统的顶层模块。同名的启用模块跳过，不重复建。
     * 研发任务没填系统的不导（不知道该归到哪个系统）。
     */
    @Transactional
    public TestModuleImportResult importFromIntake(Long intakeId, String operator) {
        permissions.requireActiveUser(operator);
        TestIntakeContext.Snapshot snapshot = TestIntakeContext.load(intakes, analyses, objectMapper, intakeId);
        String businessLineCode = snapshot.intake().getBusinessLineCode();
        if (businessLineCode == null || businessLineCode.isBlank()) {
            throw new IllegalArgumentException("这个需求还没有业务线，不能导入模块");
        }
        requireEnabledBusinessLine(businessLineCode);
        Map<String, LinkedHashSet<String>> bySystem = new LinkedHashMap<>();
        for (TestIntakeContext.WorkItem item : snapshot.workItems()) {
            String moduleName = item.moduleName();
            if (moduleName.isEmpty() || moduleName.length() > 128) {
                continue;
            }
            for (String system : item.systemTags()) {
                String normalized = system == null ? "" : system.trim();
                if (!normalized.isEmpty()) {
                    bySystem.computeIfAbsent(normalized, key -> new LinkedHashSet<>()).add(moduleName);
                }
            }
        }
        List<TestModuleImportResult.Item> created = new ArrayList<>();
        List<TestModuleImportResult.Item> existing = new ArrayList<>();
        for (Map.Entry<String, LinkedHashSet<String>> entry : bySystem.entrySet()) {
            for (String moduleName : entry.getValue()) {
                List<TestModuleEntity> siblings = modules.findEnabledSiblingsByName(businessLineCode, entry.getKey(),
                        TestModuleEntity.ROOT_PARENT_ID, moduleName);
                if (!siblings.isEmpty()) {
                    existing.add(new TestModuleImportResult.Item(entry.getKey(), moduleName, siblings.get(0).getId()));
                    continue;
                }
                TestModuleCreateRequest request = new TestModuleCreateRequest(businessLineCode, entry.getKey(),
                        TestModuleEntity.ROOT_PARENT_ID, moduleName);
                created.add(new TestModuleImportResult.Item(entry.getKey(), moduleName, create(request, operator).id()));
            }
        }
        return new TestModuleImportResult(intakeId, snapshot.involvedSystems(), created, existing);
    }

    private Map<Long, Long> caseCounts(List<TestModuleEntity> rows) {
        Map<Long, Long> counts = new HashMap<>();
        List<Long> ids = rows.stream().map(TestModuleEntity::getId).filter(Objects::nonNull).toList();
        if (ids.isEmpty()) {
            return counts;
        }
        for (IdCount count : cases.countActiveByModuleIds(ids)) {
            counts.put(count.getId(), count.getTotal());
        }
        return counts;
    }

    private long directCaseCount(Long id) {
        List<IdCount> counts = cases.countActiveByModuleIds(List.of(id));
        return counts.isEmpty() || counts.get(0).getTotal() == null ? 0L : counts.get(0).getTotal();
    }

    private void requireNoEnabledSibling(String businessLineCode, String systemName, long parentId, String moduleName,
                                         Long excludeId) {
        for (TestModuleEntity sibling : modules.findEnabledSiblingsByName(businessLineCode, systemName, parentId, moduleName)) {
            if (excludeId == null || !Objects.equals(sibling.getId(), excludeId)) {
                throw new IllegalArgumentException(String.format(NAME_CONFLICT, moduleName));
            }
        }
    }

    /** 顶层返回 null；否则要求父模块在同一棵树里并且是启用的。 */
    private TestModuleEntity resolveParent(long parentId, String businessLineCode, String systemName) {
        if (parentId == TestModuleEntity.ROOT_PARENT_ID) {
            return null;
        }
        TestModuleEntity parent = modules.findById(parentId);
        if (parent == null) {
            throw new IllegalArgumentException("上级模块不存在：" + parentId);
        }
        if (!Objects.equals(parent.getBusinessLineCode(), businessLineCode)
                || !Objects.equals(parent.getSystemName(), systemName)) {
            throw new IllegalArgumentException("上级模块不在同一个业务线、同一个系统的模块树里");
        }
        if (!TestModuleEntity.ENABLED.equals(parent.getStatus())) {
            throw new IllegalArgumentException("上级模块已停用，先启用它");
        }
        if (parent.getDepth() >= TestModuleEntity.MAX_DEPTH) {
            throw new IllegalArgumentException("模块树最多 " + TestModuleEntity.MAX_DEPTH + " 层，这里不能再建下级");
        }
        return parent;
    }

    private TestModuleEntity requireModule(Long id) {
        TestModuleEntity entity = modules.findById(id);
        if (entity == null) {
            throw new IllegalArgumentException("模块不存在：" + id);
        }
        return entity;
    }

    private void requireEnabledBusinessLine(String businessLineCode) {
        if (businessLineCode == null || businessLineCode.isBlank()) {
            throw new IllegalArgumentException("请选择业务线");
        }
        BusinessLineEntity line = lines.findByCode(businessLineCode);
        if (line == null || Boolean.FALSE.equals(line.getEnabled())) {
            throw new IllegalArgumentException("业务线不存在或已停用：" + businessLineCode);
        }
    }

    private static String requireText(String value, String message) {
        String normalized = value == null ? "" : value.trim();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException(message);
        }
        return normalized;
    }

    private static String parentPath(TestModuleEntity parent) {
        return parent == null ? ROOT_PATH : selfPrefix(parent.getPath(), parent.getId());
    }

    private static String selfPrefix(TestModuleEntity entity) {
        return selfPrefix(entity.getPath(), entity.getId());
    }

    private static String selfPrefix(String parentPath, Long id) {
        return parentPath + id + "/";
    }

    private static TestModuleResponse toResponse(TestModuleEntity entity, long caseCount) {
        return TestModuleResponse.leaf(entity.getId(), entity.getBusinessLineCode(), entity.getSystemName(),
                entity.getParentId(), entity.getModuleName(), entity.getPath(), entity.getDepth(), entity.getSortOrder(),
                entity.getStatus(), caseCount, entity.getVersion() == null ? 0L : entity.getVersion(),
                entity.getCreatedAt(), entity.getUpdatedAt());
    }
}
