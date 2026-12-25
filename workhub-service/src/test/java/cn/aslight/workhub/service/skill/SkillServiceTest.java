package cn.aslight.workhub.service.skill;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ai.AiUseCaseConfigMapper;
import cn.aslight.workhub.dao.skill.SkillMapper;
import cn.aslight.workhub.dao.skill.SkillRefMapper;
import cn.aslight.workhub.dao.skill.SkillVersionMapper;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.ai.AiUseCaseConfigEntity;
import cn.aslight.workhub.model.ai.AiUseCaseConfigRow;
import cn.aslight.workhub.model.skill.SkillEntity;
import cn.aslight.workhub.model.skill.SkillModels;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.auth.PermissionContextService;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-12：技能中心的权限、版本、发布、复制、引用规则（Design 3.4）。 */
class SkillServiceTest {
    private static final String TESTER = "tester";
    private static final String OTHER = "other";

    private final SkillMapper skills = mock(SkillMapper.class);
    private final SkillVersionMapper versions = mock(SkillVersionMapper.class);
    private final SkillRefMapper refs = mock(SkillRefMapper.class);
    private final AiUseCaseConfigMapper scenes = mock(AiUseCaseConfigMapper.class);
    private final AgentMapper agents = mock(AgentMapper.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final SkillService service = new SkillService(skills, versions, refs, scenes, agents, permissions);

    /** 一份内存里的假库：让「改完再读回来」的断言落在真实状态上，而不是靠一行行打桩。 */
    private final Map<Long, SkillEntity> skillRows = new LinkedHashMap<>();
    private final Map<Long, SkillModels.Version> versionRows = new LinkedHashMap<>();
    private final Map<Long, SkillModels.Ref> refRows = new LinkedHashMap<>();
    private long nextId = 100;

    SkillServiceTest() {
        when(skills.insert(any(SkillEntity.class))).thenAnswer(invocation -> {
            SkillEntity entity = invocation.getArgument(0);
            entity.setId(nextId++);
            entity.setVersion(0L);
            skillRows.put(entity.getId(), entity);
            return 1;
        });
        when(skills.findById(anyLong())).thenAnswer(invocation -> skillRows.get(invocation.<Long>getArgument(0)));
        when(skills.findCompanyByCode(anyString())).thenAnswer(invocation -> byCode("COMPANY", "", invocation.getArgument(0)));
        when(skills.findPersonalByCode(anyString(), anyString())).thenAnswer(invocation -> byCode("PERSONAL", invocation.getArgument(0), invocation.getArgument(1)));
        when(skills.findTakenCodes(anyString(), anyString(), anyList())).thenAnswer(invocation -> {
            List<String> codes = invocation.getArgument(2);
            String owner = invocation.getArgument(1);
            return codes.stream().filter(code -> byCode("PERSONAL", owner, code) != null).toList();
        });
        when(skills.update(anyLong(), any(), any(), anyLong())).thenAnswer(invocation -> {
            SkillEntity entity = lock(invocation.getArgument(0), invocation.getArgument(3));
            if (entity == null) return 0;
            entity.setName(invocation.getArgument(1));
            entity.setDescription(invocation.getArgument(2));
            return 1;
        });
        when(skills.updateWithCurrentVersion(anyLong(), any(), any(), any(), anyInt(), anyLong())).thenAnswer(invocation -> {
            SkillEntity entity = lock(invocation.getArgument(0), invocation.getArgument(5));
            if (entity == null) return 0;
            entity.setName(invocation.getArgument(1));
            entity.setDescription(invocation.getArgument(2));
            entity.setCurrentVersionId(invocation.getArgument(3));
            entity.setCurrentVersionNo(invocation.getArgument(4));
            return 1;
        });
        when(skills.updateStatus(anyLong(), anyString(), anyLong())).thenAnswer(invocation -> {
            SkillEntity entity = lock(invocation.getArgument(0), invocation.getArgument(2));
            if (entity == null) return 0;
            entity.setStatus(invocation.getArgument(1));
            return 1;
        });
        when(skills.publish(anyLong(), anyLong())).thenAnswer(invocation -> {
            SkillEntity entity = lock(invocation.getArgument(0), invocation.getArgument(1));
            if (entity == null) return 0;
            entity.setScope(SkillEntity.SCOPE_COMPANY);
            entity.setOwnerKey("");
            return 1;
        });
        when(versions.insert(any(SkillModels.Version.class))).thenAnswer(invocation -> {
            SkillModels.Version version = invocation.getArgument(0);
            version.setId(nextId++);
            versionRows.put(version.getId(), version);
            return 1;
        });
        when(versions.findById(anyLong())).thenAnswer(invocation -> versionRows.get(invocation.<Long>getArgument(0)));
        when(versions.findBySkillId(anyLong())).thenAnswer(invocation -> versionRows.values().stream()
                .filter(version -> version.getSkillId().equals(invocation.<Long>getArgument(0)))
                .sorted(Comparator.comparing(SkillModels.Version::getVersionNo).reversed()).toList());
        when(versions.find(anyLong(), anyInt())).thenAnswer(invocation -> versionRows.values().stream()
                .filter(version -> version.getSkillId().equals(invocation.<Long>getArgument(0))
                        && version.getVersionNo() == invocation.<Integer>getArgument(1)).findFirst().orElse(null));
        when(refs.insert(any(SkillModels.Ref.class))).thenAnswer(invocation -> {
            SkillModels.Ref ref = invocation.getArgument(0);
            ref.setId(nextId++);
            refRows.put(ref.getId(), ref);
            return 1;
        });
        when(refs.findBySkillId(anyLong())).thenAnswer(invocation -> refRows.values().stream()
                .filter(ref -> ref.getSkillId().equals(invocation.<Long>getArgument(0))).toList());
        when(refs.find(anyLong(), anyString(), anyString())).thenAnswer(invocation -> refRows.values().stream()
                .filter(ref -> ref.getSkillId().equals(invocation.<Long>getArgument(0))
                        && ref.getRefType().equals(invocation.getArgument(1)) && ref.getRefKey().equals(invocation.getArgument(2)))
                .findFirst().orElse(null));
        when(refs.delete(anyLong(), anyLong())).thenAnswer(invocation -> refRows.remove(invocation.<Long>getArgument(0)) == null ? 0 : 1);
    }

    @Test
    void plainUserCanCreateCompanySkillWhichStartsAtVersionOne() {
        login(TESTER, "skill:view", "skill:edit");

        SkillModels.Detail created = service.create(new SkillModels.SaveRequest("test-case-writing", "测试用例编写", "写用例的时候用",
                "COMPANY", "# 测试用例编写\n\n按模板写。", null), TESTER);

        assertEquals(100L, created.id());
        assertEquals("COMPANY", created.scope());
        assertEquals(1, created.currentVersionNo());
        assertEquals("# 测试用例编写\n\n按模板写。", created.bodyMd());
        assertEquals("MANUAL", created.source());
        assertEquals(1L, created.version(), "新建后版本号是 1");
        assertTrue(created.editable(), "作者是自己，能改");
        assertEquals(1, skillRows.get(100L).getCurrentVersionNo());
        assertEquals(SkillMarkdown.hash("# 测试用例编写\n\n按模板写。"), currentVersion(created).getBodyHash());
    }

    @Test
    void pastedSkillMdLosesItsHeaderAndTakesDescriptionFromIt() {
        login(TESTER, "skill:edit");
        String pasted = "---\nname: test-case-review\ndescription: 评审用例的时候用\n---\n\n# 用例评审\n\n看三件事。";

        SkillModels.Detail created = service.create(new SkillModels.SaveRequest("test-case-review", "测试用例评审", null,
                "COMPANY", pasted, null), TESTER);

        assertEquals("评审用例的时候用", created.description(), "没填「什么时候用」就取文件头里的");
        assertEquals("# 用例评审\n\n看三件事。", created.bodyMd(), "文件头不进正文");
        assertEquals("SKILL_MD", created.source());
    }

    @Test
    void createRejectsBadCodesDuplicateCodesAndBlankContent() {
        login(TESTER, "skill:edit");
        seed(7L, "testing-expert", SkillEntity.SCOPE_COMPANY, "author", "# 已有");

        assertTrue(failsCreate("Upper_Case", "名称", "COMPANY", "# 正文").contains("小写字母、数字和连字符"));
        assertTrue(failsCreate("testing-expert", "名称", "COMPANY", "# 正文").contains("复制一份、换个目录名"));
        assertTrue(failsCreate("mine", "名称", "COMPANY", "   ").contains("请填写技能正文"));
        assertTrue(failsCreate("mine", "  ", "COMPANY", "# 正文").contains("请填写技能名称"));
        assertTrue(failsCreate("mine", "名称", "TEAM", "# 正文").contains("公司技能或私人技能"));
        assertEquals(1, skillRows.size(), "校验不过的一个都没建出来");
    }

    @Test
    void privateSkillIsInvisibleToEveryoneButItsAuthor() {
        login(TESTER, "skill:edit");
        SkillModels.Detail created = service.create(new SkillModels.SaveRequest("my-notes", "我的笔记", "", "PERSONAL", "# 笔记", null), TESTER);
        assertEquals("", created.description());

        login(OTHER, "skill:view", "skill:manage");
        assertTrue(fails(() -> service.detail(created.id(), OTHER)).contains("无权查看"));
        assertTrue(fails(() -> service.listVersions(created.id(), OTHER)).contains("无权查看"));
        assertTrue(fails(() -> service.export(created.id(), OTHER)).contains("无权查看"));
        assertEquals("# 笔记", service.detail(created.id(), TESTER).bodyMd(), "作者自己看得到");
    }

    @Test
    void listPassesOwnerToTheQueryAndMarksWhoCanEdit() {
        login(OTHER, "skill:view");
        SkillEntity company = seed(7L, "testing-expert", SkillEntity.SCOPE_COMPANY, "author", "# a");
        SkillEntity mine = seed(8L, "my-notes", SkillEntity.SCOPE_PERSONAL, OTHER, "# b");
        when(skills.count(null, OTHER, "对账", null)).thenReturn(2L);
        when(skills.findPage(null, OTHER, "对账", null, 1000, 0L)).thenReturn(List.of(company, mine));
        when(refs.countBySkillIds(List.of(7L, 8L))).thenReturn(List.of(count(7L, 3L)));

        SkillService.Page page = service.page("  ", " 对账 ", "", null, null, OTHER);

        assertEquals(2L, page.total());
        assertFalse(page.items().get(0).editable(), "别人的公司技能，没有管理权限不能改");
        assertEquals(3L, page.items().get(0).refCount());
        assertTrue(page.items().get(1).editable());
    }

    @Test
    void companySkillCanBeEditedOnlyByItsAuthorOrAManager() {
        seed(7L, "testing-expert", SkillEntity.SCOPE_COMPANY, "author", "# 第一版");
        login(OTHER, "skill:view", "skill:edit");
        SkillModels.UpdateRequest request = new SkillModels.UpdateRequest("测试专家", "", "# 第二版", "重写", 1L);

        assertThrows(AccessDeniedException.class, () -> service.update(7L, request, OTHER));
        assertThrows(AccessDeniedException.class, () -> service.setStatus(7L, "DISABLED", 1L, OTHER));
        assertThrows(AccessDeniedException.class, () -> service.rollback(7L, new SkillModels.RollbackRequest(1, null, 1L), OTHER));
        assertEquals(1, versionRows.size(), "没权限的人改不动：没有新增版本");

        login(OTHER, "skill:view", "skill:manage");
        assertEquals(2, service.update(7L, request, OTHER).currentVersionNo());
    }

    @Test
    void bodyChangeAddsAVersionButNameOnlyChangeDoesNot() {
        seed(7L, "testing-expert", SkillEntity.SCOPE_COMPANY, TESTER, "# 第一版");
        login(TESTER, "skill:edit");

        SkillModels.Detail renamed = service.update(7L, new SkillModels.UpdateRequest("测试专家（新）", "换个说法", "# 第一版", null, 1L), TESTER);
        assertEquals("测试专家（新）", renamed.name());
        assertEquals("换个说法", renamed.description());
        assertEquals(1, renamed.currentVersionNo(), "正文一个字没改不升版本");
        assertEquals(1, versionRows.size());

        SkillModels.Detail rewritten = service.update(7L, new SkillModels.UpdateRequest("测试专家（新）", "换个说法", "# 第二版", "重写", 2L), TESTER);
        assertEquals(2, rewritten.currentVersionNo());
        assertEquals("# 第二版", rewritten.bodyMd());
        assertEquals(2, versionRows.size());
        assertEquals("重写", currentVersion(rewritten).getChangeNote());
    }

    @Test
    void rollbackCopiesTheOldBodyIntoANewVersion() {
        seed(7L, "testing-expert", SkillEntity.SCOPE_COMPANY, TESTER, "# 第一版");
        login(TESTER, "skill:edit");
        service.update(7L, new SkillModels.UpdateRequest("testing-expert", "", "# 第二版", null, 1L), TESTER);

        SkillModels.Detail rolled = service.rollback(7L, new SkillModels.RollbackRequest(1, null, 2L), TESTER);

        assertEquals(3, rolled.currentVersionNo(), "回退不是删版本，而是再存一版");
        assertEquals("# 第一版", rolled.bodyMd());
        assertEquals("回退到第 1 版", currentVersion(rolled).getChangeNote());
        assertEquals(3, versionRows.size(), "后面的版本还在");
        assertTrue(fails(() -> service.rollback(7L, new SkillModels.RollbackRequest(1, null, 3L), TESTER)).contains("不用回退"));
        assertTrue(fails(() -> service.rollback(7L, new SkillModels.RollbackRequest(9, null, 3L), TESTER)).contains("没有第 9 版"));
    }

    @Test
    void staleVersionIsRejected() {
        seed(7L, "testing-expert", SkillEntity.SCOPE_COMPANY, TESTER, "# 第一版");
        login(TESTER, "skill:edit");

        assertTrue(fails(() -> service.update(7L, new SkillModels.UpdateRequest("新名字", "", "# 另一个人的改动", null, 0L), TESTER)).contains("刷新"));
        assertTrue(fails(() -> service.setStatus(7L, "DISABLED", 9L, TESTER)).contains("刷新"));
        service.update(7L, new SkillModels.UpdateRequest("testing-expert", "", "# 第二版", null, 1L), TESTER);
        assertTrue(fails(() -> service.rollback(7L, new SkillModels.RollbackRequest(1, null, 99L), TESTER)).contains("刷新"));
        assertEquals("# 第二版", service.detail(7L, TESTER).bodyMd(), "没抢到的人一个字都没改");
    }

    @Test
    void statusTogglesAndRejectsUnknownValues() {
        seed(7L, "testing-expert", SkillEntity.SCOPE_COMPANY, TESTER, "# 第一版");
        login(TESTER, "skill:edit");

        assertEquals("DISABLED", service.setStatus(7L, "disabled", 1L, TESTER).status(), "大小写不敏感");
        assertTrue(fails(() -> service.setStatus(7L, "DISABLED", 2L, TESTER)).contains("已经是停用状态"));
        assertEquals("ENABLED", service.setStatus(7L, "ENABLED", 2L, TESTER).status());
        assertTrue(fails(() -> service.setStatus(7L, "DELETED", 3L, TESTER)).contains("启用或停用"));
    }

    @Test
    void publishingPersonalSkillFailsWhenCompanyAlreadyHasTheCode() {
        seed(1L, "test-case-writing", SkillEntity.SCOPE_COMPANY, "someone", "# 公司里的");
        seed(2L, "test-case-writing", SkillEntity.SCOPE_PERSONAL, TESTER, "# 我的同名");
        login(TESTER, "skill:view", "skill:edit");

        assertTrue(fails(() -> service.publish(2L, 1L, TESTER)).contains("复制一份、换个目录名再发布"));

        seed(3L, "my-own", SkillEntity.SCOPE_PERSONAL, TESTER, "# 能发的");
        SkillModels.Detail published = service.publish(3L, 1L, TESTER);
        assertEquals("COMPANY", published.scope());
        assertEquals("", skillRows.get(3L).getOwnerKey());
        assertEquals(TESTER, published.createdBy(), "作者不变");
        assertTrue(fails(() -> service.publish(3L, 2L, TESTER)).contains("已经是公司技能"));
    }

    @Test
    void copyBecomesMyPrivateSkillAndAvoidsMyTakenCodes() {
        seed(1L, "test-case-writing", SkillEntity.SCOPE_COMPANY, "someone", "# 公司里的");
        seed(2L, "test-case-writing", SkillEntity.SCOPE_PERSONAL, TESTER, "# 我自己的同名");
        login(TESTER, "skill:edit");

        SkillModels.Detail copy = service.copy(1L, null, TESTER);

        assertEquals("PERSONAL", copy.scope());
        assertEquals("test-case-writing-copy", copy.skillCode());
        assertEquals("# 公司里的", copy.bodyMd());
        assertEquals(TESTER, copy.createdBy());
        assertEquals(1, copy.currentVersionNo());

        SkillModels.Detail renamed = service.copy(1L, new SkillModels.CopyRequest("my-own-code", "我自己的写法"), TESTER);
        assertEquals("my-own-code", renamed.skillCode());
        assertEquals("我自己的写法", renamed.name());
        assertTrue(fails(() -> service.copy(1L, new SkillModels.CopyRequest("Bad Code", null), TESTER)).contains("小写字母、数字和连字符"));
    }

    @Test
    void refsNeedManageAndOnlyCompanySkillsCanBeReferenced() {
        seed(1L, "testing-expert", SkillEntity.SCOPE_COMPANY, "author", "# a");
        seed(2L, "my-notes", SkillEntity.SCOPE_PERSONAL, TESTER, "# mine");
        when(scenes.findEntityByCode("intake.test-case.generate")).thenReturn(mock(AiUseCaseConfigEntity.class));
        when(agents.findAgent("agent-1")).thenReturn(new AgentDefinitionEntity("agent-1", "巡检员", "{}", true, "owner", 0L, null, null));
        login(TESTER, "skill:view", "skill:manage");

        assertTrue(fails(() -> service.addRef(2L, new SkillModels.RefRequest("AI_SCENE", "intake.test-case.generate"), TESTER)).contains("先发布为公司技能"));

        List<SkillModels.RefResponse> links = service.addRef(1L, new SkillModels.RefRequest("AI_SCENE", "intake.test-case.generate"), TESTER);
        assertEquals(List.of("intake.test-case.generate"), links.stream().map(SkillModels.RefResponse::refKey).toList());
        assertTrue(fails(() -> service.addRef(1L, new SkillModels.RefRequest("AI_SCENE", "intake.test-case.generate"), TESTER)).contains("已经绑定"));
        assertTrue(fails(() -> service.addRef(1L, new SkillModels.RefRequest("AI_SCENE", "no.such.scene"), TESTER)).contains("AI 场景不存在"));
        assertTrue(fails(() -> service.addRef(1L, new SkillModels.RefRequest("PROJECT", "x"), TESTER)).contains("引用类型"));

        service.addRef(1L, new SkillModels.RefRequest("AGENT", "agent-1"), TESTER);
        assertEquals(1, service.removeRef(1L, links.get(0).id(), TESTER).size(), "取消一个引用后剩一个");
        assertEquals("agent-1", service.listRefs(1L, TESTER).get(0).refKey());

        login(OTHER, "skill:view", "skill:edit");
        assertThrows(AccessDeniedException.class, () -> service.addRef(1L, new SkillModels.RefRequest("AGENT", "agent-1"), OTHER));
        assertThrows(AccessDeniedException.class, () -> service.removeRef(1L, 1L, OTHER));
    }

    @Test
    void refTargetsListScenesAndAgentsWithTheirBoundSkills() {
        login(TESTER, "skill:manage");
        AiUseCaseConfigRow scene = sceneRow("intake.test-case.generate", "出用例");
        AiUseCaseConfigRow unnamed = sceneRow("no.name", null);
        when(scenes.findAll(null, null, null, null, null, null, null)).thenReturn(List.of(scene, unnamed));
        when(agents.listAgents(null, 0, 1000)).thenReturn(List.of(
                new AgentDefinitionEntity("agent-1", "巡检员", "{}", true, "owner", 0L, null, null)));
        when(refs.findByTargets("AI_SCENE", List.of("intake.test-case.generate", "no.name"))).thenReturn(List.of(ref(5L, 9L, "AI_SCENE", "intake.test-case.generate")));

        List<SkillModels.RefTargetResponse> targets = service.refTargets(TESTER);

        assertEquals(3, targets.size());
        assertEquals("出用例（intake.test-case.generate）", targets.get(0).label());
        assertEquals(List.of(9L), targets.get(0).skillIds());
        assertEquals("no.name（no.name）", targets.get(1).label(), "没有名称的场景用编码当名称");
        assertEquals(List.of(), targets.get(1).skillIds());
        assertEquals("AGENT", targets.get(2).type());
        assertEquals("agent-1", targets.get(2).key());
    }

    @Test
    void exportRendersHeaderPlusBodyAndOldVersionCanBePreviewed() {
        seed(7L, "testing-expert", SkillEntity.SCOPE_COMPANY, TESTER, "# 正文");
        login(TESTER, "skill:view");

        assertEquals("---\nname: testing-expert\ndescription: 什么时候用\n---\n\n# 正文\n", service.export(7L, TESTER));
        assertEquals("# 正文", service.versionBody(7L, 1, TESTER).bodyMd());
        assertTrue(fails(() -> service.versionBody(7L, 2, TESTER)).contains("没有第 2 版"));
        assertTrue(fails(() -> service.detail(99L, TESTER)).contains("无权查看"));
    }

    private SkillEntity byCode(String scope, String owner, String code) {
        for (SkillEntity row : skillRows.values()) {
            if (scope.equals(row.getScope()) && owner.equals(row.getOwnerKey()) && code != null && code.equals(row.getSkillCode())) {
                return row;
            }
        }
        return null;
    }

    /** 带版本号的更新：版本号对不上返回 null，对上了把版本号加一。 */
    private SkillEntity lock(Long id, Long expectedVersion) {
        SkillEntity entity = skillRows.get(id);
        if (entity == null || expectedVersion == null || !expectedVersion.equals(entity.getVersion())) {
            return null;
        }
        entity.setVersion(entity.getVersion() + 1);
        return entity;
    }

    private SkillModels.Version currentVersion(SkillModels.Detail detail) {
        return versionRows.get(skillRows.get(detail.id()).getCurrentVersionId());
    }

    private SkillEntity seed(long id, String code, String scope, String createdBy, String body) {
        SkillEntity skill = new SkillEntity();
        skill.setId(id);
        skill.setSkillCode(code);
        skill.setName("技能 " + code);
        skill.setDescription("什么时候用");
        skill.setScope(scope);
        skill.setOwnerKey(SkillEntity.SCOPE_PERSONAL.equals(scope) ? createdBy : "");
        skill.setStatus(SkillEntity.ENABLED);
        skill.setCurrentVersionId(id * 100);
        skill.setCurrentVersionNo(1);
        skill.setSource("MANUAL");
        skill.setCreatedBy(createdBy);
        skill.setVersion(1L);
        skillRows.put(id, skill);
        versionRows.put(id * 100, version(id * 100, id, 1, body, createdBy));
        return skill;
    }

    private static SkillModels.Version version(long id, long skillId, int versionNo, String body, String createdBy) {
        SkillModels.Version version = new SkillModels.Version();
        version.setId(id);
        version.setSkillId(skillId);
        version.setVersionNo(versionNo);
        version.setBodyMd(body);
        version.setBodyHash(SkillMarkdown.hash(body));
        version.setChangeNote(null);
        version.setCreatedBy(createdBy);
        return version;
    }

    private static SkillModels.Ref ref(long id, long skillId, String refType, String refKey) {
        SkillModels.Ref ref = new SkillModels.Ref();
        ref.setId(id);
        ref.setSkillId(skillId);
        ref.setRefType(refType);
        ref.setRefKey(refKey);
        return ref;
    }

    private static SkillModels.Count count(long id, long total) {
        SkillModels.Count count = new SkillModels.Count();
        count.setId(id);
        count.setTotal(total);
        return count;
    }

    /** 场景配置行有三十多个字段，按位置构造太容易数错，只把它用到的那两列打桩。 */
    private static AiUseCaseConfigRow sceneRow(String code, String name) {
        var row = mock(AiUseCaseConfigRow.class);
        when(row.useCaseCode()).thenReturn(code);
        when(row.useCaseName()).thenReturn(name);
        return row;
    }

    private void login(String userName, String... permissionCodes) {
        SysUserEntity user = new SysUserEntity();
        user.setId(userName.equals(TESTER) ? 9L : 10L);
        when(permissions.requireActiveUser(userName)).thenReturn(user);
        when(permissions.permissionCodes(user.getId())).thenReturn(List.of(permissionCodes));
    }

    private String failsCreate(String code, String name, String scope, String body) {
        return fails(() -> service.create(new SkillModels.SaveRequest(code, name, "", scope, body, null), TESTER));
    }

    private static String fails(Runnable action) {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, action::run);
        return ex.getMessage();
    }
}
