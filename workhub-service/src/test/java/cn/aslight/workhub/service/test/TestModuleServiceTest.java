package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.DevelopmentAnalysisMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.project.ProjectInvolvedSystemMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestModuleMapper;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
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
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-04：模块树的四层上限、同父同名、移动、停用启用、从研发任务导入。 */
class TestModuleServiceTest {
    private static final String LINE = "BL000001";
    private static final String SYSTEM = "saps";
    private static final String OPERATOR = "tester";

    private final TestModuleMapper modules = mock(TestModuleMapper.class);
    private final TestCaseMapper cases = mock(TestCaseMapper.class);
    private final ProjectInvolvedSystemMapper involvedSystems = mock(ProjectInvolvedSystemMapper.class);
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final DevelopmentAnalysisMapper analyses = mock(DevelopmentAnalysisMapper.class);
    private final BusinessLineMapper lines = mock(BusinessLineMapper.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final TestModuleService service = new TestModuleService(modules, cases, involvedSystems, intakes, analyses,
            lines, new ObjectMapper(), permissions);

    @Test
    void createBuildsPathFromAncestorsAndStopsAtFourLevels() {
        enableLine();
        assignIds();
        TestModuleEntity level3 = node(3L, 2L, "/1/2/", 3, TestModuleEntity.ENABLED);
        TestModuleEntity level4 = node(4L, 3L, "/1/2/3/", 4, TestModuleEntity.ENABLED);
        when(modules.findById(3L)).thenReturn(level3);
        when(modules.findById(4L)).thenReturn(level4);

        TestModuleResponse created = service.create(new TestModuleCreateRequest(LINE, SYSTEM, 3L, " 对账单 "), OPERATOR);

        ArgumentCaptor<TestModuleEntity> inserted = ArgumentCaptor.forClass(TestModuleEntity.class);
        verify(modules).insert(inserted.capture());
        assertEquals("对账单", inserted.getValue().getModuleName(), "名称两头的空白去掉");
        assertEquals("/1/2/3/", inserted.getValue().getPath(), "路径只含祖先：父节点的路径加父节点编号");
        assertEquals(4, inserted.getValue().getDepth());
        assertEquals(TestModuleEntity.ENABLED, inserted.getValue().getStatus());
        assertEquals(OPERATOR, inserted.getValue().getCreatedBy());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.create(new TestModuleCreateRequest(LINE, SYSTEM, 4L, "第五层"), OPERATOR));
        assertTrue(ex.getMessage().contains("最多 4 层"));
        verify(modules, times(1)).insert(any(TestModuleEntity.class));
    }

    @Test
    void createRejectsDuplicateEnabledSiblingAndForeignParent() {
        enableLine();
        TestModuleEntity top = node(1L, 0L, "/", 1, TestModuleEntity.ENABLED);
        when(modules.findById(1L)).thenReturn(top);
        when(modules.findEnabledSiblingsByName(LINE, SYSTEM, 1L, "对账单")).thenReturn(List.of(node(9L, 1L, "/1/", 2, TestModuleEntity.ENABLED)));

        IllegalArgumentException duplicate = assertThrows(IllegalArgumentException.class,
                () -> service.create(new TestModuleCreateRequest(LINE, SYSTEM, 1L, "对账单"), OPERATOR));
        assertTrue(duplicate.getMessage().contains("同一级下已经有叫「对账单」的模块"));

        // 父节点在另一棵树里（系统不同）
        when(modules.findEnabledSiblingsByName(LINE, SYSTEM, 1L, "还款管理")).thenReturn(List.of());
        TestModuleEntity foreign = node(2L, 0L, "/", 1, TestModuleEntity.ENABLED);
        foreign.setSystemName("xxt");
        when(modules.findById(2L)).thenReturn(foreign);
        IllegalArgumentException other = assertThrows(IllegalArgumentException.class,
                () -> service.create(new TestModuleCreateRequest(LINE, SYSTEM, 2L, "还款管理"), OPERATOR));
        assertTrue(other.getMessage().contains("不在同一个业务线"));
        verify(modules, never()).insert(any(TestModuleEntity.class));
    }

    @Test
    void moveRewritesSubtreePrefixAndRejectsOwnDescendantOrTooDeep() {
        TestModuleEntity node = node(5L, 1L, "/1/", 2, TestModuleEntity.ENABLED);
        node.setModuleName("对账单");
        when(modules.findById(5L)).thenReturn(node);
        TestModuleEntity newParent = node(20L, 0L, "/", 1, TestModuleEntity.ENABLED);
        when(modules.findById(20L)).thenReturn(newParent);
        when(modules.findDescendants(LINE, SYSTEM, "/1/5/")).thenReturn(List.of(
                node(6L, 5L, "/1/5/", 3, TestModuleEntity.ENABLED), node(7L, 6L, "/1/5/6/", 4, TestModuleEntity.ENABLED)));
        when(modules.findEnabledSiblingsByName(LINE, SYSTEM, 20L, "对账单")).thenReturn(List.of());
        when(modules.move(eq(5L), eq(20L), anyString(), anyInt(), anyLong())).thenReturn(1);

        service.move(5L, new TestModuleMoveRequest(20L, 0L), OPERATOR);

        verify(modules).move(5L, 20L, "/20/", 2, 0L);
        verify(modules).shiftDescendants(LINE, SYSTEM, "/1/5/", "/20/5/", 0);

        // 移到自己的下级下面
        TestModuleEntity descendant = node(6L, 5L, "/1/5/", 3, TestModuleEntity.ENABLED);
        when(modules.findById(6L)).thenReturn(descendant);
        IllegalArgumentException own = assertThrows(IllegalArgumentException.class,
                () -> service.move(5L, new TestModuleMoveRequest(6L, 0L), OPERATOR));
        assertTrue(own.getMessage().contains("不能移到它自己或它的下级下面"));

        // 下级里有第四层的节点：再往下一层就超了
        TestModuleEntity deepParent = node(30L, 20L, "/20/", 2, TestModuleEntity.ENABLED);
        when(modules.findById(30L)).thenReturn(deepParent);
        IllegalArgumentException deep = assertThrows(IllegalArgumentException.class,
                () -> service.move(5L, new TestModuleMoveRequest(30L, 0L), OPERATOR));
        assertTrue(deep.getMessage().contains("超过 4 层"));
        verify(modules, times(1)).shiftDescendants(anyString(), anyString(), anyString(), anyString(), anyInt());
    }

    @Test
    void staleVersionIsReportedInsteadOfOverwriting() {
        TestModuleEntity node = node(5L, 1L, "/1/", 2, TestModuleEntity.ENABLED);
        node.setModuleName("旧名");
        when(modules.findById(5L)).thenReturn(node);
        when(modules.rename(5L, "新名", 0, 7L)).thenReturn(0);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.rename(5L, new TestModuleUpdateRequest("新名", null, 7L), OPERATOR));
        assertTrue(ex.getMessage().contains("刚被别人改过"));
    }

    @Test
    void disableRequiresNoEnabledChildrenAndNoActiveCases() {
        TestModuleEntity node = node(5L, 0L, "/", 1, TestModuleEntity.ENABLED);
        when(modules.findById(5L)).thenReturn(node);
        when(modules.countEnabledChildren(5L)).thenReturn(2L);
        IllegalArgumentException children = assertThrows(IllegalArgumentException.class, () -> service.disable(5L, 0L, OPERATOR));
        assertTrue(children.getMessage().contains("2 个启用中的下级模块"));

        when(modules.countEnabledChildren(5L)).thenReturn(0L);
        when(cases.countActiveByModuleIds(List.of(5L))).thenReturn(List.of(idCount(5L, 3L)));
        IllegalArgumentException used = assertThrows(IllegalArgumentException.class, () -> service.disable(5L, 0L, OPERATOR));
        assertTrue(used.getMessage().contains("3 条在用的用例"));

        when(cases.countActiveByModuleIds(List.of(5L))).thenReturn(List.of());
        when(modules.updateStatus(5L, TestModuleEntity.DISABLED, 0L)).thenAnswer(invocation -> {
            node.setStatus(TestModuleEntity.DISABLED);
            return 1;
        });
        assertEquals(TestModuleEntity.DISABLED, service.disable(5L, 0L, OPERATOR).status());
    }

    @Test
    void enableRequiresEnabledParent() {
        TestModuleEntity node = node(5L, 1L, "/1/", 2, TestModuleEntity.DISABLED);
        node.setModuleName("对账单");
        when(modules.findById(5L)).thenReturn(node);
        when(modules.findById(1L)).thenReturn(node(1L, 0L, "/", 1, TestModuleEntity.DISABLED));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> service.enable(5L, 0L, OPERATOR));
        assertTrue(ex.getMessage().contains("先启用它的上级模块"));

        when(modules.findById(1L)).thenReturn(node(1L, 0L, "/", 1, TestModuleEntity.ENABLED));
        when(modules.findEnabledSiblingsByName(LINE, SYSTEM, 1L, "对账单")).thenReturn(List.of());
        when(modules.updateStatus(5L, TestModuleEntity.ENABLED, 0L)).thenReturn(1);
        service.enable(5L, 0L, OPERATOR);
        verify(modules).updateStatus(5L, TestModuleEntity.ENABLED, 0L);
    }

    @Test
    void importFromIntakeCreatesTopLevelModulesPerSystemAndSkipsExisting() {
        enableLine();
        assignIds();
        IntakeRecordEntity intake = new IntakeRecordEntity();
        intake.setId(303L);
        intake.setBusinessLineCode(LINE);
        when(intakes.findById(303L)).thenReturn(intake);
        DevelopmentAnalysisEntity analysis = new DevelopmentAnalysisEntity();
        analysis.setDraftJson("""
                {"status": "DRAFT", "workItems": [
                  {"title": "对账单出账", "moduleName": "对账单", "systemTags": ["saps", "xxt"]},
                  {"title": "还款计划", "moduleName": "还款管理", "systemTags": ["saps", "xxt"]},
                  {"title": "没填系统", "moduleName": "孤儿模块", "systemTags": []}
                ]}
                """);
        when(analyses.findLatestByIntakeId(303L)).thenReturn(analysis);
        // xxt 下已经有「对账单」
        when(modules.findEnabledSiblingsByName(LINE, "xxt", 0L, "对账单")).thenReturn(List.of(node(77L, 0L, "/", 1, TestModuleEntity.ENABLED)));

        TestModuleImportResult result = service.importFromIntake(303L, OPERATOR);

        assertEquals(List.of("saps", "xxt"), result.involvedSystems());
        assertEquals(List.of("saps/对账单", "saps/还款管理", "xxt/还款管理"),
                result.created().stream().map(item -> item.systemName() + "/" + item.moduleName()).toList(),
                "每个系统各建自己的顶层模块；没填系统的研发任务不导");
        assertEquals(List.of("xxt/对账单/77"), result.existing().stream()
                .map(item -> item.systemName() + "/" + item.moduleName() + "/" + item.moduleId()).toList());
        // xxt 下「对账单」已存在，所以 xxt 只新建了「还款管理」一条
        verify(modules, never()).findEnabledSiblingsByName(LINE, "xxt", 0L, "孤儿模块");
    }

    @Test
    void treeNestsByParentAndShowsOnlyDirectCaseCounts() {
        TestModuleEntity root = node(1L, 0L, "/", 1, TestModuleEntity.ENABLED);
        TestModuleEntity child = node(2L, 1L, "/1/", 2, TestModuleEntity.ENABLED);
        TestModuleEntity disabled = node(3L, 0L, "/", 1, TestModuleEntity.DISABLED);
        when(modules.findByOwner(LINE, SYSTEM)).thenReturn(List.of(root, child, disabled));
        when(cases.countActiveByModuleIds(List.of(1L, 2L))).thenReturn(List.of(idCount(2L, 4L)));

        List<TestModuleResponse> tree = service.tree(LINE, SYSTEM, false);

        assertEquals(1, tree.size(), "停用的节点默认不进树");
        assertEquals(1L, tree.get(0).id());
        assertEquals(0L, tree.get(0).caseCount(), "直接挂在根下的用例数，不含下级");
        assertEquals(1, tree.get(0).children().size());
        assertEquals(2L, tree.get(0).children().get(0).id());
        assertEquals(4L, tree.get(0).children().get(0).caseCount());

        assertEquals(2, service.tree(LINE, SYSTEM, true).size());
    }

    @Test
    void systemsMergesCatalogModulesAndCases() {
        ProjectInvolvedSystemEntity catalog = new ProjectInvolvedSystemEntity();
        catalog.setSystemName(" xxt ");
        when(involvedSystems.findSelectableByBusinessLineCode(LINE)).thenReturn(List.of(catalog));
        when(modules.findSystemNames(LINE)).thenReturn(List.of("saps", "xxt"));
        when(cases.findSystemNames(LINE)).thenReturn(List.of("xxt"));

        assertEquals(List.of("xxt", "saps"), service.systems(LINE));
    }

    private void enableLine() {
        BusinessLineEntity line = new BusinessLineEntity();
        line.setEnabled(Boolean.TRUE);
        when(lines.findByCode(LINE)).thenReturn(line);
    }

    /** 模拟自增主键：插入时从 100 开始编号。 */
    private void assignIds() {
        AtomicLong sequence = new AtomicLong(100);
        doAnswer(invocation -> {
            TestModuleEntity entity = invocation.getArgument(0);
            entity.setId(sequence.incrementAndGet());
            return 1;
        }).when(modules).insert(any(TestModuleEntity.class));
    }

    private static TestModuleEntity node(Long id, Long parentId, String path, int depth, String status) {
        TestModuleEntity entity = new TestModuleEntity();
        entity.setId(id);
        entity.setBusinessLineCode(LINE);
        entity.setSystemName(SYSTEM);
        entity.setParentId(parentId);
        entity.setModuleName("模块" + id);
        entity.setPath(path);
        entity.setDepth(depth);
        entity.setSortOrder(0);
        entity.setStatus(status);
        entity.setVersion(0L);
        return entity;
    }

    private static IdCount idCount(Long id, Long total) {
        IdCount count = new IdCount();
        count.setId(id);
        count.setTotal(total);
        return count;
    }
}
