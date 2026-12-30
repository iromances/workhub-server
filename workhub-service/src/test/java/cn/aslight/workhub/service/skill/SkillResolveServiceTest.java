package cn.aslight.workhub.service.skill;

import cn.aslight.workhub.dao.skill.SkillMapper;
import cn.aslight.workhub.dao.skill.SkillVersionMapper;
import cn.aslight.workhub.model.skill.SkillEntity;
import cn.aslight.workhub.model.skill.SkillModels;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-12 / T-14：运行时解析技能——只取启用的，临时加选的私人技能只对作者生效，来源自带的技能由各领域提供。 */
class SkillResolveServiceTest {
    private final SkillMapper skills = mock(SkillMapper.class);
    private final SkillVersionMapper versions = mock(SkillVersionMapper.class);
    private final RunSkillSource roundSource = mock(RunSkillSource.class);
    private final SkillResolveService service = new SkillResolveService(skills, versions, List.of(roundSource));

    @Test
    void runGetsAgentSkillsPlusThoseTheSourceBrings() {
        SkillEntity bound = skill(1L, "testing-expert", SkillEntity.SCOPE_COMPANY, "author");
        when(skills.findEnabledByRef(SkillEntity.REF_AGENT, "agent-1")).thenReturn(List.of(bound));
        when(roundSource.supports("TEST_EXECUTE")).thenReturn(true);
        when(roundSource.skillIds("TR2026120003")).thenReturn(List.of(2L));
        when(skills.findById(2L)).thenReturn(skill(2L, "my-notes", SkillEntity.SCOPE_PERSONAL, "tester"));

        List<SkillResolveService.Resolved> resolved = service.forRun("agent-1", "TEST_EXECUTE", "TR2026120003", "tester");

        assertEquals(List.of(1L, 2L), resolved.stream().map(SkillResolveService.Resolved::id).toList(), "员工绑定的在前，来源自带的在后");
        verify(roundSource, never()).supports("AGENT_PATROL");
    }

    @Test
    void runWithoutSourceOrRefAsksNoSource() {
        when(skills.findEnabledByRef(SkillEntity.REF_AGENT, "agent-1")).thenReturn(List.of());

        assertEquals(List.of(), service.forRun("agent-1", null, "x", "tester"));
        assertEquals(List.of(), service.forRun("agent-1", "AGENT_PATROL", null, "tester"));

        verifyNoInteractions(roundSource);
    }

    @Test
    void sceneGetsReferencedSkillsPlusOperatorsOwnPrivateExtras() {
        SkillEntity company = skill(1L, "testing-expert", SkillEntity.SCOPE_COMPANY, "author");
        SkillEntity mine = skill(2L, "my-notes", SkillEntity.SCOPE_PERSONAL, "tester");
        when(skills.findEnabledByRef(SkillEntity.REF_AI_SCENE, "intake.test-case.generate")).thenReturn(List.of(company));
        when(skills.findById(2L)).thenReturn(mine);
        when(versions.findById(100L)).thenReturn(version(100L, 1L, 1, "# 公司的正文", "author"));
        when(versions.findById(200L)).thenReturn(version(200L, 2L, 1, "# 我的笔记", "tester"));

        List<SkillResolveService.Resolved> resolved = service.forScene("intake.test-case.generate", List.of(2L, 1L), "tester");

        assertEquals(List.of(1L, 2L), resolved.stream().map(SkillResolveService.Resolved::id).toList(), "引用的在前、加选的在后，重复的只算一次");
        assertEquals("# 公司的正文", resolved.get(0).bodyMd());
        assertEquals("# 我的笔记", resolved.get(1).bodyMd());
        assertEquals("my-notes", resolved.get(1).skillCode());
    }

    @Test
    void disabledAndForeignPrivateExtrasAreDropped() {
        SkillEntity foreign = skill(3L, "someone-else", SkillEntity.SCOPE_PERSONAL, "someone");
        SkillEntity disabled = skill(4L, "old-way", SkillEntity.SCOPE_COMPANY, "author");
        disabled.setStatus(SkillEntity.DISABLED);
        SkillEntity company = skill(5L, "testing-expert", SkillEntity.SCOPE_COMPANY, "author");
        when(skills.findById(3L)).thenReturn(foreign);
        when(skills.findById(4L)).thenReturn(disabled);
        when(skills.findById(5L)).thenReturn(company);
        when(skills.findById(6L)).thenReturn(null);

        List<SkillResolveService.Resolved> resolved = service.forAgent("agent-1", java.util.Arrays.asList(3L, 4L, 5L, 6L, null), "tester");

        assertEquals(List.of(5L), resolved.stream().map(SkillResolveService.Resolved::id).toList(),
                "别人的私人技能、已停用的、不存在的都拿不到");
    }

    @Test
    void nothingToResolveGivesEmptyListAndDoesNotQueryBodies() {
        when(skills.findEnabledByRef(SkillEntity.REF_AGENT, "agent-1")).thenReturn(List.of());

        assertEquals(List.of(), service.forAgent("agent-1", null, "tester"));
        assertEquals(List.of(), service.forScene("x", List.of(), "tester"));
        assertEquals(List.of(), service.forIds(null));
        assertEquals(List.of(), service.forIds(List.of()));
        verifyNoInteractions(versions);
    }

    @Test
    void forIdsKeepsEnabledSkillsWithBodiesAndFileRendersCodeAsName() {
        when(skills.findEnabledByIds(List.of(1L, 2L))).thenReturn(List.of(skill(1L, "testing-expert", SkillEntity.SCOPE_COMPANY, "a")));
        when(versions.findById(100L)).thenReturn(version(100L, 1L, 1, "# 正文", "a"));

        List<SkillResolveService.Resolved> resolved = service.forIds(List.of(1L, 2L));

        assertEquals(1, resolved.size());
        assertEquals("---\nname: testing-expert\ndescription: 什么时候用\n---\n\n# 正文\n",
                SkillResolveService.toFile(resolved.get(0)), "文件头的 name 是目录名（技能编码）");
    }

    @Test
    void forIdsReturnsSkillsInTheOrderTheyWereRecorded() {
        SkillEntity first = skill(1L, "testing-expert", SkillEntity.SCOPE_COMPANY, "a");
        SkillEntity second = skill(2L, "test-case-writing", SkillEntity.SCOPE_COMPANY, "a");
        // 数据库按自己的顺序回来，和传入的顺序相反
        when(skills.findEnabledByIds(List.of(2L, 1L, 3L))).thenReturn(List.of(first, second));

        List<SkillResolveService.Resolved> resolved = service.forIds(List.of(2L, 1L, 3L));

        assertEquals(List.of("test-case-writing", "testing-expert"), resolved.stream().map(SkillResolveService.Resolved::skillCode).toList(),
                "按传入顺序；停用或不存在的不占位");
    }

    private static SkillEntity skill(long id, String code, String scope, String createdBy) {
        SkillEntity skill = new SkillEntity();
        skill.setId(id);
        skill.setSkillCode(code);
        skill.setName("技能 " + code);
        skill.setDescription("什么时候用");
        skill.setScope(scope);
        skill.setOwnerKey(SkillEntity.SCOPE_COMPANY.equals(scope) ? "" : createdBy);
        skill.setStatus(SkillEntity.ENABLED);
        skill.setCurrentVersionId(id * 100);
        skill.setCurrentVersionNo(1);
        skill.setCreatedBy(createdBy);
        return skill;
    }

    private static SkillModels.Version version(long id, long skillId, int versionNo, String body, String createdBy) {
        SkillModels.Version version = new SkillModels.Version();
        version.setId(id);
        version.setSkillId(skillId);
        version.setVersionNo(versionNo);
        version.setBodyMd(body);
        version.setBodyHash(SkillMarkdown.hash(body));
        version.setCreatedBy(createdBy);
        return version;
    }
}
