package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.integration.wecom.WecomContactClient;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.intake.WecomApprovalSyncStateEntity;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** REQ-1a5980f6：页面列表改查同步表后的查询行为，跑生产 Mapper SQL（H2）。 */
class WecomApprovalSearchTest extends WecomApprovalSyncTestBase {
    private static final String GROUP = "wecom.approval";
    private static final long DAY = 86400;

    private final SysConfigService config = mock(SysConfigService.class);
    private final WecomApprovalClient client = mock(WecomApprovalClient.class);
    private final WecomContactClient contactClient = mock(WecomContactClient.class);
    private WecomApprovalService service;

    @BeforeEach
    void setUp() {
        service = new WecomApprovalService(client, new WecomApprovalAccess(config, new WecomApprovalDirectory(contactClient)),
                intakeRecords, mapper, null, mock(UserMapper.class), mock(WecomApprovalAttachments.class));
        when(config.findPlainValue(GROUP, "enabled")).thenReturn("true");
        when(config.findPlainValue(GROUP, "developmentTemplateId")).thenReturn("dev");
        when(config.findPlainValue(GROUP, "operationsTemplateId")).thenReturn("ops");
        when(config.requirePlainValue(GROUP, "corpId")).thenReturn(CORP);
        when(config.requireSecretValue(GROUP, "secret")).thenReturn("mock-only");
    }

    @Test
    void listsFromSyncTableWithoutCallingWecom() {
        long a = seedApproval("A", "DEVELOPMENT", NOW - 100, 1, NOW);
        seedApprover(a, "u1");
        seedApprover(a, "u2");
        long b = seedApproval("B", "DEVELOPMENT", NOW - 200, 2, NOW);
        seedApprover(b, "u1");
        seedApproval("C", "OPERATIONS", NOW - 300, 2, NOW);
        seedApproval("E", "DEVELOPMENT", NOW - 400, 3, NOW);
        seedApproval("F", "DEVELOPMENT", NOW - 1000, 1, NOW);
        seedIntake("WECOM:" + CORP + ":B", null, 0);
        seedUser("zhangsan", "张三", "u1");
        when(config.findPlainValue(GROUP, "user.u2")).thenReturn("配置里的名字");

        var page = service.search(new WecomApproval.Search(null, NOW - 350, NOW, null), "tester");

        assertEquals(List.of("A", "B", "C"), codes(page), "只列审批中和已通过、时间范围内的单，提单时间倒序");
        assertEquals(List.of(false, true, false),
                page.items().stream().map(WecomApproval.Summary::alreadyImported).toList());
        assertEquals("模板DEVELOPMENT", page.items().getFirst().templateName());
        assertEquals("申请人A", page.items().getFirst().applicant());
        assertEquals(NOW - 100, page.items().getFirst().applyTime());
        assertEquals(List.of(new WecomApproval.Approver("u1", "张三"), new WecomApproval.Approver("u2", "配置里的名字")),
                page.approvers(), "显示名先取 WorkHub 用户，再取管理员维护的映射；已驳回的单不计入");
        assertNull(page.me(), "当前账号没绑企微账号");
        assertEquals(new WecomApproval.SyncState(null, null, null, true, null, false), page.sync(), "从没同步过");
        verifyNoInteractions(client);
    }

    @Test
    void transferredApprovalIsPendingForNewApproverAfterDeletion() {
        long id = seedApproval("001", "DEVELOPMENT", NOW - 100, 1, NOW);
        seedApprover(id, "new-user");
        seedUser("receiver", "接收人", "new-user");
        seedUser("other", "其他人", "other-user");
        seedIntake("WECOM:" + CORP + ":001", "001", 1);
        when(client.detail(CORP, "mock-only", "001")).thenReturn(new ObjectMapper().readTree("""
                {"sp_no":"001","sp_status":1,"template_id":"dev","apply_time":1710000023,
                 "apply_data":{"contents":[{"control":"Textarea","title":[{"text":"需求描述"}],
                                            "value":{"text":"转交的需求"}}]}}
                """));
        var pending = new WecomApproval.Search(null, NOW - 350, NOW, null, false, null, true);
        var collected = new WecomApproval.Search(null, NOW - 350, NOW, null, true, null, true);

        assertEquals(List.of("001"), codes(service.search(pending, "receiver")));
        assertTrue(service.search(pending, "other").items().isEmpty());
        assertTrue(service.search(collected, "receiver").items().isEmpty());
        assertFalse(service.preview("001", "receiver", true).summary().alreadyImported());
        assertFalse(service.lookup("001").summary().alreadyImported());

        seedIntake(null, "001", 0);
        assertTrue(service.search(pending, "receiver").items().isEmpty());
        assertEquals(List.of("001"), codes(service.search(collected, "receiver")));
        assertTrue(service.preview("001", "receiver", true).summary().alreadyImported());
        assertTrue(service.lookup("001").summary().alreadyImported());
    }

    @Test
    void paginatesByKeysetAndBindsCursorToEveryFilter() {
        for (int i = 1; i <= 23; i++) {
            seedApproval(String.format("R%02d", i), "DEVELOPMENT", NOW - i * 10, 2, NOW);
        }
        long tieLow = seedApproval("T1", "DEVELOPMENT", NOW - 1000, 2, NOW);
        seedApproval("T2", "DEVELOPMENT", NOW - 1000, 2, NOW);
        assertTrue(tieLow > 0);

        var first = service.search(new WecomApproval.Search("DEVELOPMENT", NOW - 1100, NOW, null), "tester");
        assertEquals(10, first.items().size());
        assertEquals(List.of("R01", "R02", "R03", "R04", "R05", "R06", "R07", "R08", "R09", "R10"), codes(first));
        assertNotNull(first.nextCursor());
        var second = service.search(new WecomApproval.Search("DEVELOPMENT", NOW - 1100, NOW, first.nextCursor()), "tester");
        assertEquals(List.of("R11", "R12", "R13", "R14", "R15", "R16", "R17", "R18", "R19", "R20"), codes(second));
        assertNotNull(second.nextCursor());
        var third = service.search(new WecomApproval.Search("DEVELOPMENT", NOW - 1100, NOW, second.nextCursor()), "tester");
        assertEquals(List.of("R21", "R22", "R23", "T2", "T1"), codes(third), "同一提单时间 id 大的在前");
        assertNull(third.nextCursor());

        String cursor = first.nextCursor();
        String expired = "列表已过期，请重新查询";
        assertEquals(expired, assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search("DEVELOPMENT", NOW - 1100, NOW, cursor), "intake-user")).getMessage());
        assertEquals(expired, assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search("DEVELOPMENT", NOW - 1100, NOW, cursor, false), "tester")).getMessage());
        assertEquals(expired, assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search("DEVELOPMENT", NOW - 1100, NOW, cursor, null, "u1", false), "tester")).getMessage(),
                "换了审批人条件后旧游标失效");
        assertEquals(expired, assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search(null, NOW - 1100, NOW, cursor), "tester")).getMessage());
        assertEquals(expired, assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search("DEVELOPMENT", NOW - 500, NOW, cursor), "tester")).getMessage());
        assertEquals(expired, assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search("DEVELOPMENT", NOW - 1100, NOW, "not-a-page"), "tester")).getMessage());
    }

    /** REQ-84c3c058：开始与结束都缺省表示不限时间（页面清除申请时间），其余时间口径维持现状。基类 NOW 在未来，这里的提单时间按真实时钟造。 */
    @Test
    void searchesAllTimeWhenBothBoundsAreAbsent() {
        long today = Instant.now().getEpochSecond();
        seedApproval("NEW", "DEVELOPMENT", today - 100, 2, NOW);
        long old = seedApproval("OLD", "DEVELOPMENT", today - 100 * DAY, 2, NOW);
        seedApprover(old, "u1");
        seedUser("intake-user", "石浩", "u1");
        seedApproval("REJ", "DEVELOPMENT", today - 50, 3, NOW);

        var all = service.search(new WecomApproval.Search(null, null, null, null), "tester");
        assertEquals(List.of("NEW", "OLD"), codes(all), "不限时间按提单时间倒序返回全部合法状态的单");

        var mine = service.search(new WecomApproval.Search(null, null, null, null, null, null, true), "intake-user");
        assertEquals(List.of("OLD"), codes(mine), "不限时间与审批人筛选可以叠加");
        assertEquals("请选择不超过 31 天的有效时间范围", assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search(null, NOW - 32 * DAY, NOW, null), "tester")).getMessage(),
                "显式范围仍受 31 天限制");

        for (int i = 1; i <= 11; i++) {
            seedApproval(String.format("P%02d", i), "DEVELOPMENT", today - i * DAY, 2, NOW);
        }
        var first = service.search(new WecomApproval.Search(null, null, null, null), "tester");
        assertEquals(10, first.items().size());
        assertNotNull(first.nextCursor());
        var second = service.search(new WecomApproval.Search(null, null, null, first.nextCursor()), "tester");
        assertEquals(List.of("P10", "P11", "OLD"), codes(second), "不限时间的游标可续页");

        String expired = "列表已过期，请重新查询";
        assertEquals(expired, assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search(null, NOW - 350, NOW, first.nextCursor()), "tester")).getMessage(),
                "显式时间与不限时间的游标不通用");
        verifyNoInteractions(client);
    }

    @Test
    void mineOnlyResolvesTheSignedInUserAndFallsBackWhenUnbound() {
        long a = seedApproval("A", "DEVELOPMENT", NOW - 100, 1, NOW);
        seedApprover(a, "u1");
        long b = seedApproval("B", "DEVELOPMENT", NOW - 200, 2, NOW);
        seedApprover(b, "u2");
        seedApproval("C", "DEVELOPMENT", NOW - 300, 2, NOW);
        seedUser("intake-user", "石浩", "u1");
        seedUser("idle", "闲人", "u9");
        var range = new WecomApproval.Search(null, NOW - 350, NOW, null);

        var mine = service.search(new WecomApproval.Search(null, NOW - 350, NOW, null, null, null, true), "intake-user");
        assertEquals(List.of("A"), codes(mine), "按当前登录人绑定的企微账号筛选");
        assertEquals(new WecomApproval.Approver("u1", "石浩"), mine.me());

        var explicit = service.search(new WecomApproval.Search(null, NOW - 350, NOW, null, null, "u2", false), "intake-user");
        assertEquals(List.of("B"), codes(explicit));
        assertEquals(new WecomApproval.Approver("u1", "石浩"), explicit.me(), "不带 mineOnly 时仍告诉前端我是谁");

        var both = service.search(new WecomApproval.Search(null, NOW - 350, NOW, null, null, "u2", true), "intake-user");
        assertEquals(List.of("A"), codes(both), "mineOnly 优先于 approverUserid");

        var unbound = service.search(new WecomApproval.Search(null, NOW - 350, NOW, null, null, null, true), "tester");
        assertEquals(List.of("A", "B", "C"), codes(unbound), "没绑定时按全部返回");
        assertNull(unbound.me());

        var idle = service.search(new WecomApproval.Search(null, NOW - 350, NOW, null, null, null, true), "idle");
        assertTrue(idle.items().isEmpty(), "绑定了但这段时间没有轮到我：空列表");
        assertEquals(new WecomApproval.Approver("u9", "闲人"), idle.me());

        assertEquals(List.of("A", "B", "C"), codes(service.search(range, "tester")));
        // REQ-47e72fa4 v1.1：不再按账号设限，任何登录账号都能查
        assertEquals(List.of("A", "B", "C"), codes(service.search(range, "stranger")));
        verifyNoInteractions(client);
    }

    @Test
    void rejectsUnknownTemplateInvalidAccountAndOutOfRangeDates() {
        assertEquals("当前审批模板未启用", assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search("RETIRED", NOW - 350, NOW, null), "tester")).getMessage());
        assertEquals("审批人账号无效", assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search(null, NOW - 350, NOW, null, null, "张三", false), "tester")).getMessage());
        assertEquals("请选择不超过 31 天的有效时间范围", assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search(null, NOW - 32 * DAY, NOW, null), "tester")).getMessage());
        assertEquals("请选择不超过 31 天的有效时间范围", assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search(null, NOW, NOW, null), "tester")).getMessage());
        when(config.findPlainValue(GROUP, "enabled")).thenReturn(null);
        assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search(null, NOW - 350, NOW, null), "tester"), "未启用时沿用既有报错");
    }

    @Test
    void reportsSyncStateFromTheStateRow() {
        var state = new WecomApprovalSyncStateEntity();
        state.setCorpId(CORP);
        state.setHistorySince(NOW - 365 * DAY);
        state.setHistoryCoveredUntil(NOW - 10 * DAY);
        mapper.insertState(state);
        mapper.updateHistory(state);
        mapper.finishRun(CORP, NOW - 60, "SUCCESS", "新增 3，更新 1，失败 0；历史回溯至 2026-12-07");
        mapper.acquireLease(CORP, "other", NOW + 90, NOW);
        var request = new WecomApproval.Search("DEVELOPMENT", NOW - 350, NOW, null);

        var running = service.search(request, "tester").sync();
        assertEquals(NOW - 60, running.lastFinishedAt());
        assertEquals("SUCCESS", running.lastStatus());
        assertEquals("新增 3，更新 1，失败 0；历史回溯至 2026-12-07", running.lastMessage());
        assertFalse(running.historyComplete());
        assertEquals(NOW - 10 * DAY, running.historyCoveredUntil());
        assertTrue(running.running(), "租约未被释放即视为同步进行中");

        mapper.releaseLease(CORP, "other");
        assertFalse(service.search(request, "tester").sync().running());

        mapper.updateHistory(state(NOW - 365 * DAY, NOW - 365 * DAY));
        assertTrue(service.search(request, "tester").sync().historyComplete());
    }

    /** REQ-c90e9b73：审批人下拉里不在 WorkHub 建过号、也没配映射的人，用企微通讯录里的姓名；通讯录里也没有的用 userid 本身。 */
    @Test
    void approverOptionsFallBackToTheWecomDirectoryNames() {
        long a = seedApproval("A", "DEVELOPMENT", NOW - 100, 1, NOW);
        seedApprover(a, "u7");
        seedApprover(a, "u8");
        doReturn(List.of(new WecomContactClient.Member("u7", "王五", null, 1, null, List.of())))
                .when(contactClient).members(CORP, "mock-only");
        var request = new WecomApproval.Search(null, NOW - 350, NOW, null);

        var page = service.search(request, "tester");

        assertEquals(List.of(new WecomApproval.Approver("u7", "王五"), new WecomApproval.Approver("u8", "u8")), page.approvers());
        assertEquals(List.of("A"), codes(page));
        verify(contactClient, times(1)).members(CORP, "mock-only");
        verifyNoInteractions(client);
    }

    private static WecomApprovalSyncStateEntity state(long since, long covered) {
        var state = new WecomApprovalSyncStateEntity();
        state.setCorpId(CORP);
        state.setHistorySince(since);
        state.setHistoryCoveredUntil(covered);
        return state;
    }

    private static List<String> codes(WecomApproval.Page page) {
        return page.items().stream().map(WecomApproval.Summary::approvalCode).toList();
    }
}
