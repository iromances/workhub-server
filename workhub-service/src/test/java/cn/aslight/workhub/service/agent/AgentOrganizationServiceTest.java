package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentOrgRelationMapper;
import cn.aslight.workhub.model.agent.AgentCounterpartView;
import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.agent.AgentOrgRelationEntity;
import cn.aslight.workhub.model.agent.AgentRelationView;
import cn.aslight.workhub.model.agent.AgentSubordinateRequest;
import cn.aslight.workhub.service.project.BusinessLineNames;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 数字员工组织关系（REQ-2f35ccc2）：关系维护与校验、两侧视图、工位指引段和两个只读工具。
 * 派发、汇报与组织任务轮次的准入见 {@link AgentOrgTasksTest}。
 */
class AgentOrganizationServiceTest extends AgentOrgTestBase {
    private static final AgentPlatformGuide.Channel MCP = AgentPlatformGuide.Channel.CLI_WITH_MCP;
    private AgentDefinitionResponse lead;
    private AgentDefinitionResponse worker;
    private AgentDefinitionResponse second;
    private AgentDefinitionResponse outsider;

    @BeforeEach
    void agents() {
        lead = agent("巡检负责人", "admin", List.of());
        worker = agent("保费巡检员", "alice", List.of(test, prod));
        second = agent("研发巡检员", "bob", List.of(other, test));
        outsider = agent("无关员工", "bob", List.of(prod));
    }

    private AgentRelationView add(AgentDefinitionResponse superior, AgentDefinitionResponse subordinate, String line, String duty, String user) {
        // 时钟拨一秒，让关系按建立顺序稳定排列
        clock.advance(1);
        return organization.addSubordinate(superior.id(), new AgentSubordinateRequest(subordinate.id(), line, duty), user);
    }

    private static String reason(Executable call) {
        return assertThrows(IllegalArgumentException.class, call).getMessage();
    }

    // ---- 维护 ----

    @Test
    void limitedRelationShowsOnBothSidesAndCanBeRemovedFromEitherSide() {
        var relation = add(lead, worker, "BL000012", " 日常巡检与复查 ", "admin");
        assertEquals(worker.id(), relation.agentId());
        assertEquals("保费巡检员", relation.name());
        assertTrue(relation.enabled());
        assertEquals("BL000012", relation.businessLineCode());
        assertEquals(List.of(test, prod), relation.scopes());
        assertEquals("日常巡检与复查", relation.duty());
        assertTrue(relation.scopeAvailable());
        assertFalse(relation.unrestricted());

        var leadSide = organization.organization(lead.id(), "admin");
        assertEquals(List.of(relation), leadSide.subordinates());
        assertTrue(leadSide.superiors().isEmpty());
        assertTrue(leadSide.editable());
        var workerSide = organization.organization(worker.id(), "alice");
        assertTrue(workerSide.subordinates().isEmpty());
        var superior = workerSide.superiors().getFirst();
        assertEquals(lead.id(), superior.agentId());
        assertEquals("巡检负责人", superior.name());
        assertEquals(relation.relationId(), superior.relationId());
        // 上级未限定授权范围：关系的范围按限定的业务线从启用业务线推出
        assertEquals("BL000012", superior.businessLineCode());
        assertEquals(List.of(test, prod), superior.scopes());
        assertTrue(superior.unrestricted());

        // 解除可以从下属一侧发起，之后两侧都读不到；重复解除返回同一原因
        organization.remove(worker.id(), relation.relationId(), "alice");
        assertTrue(organization.organization(lead.id(), "admin").subordinates().isEmpty());
        assertTrue(organization.organization(worker.id(), "alice").superiors().isEmpty());
        assertEquals("组织关系不存在", reason(() -> organization.remove(lead.id(), relation.relationId(), "admin")));
        var unrelated = add(lead, second, null, null, "admin");
        // 关系与路径员工无关时不能解除
        assertEquals("组织关系不存在", reason(() -> organization.remove(outsider.id(), unrelated.relationId(), "admin")));
        assertEquals(1, relations.listAll().size());
    }

    @Test
    void unlimitedRelationUsesTheWholeScopeOfTheCounterpart() {
        var scoped = add(lead, worker, null, null, "admin");
        assertNull(scoped.businessLineCode());
        assertEquals(List.of(test, prod), scoped.scopes());
        assertTrue(scoped.scopeAvailable());

        // 未限定授权范围的员工作为对方：范围由启用业务线推出，限定业务线时只取该业务线
        var free = agent("不限范围员工", "admin", List.of());
        var limited = add(lead, free, "BL000013", null, "admin");
        assertTrue(limited.unrestricted());
        assertEquals(List.of(other), limited.scopes());
        // 同一对员工可以另建一条不限业务线的关系，不算重复
        var whole = add(lead, free, " ", null, "admin");
        assertTrue(whole.unrestricted());
        assertNull(whole.businessLineCode());
        assertEquals(List.of(test, prod, other), whole.scopes());
        // 不限范围员工一侧看到的同一名上级：两条关系按建立顺序排列，范围各自推出
        var seenByFree = organization.organization(free.id(), "admin").superiors();
        assertEquals(List.of(limited.relationId(), whole.relationId()), seenByFree.stream().map(AgentRelationView::relationId).toList());
        assertEquals(java.util.Arrays.asList("BL000013", null), seenByFree.stream().map(AgentRelationView::businessLineCode).toList());
        assertEquals(List.of(List.of(other), List.of(test, prod, other)), seenByFree.stream().map(AgentRelationView::scopes).toList());
        assertTrue(seenByFree.stream().allMatch(AgentRelationView::unrestricted));
        assertEquals(3, relations.listSubordinates(lead.id()).size());
    }

    @Test
    void scopeFollowsTheCounterpartsCurrentAuthorization() {
        var relation = add(lead, worker, "BL000012", "复查", "admin");
        worker = rescope(worker, List.of(test), "alice");
        var narrowed = organization.organization(lead.id(), "admin").subordinates().getFirst();
        assertEquals(relation.relationId(), narrowed.relationId());
        assertTrue(narrowed.scopeAvailable());
        assertEquals(List.of(test), narrowed.scopes());

        worker = rescope(worker, List.of(other), "alice");
        var lost = organization.organization(lead.id(), "admin").subordinates().getFirst();
        assertFalse(lost.scopeAvailable());
        assertTrue(lost.scopes().isEmpty());
        assertEquals("BL000012", lost.businessLineCode());
        assertEquals("复查", lost.duty());
        assertTrue(organization.guideSection(lead.id(), null, MCP)
                .contains("- 「保费巡检员」：范围 BL000012（不在该员工当前授权范围内）；职责：复查"));
    }

    @Test
    void rejectsInvalidRelationsWithTheAgreedReasons() {
        assertEquals("不能把自己设为自己的下属", reason(() -> add(lead, lead, null, null, "admin")));
        assertEquals("数字员工不存在", reason(() -> organization.addSubordinate("missing",
                new AgentSubordinateRequest(worker.id(), null, null), "admin")));
        assertEquals("数字员工不存在", reason(() -> organization.addSubordinate(lead.id(),
                new AgentSubordinateRequest("missing", null, null), "admin")));
        assertEquals("业务线不存在或已停用", reason(() -> add(lead, worker, "BL000099", null, "admin")));
        assertEquals("业务线不存在或已停用", reason(() -> add(lead, worker, "BL000000", null, "admin")));
        assertEquals("该业务线不在所选员工的授权范围内", reason(() -> add(lead, worker, "BL000013", null, "admin")));
        assertEquals("职责说明超过 200 字符", reason(() -> add(lead, worker, null, "职".repeat(201), "admin")));
        // 被拒绝的请求不留痕
        assertTrue(relations.listAll().isEmpty());
        assertEquals(0, audit("ADD_SUBORDINATE").size());

        // 正好 200 字可以；未限定授权范围的下属接受任何启用业务线
        var exact = add(lead, worker, null, "职".repeat(200), "admin");
        assertEquals(200, exact.duty().length());
        var free = agent("另一名不限范围员工", "alice", List.of());
        assertNotNull(add(lead, free, "BL000013", null, "admin"));
        // 同一上级、下属、业务线只允许一条；职责说明不能靠重复添加来修改
        assertEquals("该关系已存在", reason(() -> add(lead, worker, null, "只换职责说明", "admin")));
        add(lead, worker, "BL000012", null, "admin");
        assertEquals("该关系已存在", reason(() -> add(lead, worker, "BL000012", "再加一条", "admin")));
        var kept = organization.organization(lead.id(), "admin").subordinates();
        assertEquals(List.of("职".repeat(200)), kept.stream().map(AgentRelationView::duty).filter(Objects::nonNull).toList());
        assertEquals(3, relations.listAll().size());
    }

    @Test
    void requiresManagementOverBothAgentsWhileOwnersStayWithinTheirOwn() {
        var alsoAlice = agent("对账员", "alice", List.of(prod));
        // 没有 agent:manage 的归属人只能在自己名下的员工之间建立关系
        assertNotNull(add(alsoAlice, worker, null, null, "alice"));
        assertEquals("无权访问该数字员工", assertThrows(AccessDeniedException.class, () -> add(worker, second, null, null, "alice")).getMessage());
        assertEquals("无权访问该数字员工", assertThrows(AccessDeniedException.class, () -> add(second, worker, null, null, "alice")).getMessage());
        // 跨归属人的关系由管理员配置；配置后归属人可以在自己一侧读到并解除
        var cross = add(second, alsoAlice, null, null, "admin");
        assertEquals(List.of(second.id()), organization.organization(alsoAlice.id(), "alice").superiors().stream().map(AgentRelationView::agentId).toList());
        organization.remove(alsoAlice.id(), cross.relationId(), "alice");
        assertTrue(relations.listSuperiors(alsoAlice.id()).isEmpty());
        // 读取与解除：归属人或 agent:manage
        assertEquals("无权访问该数字员工", assertThrows(AccessDeniedException.class, () -> organization.organization(worker.id(), "bob")).getMessage());
        assertEquals("无权访问该数字员工", assertThrows(AccessDeniedException.class, () -> organization.organization(worker.id(), "viewer")).getMessage());
        grants.put(5L, List.of());
        assertEquals("缺少权限: agent:view", assertThrows(AccessDeniedException.class, () -> organization.organization(worker.id(), "viewer")).getMessage());
        grants.put(5L, List.of("agent:view"));
        assertEquals("数字员工不存在", reason(() -> organization.organization("missing", "admin")));
    }

    @Test
    void rejectsCyclesAndChainsLongerThanFiveRelations() {
        // lead → 保费巡检员 → 甲 → 乙；再把乙设为 lead 的上级，链首尾相接
        var first = agent("巡检员甲", "admin", List.of(prod));
        var secondLink = agent("巡检员乙", "admin", List.of(prod));
        add(lead, worker, null, null, "admin");
        add(worker, first, null, null, "admin");
        add(first, secondLink, null, null, "admin");
        // 把乙设为 lead 的上级：链首尾相接，成环
        assertEquals("组织关系成环或超过五级", reason(() -> add(secondLink, lead, null, null, "admin")));
        // 把甲设为 lead 的上级同样成环
        assertEquals("组织关系成环或超过五级", reason(() -> add(first, lead, null, null, "admin")));
        // 甲已是 lead 的间接下属：再建一条直接关系只是捷径，不是环
        assertNotNull(add(lead, first, null, null, "admin"));

        // 一条五条关系的链：lead → 保费巡检员 → 甲 → 乙 → 丙 → 丁，可以建到第五条
        var third = agent("巡检员丙", "admin", List.of(prod));
        var fourth = agent("巡检员丁", "admin", List.of(prod));
        var top = agent("总负责人", "admin", List.of(prod));
        add(secondLink, third, null, null, "admin");
        add(third, fourth, null, null, "admin");
        // 往下方接：lead 下面已有五条，再接一条是第六条
        assertEquals("组织关系成环或超过五级", reason(() -> add(top, lead, null, null, "admin")));
        // 往上方接：丁上面已有五条，再接一条是第六条
        assertEquals("组织关系成环或超过五级", reason(() -> add(fourth, top, null, null, "admin")));
        // 新建的名字在上面两次被拒绝的请求里没有留下关系
        assertTrue(relations.listSuperiors(top.id()).isEmpty() && relations.listSubordinates(top.id()).isEmpty());
        // 从别处新接一名员工不受影响
        var branch = agent("支线员工", "admin", List.of(prod));
        add(top, branch, null, null, "admin");
        // 给总负责人上面接四条
        var above1 = agent("上级甲", "admin", List.of(prod));
        var above2 = agent("上级乙", "admin", List.of(prod));
        var above3 = agent("上级丙", "admin", List.of(prod));
        var above4 = agent("上级丁", "admin", List.of(prod));
        add(above1, above2, null, null, "admin");
        add(above2, above3, null, null, "admin");
        add(above3, above4, null, null, "admin");
        add(above4, top, null, null, "admin");
        var below = agent("再往下一名", "admin", List.of(prod));
        // 上面四条加本条正好五条，可以；再往上一端接一名成为第六条
        add(top, below, null, null, "admin");
        assertEquals("组织关系成环或超过五级", reason(() -> add(agent("再往上一名", "admin", List.of(prod)), above1, null, null, "admin")));
        // 新关系的两头都计入：上面两条、本条、下面两条正好五条；换成下面有三条的下属成为第六条
        var s0 = agent("支线上级零", "admin", List.of(prod));
        var s1 = agent("支线上级一", "admin", List.of(prod));
        var s2 = agent("支线上级二", "admin", List.of(prod));
        add(s0, s1, null, null, "admin");
        add(s1, s2, null, null, "admin");
        add(s2, above4, null, null, "admin");
        assertEquals("组织关系成环或超过五级", reason(() -> add(s2, above3, null, null, "admin")));
    }

    @Test
    void capsSubordinatesAtFiftyAndSuperiorsAtTen() {
        for (int i = 0; i < 10; i++) add(agent("上级" + i, "admin", List.of()), worker, null, null, "admin");
        assertEquals("一名员工的上级不能超过 10 个",
                reason(() -> add(agent("第十一名上级", "admin", List.of()), worker, null, null, "admin")));
        for (int i = 0; i < 50; i++) add(lead, agent("下属" + i, "admin", List.of(prod)), null, null, "admin");
        assertEquals("一名员工的下属不能超过 50 个", reason(() -> add(lead, second, null, null, "admin")));
        assertEquals(50, relations.countSubordinates(lead.id()));
        assertEquals(10, relations.countSuperiors(worker.id()));
    }

    @Test
    void uniqueKeyClashReadsAsDuplicate() {
        var now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        var row = new AgentOrgRelationEntity("relation-1", lead.id(), worker.id(), "", null, "admin", now, now);
        relations.insert(row);
        assertThrows(DuplicateKeyException.class, () -> relations.insert(row));
        // 换职责说明、同一组合仍是重复
        assertThrows(DuplicateKeyException.class, () -> relations.insert(new AgentOrgRelationEntity(
                "relation-2", lead.id(), worker.id(), "", "别的职责", "admin", now, now)));
        assertEquals(1, relations.countSubordinates(lead.id()));

        // 两个请求同时通过前置检查、后到的插入撞到唯一键：返回同一原因而不是 500
        var racing = mock(AgentOrgRelationMapper.class);
        when(racing.listAll()).thenReturn(List.of());
        when(racing.countSubordinates(anyString())).thenReturn(0L);
        when(racing.countSuperiors(anyString())).thenReturn(0L);
        when(racing.insert(any())).thenThrow(new DuplicateKeyException("uk_agent_org_relation"));
        var service = new AgentOrganizationService(mapper, racing, access, lines, store, reportMapper, json, clock);
        assertEquals("该关系已存在", reason(() -> service.addSubordinate(lead.id(),
                new AgentSubordinateRequest(second.id(), null, null), "admin")));
    }

    @Test
    void writesAuditForAddAndRemove() {
        var relation = add(lead, worker, "BL000012", "复查", "admin");
        assertEquals(List.of("ADD_SUBORDINATE|" + lead.id() + "|admin"), audit("ADD_SUBORDINATE"));
        var added = payload("ADD_SUBORDINATE");
        assertEquals(Set.of("relationId", "superiorAgentId", "subordinateAgentId", "businessLineCode", "duty"), names(json.readTree(added)));
        assertTrue(added.contains(relation.relationId()) && added.contains("\"businessLineCode\":\"BL000012\"") && added.contains("\"duty\":\"复查\""), added);

        // 解除记在上级员工上，带解除发起的一侧
        organization.remove(worker.id(), relation.relationId(), "alice");
        assertEquals(List.of("REMOVE_SUBORDINATE|" + lead.id() + "|alice"), audit("REMOVE_SUBORDINATE"));
        var removed = json.readTree(payload("REMOVE_SUBORDINATE"));
        assertEquals(relation.relationId(), removed.path("relationId").asText());
        assertEquals(worker.id(), removed.path("removedFrom").asText());
        assertEquals("BL000012", removed.path("businessLineCode").asText());
    }

    private List<String> audit(String action) {
        return jdbc.queryForList("SELECT action || '|' || object_id || '|' || actor FROM pm_agent_audit "
                + "WHERE object_type='AGENT' AND action=? ORDER BY created_at, id", String.class, action);
    }

    private String payload(String action) {
        return jdbc.queryForObject("SELECT CAST(payload_json AS VARCHAR) FROM pm_agent_audit WHERE object_type='AGENT' AND action=?",
                String.class, action);
    }

    // ---- 工位指引 ----

    @Test
    void guideSectionCarriesTheAuthoritativeTextOnTheMcpChannel() {
        assertEquals("", organization.guideSection(lead.id(), null, MCP));
        assertEquals("", organization.guideSection("missing", null, MCP));
        add(lead, worker, "BL000012", "复查其巡检报告并汇总风险", "admin");
        var chief = agent("研发巡检负责人", "admin", List.of(other));
        add(chief, lead, "BL000013", "统筹研发各线巡检", "admin");
        var stopped = add(lead, agent("嘉泰巡检员", "admin", List.of()), null, null, "admin");
        workbench.setEnabled(stopped.agentId(), workbench.detail(stopped.agentId(), "admin").version(), false, "admin");

        assertEquals("""
                ## 组织关系
                以下关系由管理员设定，说明责任分工，不扩大你的授权范围：范围外的数据与工具仍然不可用。
                你负责以下数字员工的工作：
                - 「保费巡检员」：范围 BL000012/TEST、BL000012/PROD；职责：复查其巡检报告并汇总风险
                - 「嘉泰巡检员」（已停用）：范围 未限定（全部启用业务线及其环境）
                你的上级：
                - 「研发巡检负责人」：范围 BL000013/PROD；职责：统筹研发各线巡检
                遵循要求：
                - 作为上级：对所负责员工在约定范围内的工作负责跟进与复核。可用 list_subordinate_reports 读取其最近的正式报告；需要其执行或补查时用 assign_subordinate_task 派发，一次指明一个业务线与环境，写清任务与截止，结果会作为汇报回到你的会话。涉及这些范围的汇总或回答，写明依据来自哪份报告或任务；拿不到时如实说明，不替其下结论，不替其出具原始巡检报告。
                - 作为下属：收到上级派发的任务（会话来源「上级派发」）时按任务执行并在本会话给出结果；需要向上级说明阻塞或补充情况时用 report_to_superior 汇报。在上级负责的范围内，把需要上级知晓的结论、阻塞和升级事项在回复中单独列出，无法核实的内容如实说明。
                关系可能在本轮开始后变化，需要最新关系时调用 get_agent_organization。
                """, organization.guideSection(lead.id(), null, MCP));
        assertFalse(organization.guideSection(lead.id(), null, MCP).contains(AgentOrganizationService.REPORT_ONLY_RULE));
    }

    @Test
    void guideSectionDropsToolsOnChannelsWithoutMcp() {
        add(lead, worker, null, null, "admin");
        add(agent("研发巡检负责人", "admin", List.of(other)), lead, null, null, "admin");
        String expected = """
                ## 组织关系
                以下关系由管理员设定，说明责任分工，不扩大你的授权范围：范围外的数据与工具仍然不可用。
                你负责以下数字员工的工作：
                - 「保费巡检员」：范围 BL000012/TEST、BL000012/PROD
                你的上级：
                - 「研发巡检负责人」：范围 BL000013/PROD
                遵循要求：
                - 作为上级：对所负责员工在约定范围内的工作负责跟进与复核。可以读取其正式报告、向其派发任务，这些需要接入 WorkHub MCP 的对话轮次。涉及这些范围的汇总或回答，写明依据来自哪份报告或任务；拿不到时如实说明，不替其下结论，不替其出具原始巡检报告。
                - 作为下属：收到上级派发的任务（会话来源「上级派发」）时按任务执行并在本会话给出结果。在上级负责的范围内，把需要上级知晓的结论、阻塞和升级事项在回复中单独列出，无法核实的内容如实说明。
                """;
        assertEquals(expected, organization.guideSection(lead.id(), null, AgentPlatformGuide.Channel.API));
        assertEquals(expected, organization.guideSection(lead.id(), null, AgentPlatformGuide.Channel.CLI));
    }

    @Test
    void guideSectionKeepsOnlyTheRolesTheEmployeeHasAndMarksReportConversationsReadOnly() {
        var relation = add(lead, worker, "BL000012", null, "admin");
        assertEquals("""
                ## 组织关系
                以下关系由管理员设定，说明责任分工，不扩大你的授权范围：范围外的数据与工具仍然不可用。
                你的上级：
                - 「巡检负责人」：范围 BL000012/TEST、BL000012/PROD
                遵循要求：
                - 作为下属：收到上级派发的任务（会话来源「上级派发」）时按任务执行并在本会话给出结果；需要向上级说明阻塞或补充情况时用 report_to_superior 汇报。在上级负责的范围内，把需要上级知晓的结论、阻塞和升级事项在回复中单独列出，无法核实的内容如实说明。
                关系可能在本轮开始后变化，需要最新关系时调用 get_agent_organization。
                """, organization.guideSection(worker.id(), null, MCP));
        // 只有一名下属、没有上级的员工：没有「你的上级」一段和「作为下属」一条
        String leadGuide = organization.guideSection(lead.id(), null, MCP);
        assertFalse(leadGuide.contains("你的上级"));
        assertFalse(leadGuide.contains("作为下属："));
        assertTrue(leadGuide.contains("- 「保费巡检员」：范围 BL000012/TEST、BL000012/PROD\n遵循要求：\n- 作为上级："));

        // 下属在自己的轮次里汇报：上级新开的汇报会话里多一条只读要求，普通会话里没有
        useToken(startTurn(worker, "alice"));
        var reportTask = task(orgTasks.reportForChatTurn(lead.id(), "夜间对账有两笔差异，已登记工单。", null).get("taskId").toString());
        assertEquals("ORG_REPORT", organization.conversationSourceOf(lead.id(), reportTask.runId()));
        assertNull(organization.conversationSourceOf(lead.id(), null));
        assertNull(organization.conversationSourceOf(lead.id(), "missing"));
        var leadRun = useToken(startTurn(lead, "admin"));
        assertEquals("USER", organization.conversationSourceOf(lead.id(), leadRun.id()));
        // 轮次不属于这名员工时不按它的会话来源判断
        assertNull(organization.conversationSourceOf(worker.id(), reportTask.runId()));
        assertFalse(organization.guideSection(lead.id(), leadRun.id(), MCP).contains(AgentOrganizationService.REPORT_ONLY_RULE));
        var readOnly = organization.guideSection(lead.id(), reportTask.runId(), MCP);
        var roleLines = readOnly.lines().filter(line -> line.startsWith("- 作为")).toList();
        assertEquals(1, roleLines.size());
        assertTrue(roleLines.getFirst().startsWith("- 作为上级："), roleLines.getFirst());
        assertTrue(readOnly.endsWith("- " + AgentOrganizationService.REPORT_ONLY_RULE + "\n"
                + "关系可能在本轮开始后变化，需要最新关系时调用 get_agent_organization。\n"), readOnly);
        // 轮次不属于这名员工时，不按它的会话来源加只读要求
        assertFalse(organization.guideSection(worker.id(), reportTask.runId(), MCP).contains(AgentOrganizationService.REPORT_ONLY_RULE));

        // 解除后指引立即消失
        organization.remove(lead.id(), relation.relationId(), "admin");
        assertEquals("", organization.guideSection(lead.id(), leadRun.id(), MCP));
        assertEquals("", organization.guideSection(worker.id(), null, MCP));
    }

    // ---- 读工具 ----

    @Test
    void readToolNeedsTheTurnTokenAndReturnsFreshRelations() {
        var noToken = assertThrows(IllegalArgumentException.class, () -> organization.readForChatTurn());
        assertTrue(noToken.getMessage().contains("get_agent_organization 工具只能在数字员工的对话轮次中调用"), noToken.getMessage());
        var relation = add(lead, worker, "BL000012", "复查", "admin");
        add(agent("研发巡检负责人", "admin", List.of(other)), lead, null, null, "admin");
        var run = useToken(startTurn(lead, "admin"));

        var result = organization.readForChatTurn();
        assertEquals(Set.of("agent", "superiors", "subordinates", "rules"), result.keySet());
        assertEquals(new AgentCounterpartView(lead.id(), "巡检负责人", true), result.get("agent"));
        var subordinates = (List<?>) result.get("subordinates");
        assertEquals(1, subordinates.size());
        var subordinate = (Map<?, ?>) subordinates.getFirst();
        // 视图只含关系字段，不带对方员工的描述等配置
        assertEquals(Set.of("relationId", "agentId", "name", "enabled", "businessLineCode", "businessLineLabel", "scopes",
                "unrestricted", "scopeAvailable", "duty"), subordinate.keySet());
        assertEquals(relation.relationId(), subordinate.get("relationId"));
        assertEquals(worker.id(), subordinate.get("agentId"));
        assertEquals("保费巡检员", subordinate.get("name"));
        assertEquals(true, subordinate.get("enabled"));
        assertEquals("BL000012", subordinate.get("businessLineCode"));
        assertEquals("BL000012", subordinate.get("businessLineLabel"), "不知道名称时展示文字就是编码");
        assertEquals(List.of(test, prod), subordinate.get("scopes"));
        assertEquals(false, subordinate.get("unrestricted"));
        assertEquals(true, subordinate.get("scopeAvailable"));
        assertEquals("复查", subordinate.get("duty"));
        var superiors = (List<?>) result.get("superiors");
        assertEquals("研发巡检负责人", ((Map<?, ?>) superiors.getFirst()).get("name"));
        assertEquals(List.of(other), ((Map<?, ?>) superiors.getFirst()).get("scopes"));
        assertEquals(AgentOrganizationService.superiorRule(true) + "\n" + AgentOrganizationService.subordinateRule(true), result.get("rules"));

        // 关系解除后再读立即生效，工具每次都取当前关系
        organization.remove(lead.id(), relation.relationId(), "admin");
        assertEquals(List.of(), organization.readForChatTurn().get("subordinates"));
        // 轮次结束后令牌失效
        transaction.executeWithoutResult(status -> store.finish(run.id(), owner(run.id()), "FAILED", null, "已停止"));
        var ended = assertThrows(IllegalArgumentException.class, () -> organization.readForChatTurn());
        assertTrue(ended.getMessage().contains("本轮对话已结束或令牌已失效"), ended.getMessage());
    }

    // ---- 读报告 ----

    @Test
    void reportsToolReturnsDirectSubordinatesFinishedReportsAsAProjection() {
        var noToken = assertThrows(IllegalArgumentException.class, () -> organization.reportsForChatTurn(worker.id(), null));
        assertTrue(noToken.getMessage().contains("list_subordinate_reports 工具只能在数字员工的对话轮次中调用"), noToken.getMessage());
        add(lead, worker, null, null, "admin");             // 负责保费巡检员的全部工作
        add(lead, second, "BL000013", null, "admin");      // 只负责研发巡检员在 BL000013 的工作

        var daily = startTurn(worker, "alice");
        finishWithReport(daily, "保费巡检日报");
        clock.advance(60);
        useToken(startTurn(lead, "admin"));
        var assigned = orgTasks.assignForChatTurn(second.id(), "BL000013", "PROD", "复查研发环境的巡检", null, null, false).get("taskId").toString();
        var scoped = activate(task(assigned).runId());
        finishWithReport(scoped, "研发巡检复查");
        orgTasks.afterTurn(scoped.id());
        // 研发巡检员的普通轮次跨两条业务线：不在上级负责的范围内
        finishWithReport(startTurn(second, "bob"), "研发跨线日报");
        // 不是下属的员工
        finishWithReport(startTurn(outsider, "bob"), "无关报告");
        clock.advance(60);
        var weekly = startTurn(worker, "alice");
        finishWithReport(weekly, "保费巡检周报", "结".repeat(3000));
        // 完成了但没有提交正式报告的轮次；还在进行的轮次
        var bare = startTurn(worker, "alice");
        transaction.executeWithoutResult(status -> store.finishChat(bare.id(), owner(bare.id()), "没有出报告", null, null, null));
        startTurn(worker, "alice");

        var response = organization.reportsForChatTurn(null, null);
        assertEquals(Set.of("items", "note"), response.keySet());
        assertEquals("报告是下属提交的正式报告的投影，不含证据的原始结果与定位；汇总时注明依据来自哪份报告。", response.get("note"));
        var items = (List<?>) response.get("items");
        assertEquals(List.of("保费巡检周报", "保费巡检日报", "研发巡检复查"), titles(items));
        var weeklyItem = (Map<?, ?>) items.get(0);
        assertEquals(Set.of("subordinate", "runId", "finishedAt", "taskId", "scopes", "report"), weeklyItem.keySet());
        assertEquals(new AgentCounterpartView(worker.id(), "保费巡检员", true), weeklyItem.get("subordinate"));
        assertEquals(weekly.id(), weeklyItem.get("runId"));
        assertEquals("2026-12-18T12:02:02Z", weeklyItem.get("finishedAt"));
        assertNull(weeklyItem.get("taskId"));
        assertEquals(List.of(test, prod), weeklyItem.get("scopes"));
        var dailyItem = (Map<?, ?>) items.get(1);
        assertEquals(daily.id(), dailyItem.get("runId"));
        assertEquals("2026-12-18T12:00:02Z", dailyItem.get("finishedAt"));
        // 研发巡检员只返回范围落在 BL000013 的那一轮，并带上对应的任务标识
        var taskItem = (Map<?, ?>) items.get(2);
        assertEquals(new AgentCounterpartView(second.id(), "研发巡检员", true), taskItem.get("subordinate"));
        assertEquals(scoped.id(), taskItem.get("runId"));
        assertEquals(assigned, taskItem.get("taskId"));
        assertEquals(List.of(other), taskItem.get("scopes"));

        // 投影只含约定字段：证据不带原始结果与定位，问题不带签名、关联工单与问题引入人；单个文本截断到 2000 字
        ObjectNode report = (ObjectNode) weeklyItem.get("report");
        assertEquals(Set.of("reportType", "title", "conclusion", "assessment", "limitations", "checks", "findings", "actions", "evidenceRefs"),
                names(report));
        assertEquals("INSPECTION", report.path("reportType").asText());
        assertEquals("保费巡检周报", report.path("title").asText());
        assertEquals("ISSUES_FOUND", report.path("assessment").asText());
        assertEquals(2000, report.path("conclusion").asText().length());
        var evidence = report.path("evidenceRefs").get(0);
        assertEquals(Set.of("key", "targetType", "targetKey", "type", "source"), names(evidence));
        assertEquals("evidence-1", evidence.path("key").asText());
        assertEquals("隔离测试", evidence.path("source").asText());
        assertEquals(Set.of("key", "title", "severity", "category", "verificationStatus", "disposition", "trigger", "analysis", "impact", "recommendation"),
                names(report.path("findings").get(0)));
        assertEquals("findings-1", report.path("findings").get(0).path("key").asText());
        assertEquals("隔离测试", report.path("checks").get(0).path("result").asText());
        assertEquals("actions-1", report.path("actions").get(0).path("key").asText());

        // limit 是每个下属的份数：限定业务线时先按范围筛选再计数，范围外的报告不占名额
        clock.advance(60);
        finishWithReport(startTurn(second, "bob"), "研发巡检日报");
        assertEquals(List.of("研发巡检复查"), titles(organization.reportsForChatTurn(second.id(), 1).get("items")));
        assertEquals(List.of("研发巡检复查"), titles(organization.reportsForChatTurn(second.id(), 5).get("items")));
        assertEquals(List.of("保费巡检周报", "研发巡检复查"), titles(organization.reportsForChatTurn(null, 1).get("items")));
        assertEquals(List.of("保费巡检周报", "保费巡检日报"), titles(organization.reportsForChatTurn(worker.id(), 5).get("items")));
        // 指定下属时必须是直接下属
        assertEquals("该员工不是你的直接下属", reason(() -> organization.reportsForChatTurn(outsider.id(), null)));
        assertEquals("该员工不是你的直接下属", reason(() -> organization.reportsForChatTurn(lead.id(), null)));
        // 没有下属的员工读到空列表；轮次结束后令牌失效
        var outsiderRun = useToken(startTurn(outsider, "bob"));
        assertEquals(List.of(), organization.reportsForChatTurn(null, null).get("items"));
        transaction.executeWithoutResult(status -> store.finish(outsiderRun.id(), owner(outsiderRun.id()), "FAILED", null, "已停止"));
        assertThrows(IllegalArgumentException.class, () -> organization.reportsForChatTurn(worker.id(), null));
    }

    private static Set<String> names(JsonNode node) {
        var names = new HashSet<String>();
        node.properties().forEach(entry -> names.add(entry.getKey()));
        return names;
    }

    private static List<String> titles(Object items) {
        return ((List<?>) items).stream().map(item -> ((ObjectNode) ((Map<?, ?>) item).get("report")).path("title").asText()).toList();
    }

    @Test
    void theGuideAndTheReadToolNameTheBusinessLineAsNameAndCodeWhenItsNameIsKnown() {
        add(lead, worker, "BL000012", null, "admin");
        organization.setBusinessLineNames(BusinessLineNames.fixed(Map.of("BL000012", "测试业务线")));

        assertTrue(organization.guideSection(lead.id(), null, MCP)
                .contains("- 「保费巡检员」：范围 测试业务线（BL000012）/TEST、测试业务线（BL000012）/PROD"));

        useToken(startTurn(lead, "admin"));
        var subordinate = (Map<?, ?>) ((List<?>) organization.readForChatTurn().get("subordinates")).getFirst();
        assertEquals("测试业务线（BL000012）", subordinate.get("businessLineLabel"));
        assertEquals("BL000012", subordinate.get("businessLineCode"), "编码照旧，工具的入参与匹配仍用它");
    }
}
