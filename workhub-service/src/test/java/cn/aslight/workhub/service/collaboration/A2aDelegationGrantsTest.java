package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.collaboration.A2a.GrantInput;
import cn.aslight.workhub.model.collaboration.A2a.GrantView;
import cn.aslight.workhub.model.collaboration.A2a.VersionInput;
import cn.aslight.workhub.model.collaboration.Collaboration.Subject;
import cn.aslight.workhub.service.collaboration.CollaborationRules.Rejected;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.security.access.AccessDeniedException;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.List;

import static cn.aslight.workhub.model.collaboration.A2a.*;
import static cn.aslight.workhub.service.collaboration.A2aDelegationGrants.AUDIT_PERMISSION;
import static cn.aslight.workhub.service.collaboration.A2aDelegationGrants.AUDIT_TYPE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 委派授权（REQ-79894896 T-10）：「对端、员工」一条授权，只有协作管理员能建立、修改、删除与确认；
 * 治理开启时文本权限须经另一名管理员确认。对外入口与委派开关打开，对端卡片声明 task 与 alert-summary。
 */
class A2aDelegationGrantsTest extends A2aDelegationTestBase {
    static final List<String> SKILLS = List.of("task", "alert-summary");
    FakeA2aPeer peer;
    AgentDefinitionResponse worker, second;

    @BeforeEach
    void ready() throws Exception {
        open(false, true, true, "");
        peer = new FakeA2aPeer();
        registerPeer(peer, true);
        worker = agent("外联专员", OWNER, List.of(test));
        second = agent("报表专员", COLLEAGUE, List.of(test));
    }

    @AfterEach
    void stopPeer() { peer.close(); }

    /** 被拒绝的调用：类型与原因都对。 */
    private Rejected refused(int status, String expected, Executable call) {
        var rejected = assertThrows(Rejected.class, call);
        assertEquals(status, rejected.status, rejected.getMessage());
        assertEquals(expected, rejected.getMessage());
        return rejected;
    }

    private VersionInput version(long expected) { return new VersionInput(id(), expected, null); }

    private GrantView view(List<GrantView> views, String gid) {
        return views.stream().filter(view -> gid.equals(view.id())).findFirst().orElseThrow();
    }

    /** 治理开启。重新装配后宿主注入的连接不在了，令牌改由配置提供。 */
    private void governanceOn() {
        open(true, true, true, "");
        configToken(ALIAS, TOKEN);
    }

    @Test
    void onlyCollaborationAdminsManageGrantsWhileViewersMayList() {
        var admin = Subject.human(ADMIN);
        String gid = grants.save(admin, peerId, null, grantInput(worker.id(), true, true, SKILLS, 20)).getFirst().id();
        var update = grantInput(1L, worker.id(), true, true, SKILLS, 20);
        // 没有管理权限的用户、只读用户、无权限用户：建立、修改、删除、确认一律拒绝，授权不变。
        for (String user : List.of(OWNER, COLLEAGUE, VIEWER, "outsider")) {
            var who = Subject.human(user);
            assertThrows(AccessDeniedException.class, () -> grants.save(who, peerId, null, grantInput(second.id(), true, true, SKILLS, 20)), user);
            assertThrows(AccessDeniedException.class, () -> grants.save(who, peerId, gid, update), user);
            assertThrows(AccessDeniedException.class, () -> grants.delete(who, peerId, gid, version(1)), user);
            assertThrows(AccessDeniedException.class, () -> grants.confirm(who, peerId, gid, version(1)), user);
        }
        // 受托的数字员工身份一律拒绝。
        var delegated = new Subject(OWNER, worker.id(), team, test);
        for (Executable call : List.<Executable>of(() -> grants.list(delegated, peerId),
                () -> grants.save(delegated, peerId, null, grantInput(second.id(), true, true, SKILLS, 20)),
                () -> grants.delete(delegated, peerId, gid, version(1)), () -> grants.confirm(delegated, peerId, gid, version(1))))
            assertEquals(403, assertThrows(Rejected.class, call).status);
        assertEquals(1, a2a.count("select count(*) from pm_a2a_delegation_grant"));
        assertEquals(1L, a2a.grant(gid, false).version());
        // 持 agent:view 的登录用户可以查看，名称已补全；另一名管理员可以维护。
        var listed = grants.list(Subject.human(VIEWER), peerId);
        assertEquals(gid, listed.getFirst().id());
        assertEquals("外联专员", listed.getFirst().agentName());
        assertEquals(peerId, listed.getFirst().peerId());
        assertTrue(listed.getFirst().enabled());
        assertEquals(ADMIN, listed.getFirst().createdBy());
        clock.advance(1);
        grants.save(Subject.human(SECOND), peerId, gid, update);
        assertEquals(SECOND, a2a.grant(gid, false).updatedBy());
        // 写操作留协作审计与命令收据。
        assertTrue(collaborationAudits().stream().anyMatch("A2A_GRANT_CREATE"::equals));
        assertTrue(collaborationAudits().stream().anyMatch("A2A_GRANT_UPDATE"::equals));
        assertEquals(2, a2a.count("select count(*) from pm_collab_command where action_code like 'A2A_GRANT_%'"));
    }

    @Test
    void grantManagementNeedsTheA2AAndCollaborationSwitches() {
        var admin = Subject.human(ADMIN);
        open(new CollaborationSwitches(true, true, true, false, false), true, true, "");
        refused(503, "A2A 连接未启用", () -> grants.list(Subject.human(VIEWER), peerId));
        refused(503, "A2A 连接未启用", () -> grants.save(admin, peerId, null, grantInput(worker.id(), true, true, SKILLS, 20)));
        open(new CollaborationSwitches(false, false, false, false, false), true, true, "");
        refused(503, "协作能力尚未启用", () -> grants.list(Subject.human(VIEWER), peerId));
        refused(503, "协作能力尚未启用", () -> grants.save(admin, peerId, null, grantInput(worker.id(), true, true, SKILLS, 20)));
        assertEquals(0, a2a.count("select count(*) from pm_a2a_delegation_grant"));
    }

    @Test
    void oneGrantPerPeerAndAgentUntilItIsDeleted() {
        var admin = Subject.human(ADMIN);
        String gid = grants.save(admin, peerId, null, grantInput(worker.id(), true, false, List.of(TASK_SKILL), 5)).getFirst().id();
        refused(409, "该员工在此对端已有一条授权", () -> grants.save(admin, peerId, null, grantInput(worker.id(), false, true, SKILLS, 5)));
        assertEquals(1, a2a.count("select count(*) from pm_a2a_delegation_grant"));
        // 同一员工在另一名管理员手里也只有这一条。
        refused(409, "该员工在此对端已有一条授权", () -> grants.save(Subject.human(SECOND), peerId, null, grantInput(worker.id(), true, true, SKILLS, 5)));
        clock.advance(1);
        // 不存在的授权、别的对端下的授权都不可见。
        refused(404, "协作对象不存在或不可见", () -> grants.delete(admin, peerId, id(), version(1)));
        clock.advance(1);
        assertEquals(List.of(), grants.delete(admin, peerId, gid, version(1)));
        assertEquals(0, a2a.count("select count(*) from pm_a2a_delegation_grant"));
        clock.advance(1);
        assertEquals(1, grants.save(admin, peerId, null, grantInput(worker.id(), true, true, SKILLS, 5)).size());
        assertEquals(List.of("A2A_GRANT_CREATE", "A2A_GRANT_DELETE", "A2A_GRANT_CREATE"),
                collaborationAudits().stream().filter(action -> action.startsWith("A2A_GRANT_")).toList());
    }

    @Test
    void textPermissionNeedsAnotherAdminWhenGovernanceIsOn() {
        governanceOn();
        var admin = Subject.human(ADMIN);
        var created = grants.save(admin, peerId, null, grantInput(worker.id(), true, true, SKILLS, 20)).getFirst();
        String gid = created.id();
        assertFalse(created.textConfirmed());
        assertNull(created.textConfirmedBy());
        assertNull(created.textConfirmedAt());
        // 文本任务要等确认；结构化任务不受影响。
        useToken(startTurn(worker, OWNER));
        assertEquals("文本权限待确认", reason(() -> delegateText("第一项")));
        assertEquals(0, peer.requests.size() - 1);
        assertEquals(SENT, status((String) delegate("peer", ALIAS, "skill", "alert-summary", "input", CollaborationRules.fields("a", 1)).get("taskId")));
        // 建立授权的管理员不能确认；没有管理权限的人与受托身份不能确认。
        refused(403, "建立授权的管理员不能确认文本权限", () -> grants.confirm(admin, peerId, gid, version(1)));
        assertThrows(AccessDeniedException.class, () -> grants.confirm(Subject.human(OWNER), peerId, gid, version(1)));
        assertThrows(AccessDeniedException.class, () -> grants.confirm(Subject.human(VIEWER), peerId, gid, version(1)));
        assertEquals(403, assertThrows(Rejected.class, () -> grants.confirm(new Subject(OWNER, worker.id(), team, test), peerId, gid, version(1))).status);
        assertNull(a2a.grant(gid, false).textConfirmedAt());
        clock.advance(1);
        // 另一名管理员确认后文本任务可以发起。
        var confirmKey = version(1);
        var confirmed = view(grants.confirm(Subject.human(SECOND), peerId, gid, confirmKey), gid);
        assertTrue(confirmed.textConfirmed());
        assertEquals(SECOND, confirmed.textConfirmedBy());
        assertNotNull(confirmed.textConfirmedAt());
        assertEquals(2, confirmed.version());
        clock.advance(1);
        assertEquals(SENT, status(delegateText("第一项")));
        // 已确认后再确认按冲突处理；同一请求键重复提交读收据，不重复记日志。
        clock.advance(1);
        refused(409, "文本权限已确认", () -> grants.confirm(Subject.human(SECOND), peerId, gid, version(2)));
        // 同一请求键重复提交读收据：结果不变，不重复记日志。
        assertEquals(confirmed, view(grants.confirm(Subject.human(SECOND), peerId, gid, confirmKey), gid));
        assertEquals(2L, a2a.grant(gid, false).version());
        verify(audit, times(1)).operation(eq(SECOND), eq(AUDIT_PERMISSION), eq("CONFIRM"), eq(AUDIT_TYPE), eq(gid), contains("confirmed=false"), contains("confirmed=true"), eq("SUCCESS"), isNull(), isNull());
    }

    @Test
    void neitherTheCreatorNorTheAdminWhoLastEnabledTextCanConfirmIt() {
        governanceOn();
        var admin = Subject.human(ADMIN);
        var beta = Subject.human(SECOND);
        String gid = grants.save(admin, peerId, null, grantInput(worker.id(), false, true, SKILLS, 20)).getFirst().id();
        clock.advance(1);
        // beta 修改授权并开启文本：他是最近一次保存文本权限的人，不能自己确认；建立授权的 admin 也不能。
        assertFalse(view(grants.save(beta, peerId, gid, grantInput(1L, worker.id(), true, true, SKILLS, 20)), gid).textConfirmed());
        clock.advance(1);
        refused(403, "启用文本权限的管理员不能确认文本权限", () -> grants.confirm(beta, peerId, gid, version(2)));
        clock.advance(1);
        refused(403, "建立授权的管理员不能确认文本权限", () -> grants.confirm(admin, peerId, gid, version(2)));
        clock.advance(1);
        // 第三名管理员确认。
        var confirmed = view(grants.confirm(Subject.human(THIRD), peerId, gid, version(2)), gid);
        assertTrue(confirmed.textConfirmed());
        assertEquals(THIRD, confirmed.textConfirmedBy());
        // 关闭文本会清除确认；重新开启需要再确认。
        clock.advance(1);
        assertFalse(view(grants.save(admin, peerId, gid, grantInput(3L, worker.id(), false, true, SKILLS, 20)), gid).allowText());
        assertNull(a2a.grant(gid, false).textConfirmedAt());
        clock.advance(1);
        assertFalse(view(grants.save(admin, peerId, gid, grantInput(4L, worker.id(), true, true, SKILLS, 20)), gid).textConfirmed());
        // 这次是建立授权的 admin 开启的文本：他两种身份都占了，只能由别人确认。
        clock.advance(1);
        refused(403, "建立授权的管理员不能确认文本权限", () -> grants.confirm(admin, peerId, gid, version(5)));
        clock.advance(1);
        assertEquals(beta.user(), view(grants.confirm(beta, peerId, gid, version(5)), gid).textConfirmedBy());
        // 文本保持开启的修改沿用已有确认。
        clock.advance(1);
        var kept = view(grants.save(beta, peerId, gid, grantInput(6L, worker.id(), true, true, SKILLS, 10)), gid);
        assertTrue(kept.textConfirmed());
        assertEquals(10, kept.dailyLimit());
        assertEquals(beta.user(), kept.textConfirmedBy());
        assertEquals(7, kept.version());
    }

    @Test
    void governanceOffNeedsNoConfirmation() {
        var admin = Subject.human(ADMIN);
        String gid = grants.save(admin, peerId, null, grantInput(worker.id(), true, true, SKILLS, 20)).getFirst().id();
        var view = view(grants.list(Subject.human(VIEWER), peerId), gid);
        assertTrue(view.textConfirmed());
        assertNull(view.textConfirmedBy());
        refused(409, "治理未开启，文本权限无需确认", () -> grants.confirm(Subject.human(SECOND), peerId, gid, version(1)));
        useToken(startTurn(worker, OWNER));
        assertEquals(SENT, status(delegateText("第一项")));
        // 治理开启后没有确认记录的文本权限要等确认。
        governanceOn();
        assertFalse(view(grants.list(Subject.human(VIEWER), peerId), gid).textConfirmed());
        String dataOnly = created(grants.save(admin, peerId, null, grantInput(second.id(), false, true, SKILLS, 20)), second.id()).id();
        clock.advance(1);
        refused(400, "该授权没有开启文本权限", () -> grants.confirm(Subject.human(SECOND), peerId, dataOnly, version(1)));
    }

    @Test
    void grantInputIsValidatedAgainstThePeerCardAndTheLimits() {
        var admin = Subject.human(ADMIN);
        refused(400, "数字员工不存在", () -> grants.save(admin, peerId, null, grantInput("nobody", true, true, SKILLS, 5)));
        refused(400, "技能 unknown 不在对端卡片的技能清单里，请先核验对端", () -> grants.save(admin, peerId, null, grantInput(worker.id(), true, true, List.of("task", "unknown"), 5)));
        refused(400, "技能标识须是 task，或 1 至 64 位的小写字母、数字、下划线、连字符：Bad Skill",
                () -> grants.save(admin, peerId, null, grantInput(worker.id(), true, true, List.of("Bad Skill"), 5)));
        refused(400, "技能清单不能重复：alert-summary", () -> grants.save(admin, peerId, null, grantInput(worker.id(), true, true, List.of("alert-summary", "alert-summary"), 5)));
        refused(400, "允许结构化任务时须列出至少一个技能", () -> grants.save(admin, peerId, null, grantInput(worker.id(), false, true, List.of(TASK_SKILL), 5)));
        refused(400, "至少允许一种模式：文本或结构化", () -> grants.save(admin, peerId, null, grantInput(worker.id(), false, false, SKILLS, 5)));
        refused(400, "每日上限须在 1 至 1000 之间", () -> grants.save(admin, peerId, null, grantInput(worker.id(), true, false, List.of(TASK_SKILL), 0)));
        refused(400, "每日上限须在 1 至 1000 之间", () -> grants.save(admin, peerId, null, grantInput(worker.id(), true, false, List.of(TASK_SKILL), 1001)));
        refused(400, "有效期须晚于当前时间", () -> grants.save(admin, peerId, null,
                new GrantInput(id(), null, worker.id(), true, false, List.of(TASK_SKILL), 5, clock.instant().minusSeconds(60), true, null)));
        refused(404, "协作对象不存在或不可见", () -> grants.save(admin, id(), null, grantInput(worker.id(), true, false, List.of(TASK_SKILL), 5)));
        assertEquals(0, a2a.count("select count(*) from pm_a2a_delegation_grant"));
        // 对端还没有登记卡片技能时不限制技能；文本授权可以只列 task；可以建立为停用状态并写明原因。
        jdbc.update("update pm_collab_peer set skills_json=null where id=?", peerId);
        var fresh = grants.save(admin, peerId, null, grantInput(worker.id(), false, true, List.of("brand-new"), 5)).getFirst();
        assertEquals(List.of("brand-new"), fresh.skills());
        var disabled = created(grants.save(admin, peerId, null,
                new GrantInput(id(), null, second.id(), true, false, List.of(TASK_SKILL), 5, clock.instant().plus(Duration.ofDays(1)), false, "试用")), second.id());
        assertFalse(disabled.enabled());
        assertEquals(List.of(TASK_SKILL), disabled.skills());
        // 修改：版本不符按冲突处理。
        refused(409, "数据已更新，请刷新后重新核对", () -> grants.save(admin, peerId, fresh.id(), grantInput(9L, worker.id(), true, true, List.of("brand-new"), 5)));
        refused(409, "数据已更新，请刷新后重新核对", () -> grants.delete(admin, peerId, fresh.id(), version(9)));
    }

    @Test
    void operationsAreLoggedWithoutBodiesOrTokens() {
        var admin = Subject.human(ADMIN);
        String gid = grants.save(admin, peerId, null, grantInput(worker.id(), true, true, SKILLS, 20)).getFirst().id();
        verify(audit).operation(eq(ADMIN), eq(AUDIT_PERMISSION), eq("CREATE"), eq(AUDIT_TYPE), eq(gid), isNull(), contains("agent=" + worker.id()), eq("SUCCESS"), isNull(), isNull());
        clock.advance(1);
        grants.save(admin, peerId, gid, grantInput(1L, worker.id(), true, false, List.of(TASK_SKILL), 10));
        clock.advance(1);
        grants.delete(admin, peerId, gid, version(2));
        ArgumentCaptor<String> action = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> before = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> after = ArgumentCaptor.forClass(String.class);
        verify(audit, times(3)).operation(any(), any(), action.capture(), any(), any(), before.capture(), after.capture(), any(), isNull(), isNull());
        assertEquals(List.of("CREATE", "UPDATE", "DELETE"), action.getAllValues());
        for (String text : before.getAllValues()) if (text != null) assertFalse(text.contains(TOKEN));
        for (String text : after.getAllValues()) if (text != null) assertFalse(text.contains(TOKEN));
        // 日志里只有标识、开关与数量。
        String create = after.getAllValues().getFirst();
        assertTrue(create.contains("peer=" + peerId));
        assertTrue(create.contains("text=true"));
        assertTrue(create.contains("dailyLimit=20"));
        assertFalse(create.contains("password"));
    }

    @Test
    void requestsAreIdempotentAndVersioned() {
        var admin = Subject.human(ADMIN);
        var input = grantInput(worker.id(), true, true, SKILLS, 20);
        var first = grants.save(admin, peerId, null, input);
        assertEquals(first, grants.save(admin, peerId, null, input));
        assertEquals(1, a2a.count("select count(*) from pm_a2a_delegation_grant"));
        assertEquals(1, a2a.count("select count(*) from pm_collab_command where action_code='A2A_GRANT_CREATE'"));
        // 同一请求键换了内容：冲突。
        String gid = first.getFirst().id();
        var changed = new GrantInput(input.requestKey(), null, second.id(), true, true, SKILLS, 20, input.validUntil(), true, null);
        refused(409, "同一请求键的内容已变化", () -> grants.save(admin, peerId, null, changed));
        // 修改按 requestKey 幂等、按 expectedVersion 乐观锁。
        clock.advance(1);
        var update = grantInput(1L, worker.id(), true, false, List.of(TASK_SKILL), 10);
        var updated = grants.save(admin, peerId, gid, update);
        assertEquals(2L, view(updated, gid).version());
        assertEquals(updated, grants.save(admin, peerId, gid, update));
        assertEquals(2L, a2a.grant(gid, false).version());
        clock.advance(1);
        refused(409, "数据已更新，请刷新后重新核对", () -> grants.save(admin, peerId, gid, grantInput(1L, worker.id(), true, false, List.of(TASK_SKILL), 5)));
    }
}
