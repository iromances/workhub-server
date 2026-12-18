package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysRoleMapper;
import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.dao.system.WecomContactMapper;
import cn.aslight.workhub.integration.wecom.WecomContactClient;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.WecomDepartmentEntity;
import cn.aslight.workhub.model.system.WecomMemberEntity;
import cn.aslight.workhub.model.system.WecomSyncResponse;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** REQ-1c3cc2f0：通讯录同步的变更计划、保护线和入口行为。落库由 {@link WecomContactSyncStoreTest} 覆盖。 */
class WecomContactSyncServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 18, 16, 0);
    private static final WecomUserLinkService.Credential CREDENTIAL = new WecomUserLinkService.Credential("corp", "secret");

    private final WecomUserLinkService credentialSource = mock(WecomUserLinkService.class);
    private final WecomContactClient client = mock(WecomContactClient.class);
    private final WecomContactMapper contactMapper = mock(WecomContactMapper.class);
    private final SysUserMapper userMapper = mock(SysUserMapper.class);
    private final SysRoleMapper roleMapper = mock(SysRoleMapper.class);
    private final WecomContactSyncStore store = mock(WecomContactSyncStore.class);
    private final WecomContactSyncService service = new WecomContactSyncService(
            credentialSource, client, contactMapper, userMapper, roleMapper, store);

    @Test
    void firstSyncClassifiesEveryEmployedMember() {
        SyncPlan.State state = new SyncPlan.State(List.of(), List.of(member("20099", "离职", true), member("20098", "已停用", true),
                member("20097", "管理员", true), member("20096", "早已离开", false)),
                Map.of(), byUserid(accounts(
                        account(10, "cairui", "蔡锐", "20163", "ACTIVE", false),
                        account(9, "user9", "离职", "20099", "ACTIVE", false),
                        account(11, "user11", "已停用", "20098", "DISABLED", false),
                        account(1, "admin", "管理员", "20097", "ACTIVE", false),
                        account(8, "gone", "钱七", "20004", "ACTIVE", true))),
                List.of(account(5, "yinjun", "尹军", null, "ACTIVE", false), account(6, "zhangwei", "张伟", null, "ACTIVE", false),
                        account(7, "zhangwei2", "张伟", null, "DISABLED", false)),
                new HashSet<>(List.of("admin", "w001")));

        SyncPlan plan = WecomContactSyncService.plan(
                List.of(department(1L, "总部", null), department(2L, "研发", 1L)),
                List.of(member("20163", "蔡锐", 1, 1L, 2L), member("20001", "尹军", 1, 2L), member("20002", "王五", 4),
                        member("w001", "赵六", 1), member("20003", "张伟", 1), member("20004", "钱七", 1)),
                state, 8L, NOW);

        assertEquals(List.of(1L, 2L), plan.newDepartments().stream().map(WecomDepartmentEntity::getId).toList());
        assertEquals(6, plan.newMembers().size(), "已关联的成员同样第一次进入镜像表");
        assertEquals(List.of("20163", "20001"), plan.linkChangedUserids(), "有部门的在职成员都写部门关系");
        assertEquals(Map.of("20163", List.of(1L, 2L), "20001", List.of(2L)), plan.links(), "没有部门的成员不写部门关系");
        assertEquals(List.of("20099", "20098", "20097"), plan.leftUserids(), "原本就是离开状态的不重复计算");
        assertEquals(List.of(new WecomContactSyncStore.Disable(9L, "20099")), plan.toDisable(),
                "已停用的账号和内置管理员不在停用名单里");
        assertEquals(List.of(new WecomContactSyncStore.NewAccount("20002", "王五", "w20002"),
                new WecomContactSyncStore.NewAccount("w001", "赵六", "w001-2")), plan.toCreate(),
                "纯数字 userid 加 w 前缀，用户名已被占用时追加序号");
        assertEquals(List.of(new SyncPlan.SuggestedLink("20001", "尹军", 5L, "yinjun")), plan.suggestedLinks());
        assertEquals(List.of(new WecomSyncResponse.Preview("20003", "张伟", "MANUAL")), plan.ambiguous(),
                "未关联账号里有两个张伟，无法确定对应关系，不建号");
        assertFalse(plan.disableGuarded());
        assertEquals(2, plan.departmentCount());
        assertEquals(6, plan.memberCount());
        assertEquals(2, plan.warnings().size(), "同名无法对应的成员、被已删除账号占用的 userid 各一条");
        assertTrue(plan.warnings().get(1).contains("20004"), "被已删除账号占用的 userid 要报出来");
    }

    @Test
    void runningTheSameDataAgainPlansNoWrites() {
        SyncPlan first = WecomContactSyncService.plan(List.of(department(1L, "总部", null)),
                List.of(member("20001", "尹军", 1, 1L), member("20002", "王五", 1, 1L)), emptyState(List.of(
                        account(5, "yinjun", "尹军", null, "ACTIVE", false)), List.of("admin", "yinjun")), 8L, NOW);

        List<SysUserEntity> accounts = new ArrayList<>(List.of(
                account(5, "yinjun", "尹军", null, "ACTIVE", false), account(100, "w20002", "王五", "20002", "ACTIVE", false)));
        SyncPlan.State afterFirstRun = new SyncPlan.State(first.newDepartments(), first.newMembers(), linkSets(first.links()),
                Map.of("20002", accounts.get(1)), List.of(accounts.get(0)), Set.of("admin", "yinjun", "w20002"));

        SyncPlan second = WecomContactSyncService.plan(List.of(department(1L, "总部", null)),
                List.of(member("20001", "尹军", 1, 1L), member("20002", "王五", 1, 1L)), afterFirstRun, 8L, NOW.plusMinutes(10));

        assertTrue(second.newDepartments().isEmpty());
        assertTrue(second.changedDepartments().isEmpty());
        assertTrue(second.newMembers().isEmpty());
        assertTrue(second.changedMembers().isEmpty(), "没有变化的成员行不重写");
        assertTrue(second.linkChangedUserids().isEmpty());
        assertTrue(second.leftUserids().isEmpty());
        assertTrue(second.toCreate().isEmpty());
        assertTrue(second.toDisable().isEmpty());
        assertEquals(1, second.suggestedLinks().size(), "管理员还没确认的关联建议继续提示");
        assertTrue(second.warnings().isEmpty());
    }

    @Test
    void changedMembersAreRewrittenAndReturningMembersBecomeActiveAgain() {
        WecomMemberEntity stale = member("20001", "旧名字", true);
        stale.setPosition("旧职务");
        SyncPlan.State state = new SyncPlan.State(List.of(mirrorDepartment(1L, "旧名称")), List.of(stale),
                Map.of("20001", Set.of(1L)), Map.of(), List.of(), Set.of());

        SyncPlan plan = WecomContactSyncService.plan(List.of(department(1L, "新名称", null)),
                List.of(member("20001", "新名字", 1, 2L)), state, 8L, NOW);

        assertEquals("新名称", plan.changedDepartments().getFirst().getName());
        WecomMemberEntity changed = plan.changedMembers().getFirst();
        assertEquals("新名字", changed.getName());
        assertEquals("工程师", changed.getPosition());
        assertEquals(List.of("20001"), plan.linkChangedUserids());
        assertTrue(plan.newMembers().isEmpty());
    }

    @Test
    void massDisappearanceSkipsDisablingButSmallDeparturesDoNot() {
        List<WecomMemberEntity> previous = new ArrayList<>();
        List<SysUserEntity> accounts = new ArrayList<>();
        Map<String, SysUserEntity> byUserid = new HashMap<>();
        for (int index = 1; index <= 10; index++) {
            String userid = "200" + index;
            previous.add(member(userid, "成员" + index, true));
            SysUserEntity account = account(index, "user" + index, "成员" + index, userid, "ACTIVE", false);
            accounts.add(account);
            byUserid.put(userid, account);
        }
        SyncPlan.State state = new SyncPlan.State(List.of(), previous, Map.of(), byUserid, List.of(), Set.of());

        SyncPlan guarded = WecomContactSyncService.plan(List.of(), List.of(), state, 8L, NOW);
        SyncPlan small = WecomContactSyncService.plan(List.of(),
                previous.subList(1, 10).stream().map(row -> member(row.getWecomUserid(), row.getName(), 1)).toList(),
                state, 8L, NOW);

        assertTrue(guarded.disableGuarded(), "10 人全部消失达到 max(5, 30%×10) 的保护线");
        assertEquals(0, guarded.disabledCount());
        assertEquals(10, guarded.toDisable().size());
        assertTrue(guarded.warnings().getFirst().contains("保护线"));
        assertFalse(small.disableGuarded());
        assertEquals(List.of(new WecomContactSyncStore.Disable(1L, "2001")), small.toDisable());
    }

    @Test
    void suggestionsNeedAClearCounterpart() {
        List<SysUserEntity> unlinked = List.of(account(3, "zhangsan", "张三丰", null, "ACTIVE", false),
                account(4, "lisi", "李四", null, "ACTIVE", false), account(6, "lisi2", "李四", null, "ACTIVE", false),
                account(7, "zhangwei", "张伟", null, "ACTIVE", false));
        SyncPlan.State state = emptyState(unlinked, List.of("admin"));

        SyncPlan plan = WecomContactSyncService.plan(List.of(),
                List.of(member("zhangsan", "张三", 1), member("20009", "张三", 1), member("20010", "李四", 1),
                        member("20011", "张伟", 1), member("20012", "张伟", 1)),
                state, 8L, NOW);

        assertEquals(List.of(new SyncPlan.SuggestedLink("zhangsan", "张三", 3L, "zhangsan")), plan.suggestedLinks(),
                "账号名等于企微 userid 时不需要姓名唯一");
        assertEquals(List.of(new WecomContactSyncStore.NewAccount("20009", "张三", "w20009")), plan.toCreate(),
                "同名里没被认领的那个成员是另一个人，正常建号");
        assertEquals(List.of("20010", "20011", "20012"), plan.ambiguous().stream()
                .map(WecomSyncResponse.Preview::userid).toList(),
                "同名成员不止一个、或同名的未关联账号不止一个，都不给建议也不建号");
        assertTrue(plan.warnings().getFirst().contains("无法确定对应关系"));
    }

    @Test
    void builtInAdminIsNeverLinkedCreatedOrDisabled() {
        SysUserEntity admin = account(1, "admin", "张三", null, "ACTIVE", false);
        SysUserEntity boundAdmin = account(1, "admin", "管理员", "20001", "ACTIVE", false);
        SyncPlan.State state = new SyncPlan.State(List.of(), List.of(member("20001", "管理员", true)),
                Map.of(), Map.of("20001", boundAdmin), List.of(admin), Set.of("admin"));

        SyncPlan plan = WecomContactSyncService.plan(List.of(), List.of(member("20002", "张三", 1)), state, 8L, NOW);

        assertTrue(plan.suggestedLinks().isEmpty(), "admin 不参与候选");
        assertEquals(List.of(new WecomContactSyncStore.NewAccount("20002", "张三", "w20002")), plan.toCreate());
        assertTrue(plan.toDisable().isEmpty(), "即使 admin 被误填了企微 userid，也不由同步停用");
    }

    @Test
    void dryRunWritesNothingAndCountsMatchThePlan() {
        when(credentialSource.credential()).thenReturn(CREDENTIAL);
        when(client.departments("corp", "secret")).thenReturn(List.of(department(1L, "总部", null)));
        when(client.members("corp", "secret")).thenReturn(List.of(member("20001", "尹军", 1), member("20002", "王五", 1)));
        when(contactMapper.findMembersWithDepartments(any())).thenReturn(List.of());

        WecomSyncResponse response = service.sync(true);

        assertTrue(response.dryRun());
        assertEquals(1, response.departmentCount());
        assertEquals(2, response.memberCount());
        assertEquals(2, response.created());
        assertEquals(0, response.disabled());
        assertEquals(List.of("CREATE", "CREATE"), response.preview().stream().map(WecomSyncResponse.Preview::action).toList());
        verifyNoInteractions(store);
        verify(roleMapper).findByCode("NORMAL_USER");
    }

    @Test
    void realRunAppliesThePlanOnceAndSecondRunIsConcurrentSafe() {
        when(credentialSource.credential()).thenReturn(CREDENTIAL);
        when(client.departments("corp", "secret")).thenReturn(List.of());
        when(client.members("corp", "secret")).thenReturn(List.of());
        when(contactMapper.findMembersWithDepartments(any())).thenReturn(List.of());

        WecomSyncResponse response = service.sync(false);

        assertFalse(response.dryRun());
        verify(store).apply(any(SyncPlan.class));
        verify(contactMapper, never()).markMembersLeft(any());
    }

    @Test
    void aSecondRunWhileOneIsInProgressIsRejected() {
        when(credentialSource.credential()).thenReturn(CREDENTIAL);
        when(client.departments("corp", "secret")).thenAnswer(invocation -> {
            var error = assertThrows(IllegalArgumentException.class, () -> service.sync(true));
            assertEquals("企微通讯录同步进行中，请稍后再试", error.getMessage());
            return List.of();
        });
        when(client.members(anyString(), anyString())).thenReturn(List.of());
        when(contactMapper.findMembersWithDepartments(any())).thenReturn(List.of());

        service.sync(true);

        verifyNoInteractions(store);
    }

    @Test
    void scheduledRunSkipsWithoutCredentialsAndWrapsProviderFailures() {
        service.runScheduled();
        verifyNoInteractions(client, contactMapper, store);

        when(credentialSource.findCredential()).thenReturn(CREDENTIAL);
        when(contactMapper.findMembers()).thenReturn(List.of(member("20001", "尹军", true)));
        when(credentialSource.credential()).thenReturn(CREDENTIAL);
        when(client.departments("corp", "secret")).thenThrow(new IllegalArgumentException("企微请求失败，请稍后重试"));
        var error = assertThrows(IllegalStateException.class, service::runScheduled);

        assertEquals("企微请求失败，请稍后重试", error.getMessage());
    }

    @Test
    void scheduledRunRefusesToPerformTheFirstSyncItself() {
        when(credentialSource.findCredential()).thenReturn(CREDENTIAL);
        when(contactMapper.findMembers()).thenReturn(List.of());

        var error = assertThrows(IllegalStateException.class, service::runScheduled);

        assertEquals(WecomContactSyncService.FIRST_RUN_REQUIRED, error.getMessage());
        verifyNoInteractions(client, store); // 首次同步会成批建号，只能由管理员预览后确认，定时任务不自动做
    }

    @Test
    void userNamesFollowTheAccountRule() {
        assertEquals("zhangsan", WecomContactSyncService.userNameFor("zhangsan", name -> false));
        assertEquals("a-b.c_d", WecomContactSyncService.userNameFor("a-b.c_d", name -> false));
        assertEquals("w20163", WecomContactSyncService.userNameFor("20163", name -> false), "纯数字不能当用户名");
        assertEquals("w", WecomContactSyncService.userNameFor("张三", name -> false));
        assertEquals("w20163-2", WecomContactSyncService.userNameFor("20163", "w20163"::equals));
        assertEquals("w20163-3", WecomContactSyncService.userNameFor("20163", name -> name.equals("w20163") || name.equals("w20163-2")));
        String longName = WecomContactSyncService.userNameFor("9".repeat(80), name -> false);
        assertTrue(longName.matches("^[A-Za-z][A-Za-z0-9._-]*$") && longName.length() <= 60, "留出追加序号的空间");
    }

    private static SyncPlan.State emptyState(List<SysUserEntity> unlinked, List<String> userNames) {
        return new SyncPlan.State(List.of(), List.of(), Map.of(), Map.of(), unlinked, new HashSet<>(userNames));
    }

    private static List<SysUserEntity> accounts(SysUserEntity... accounts) {
        return List.of(accounts);
    }

    private static Map<String, SysUserEntity> byUserid(List<SysUserEntity> accounts) {
        Map<String, SysUserEntity> byUserid = new HashMap<>();
        accounts.stream().filter(account -> account.getWecomUserid() != null)
                .forEach(account -> byUserid.put(account.getWecomUserid(), account));
        return byUserid;
    }

    private static Map<String, Set<Long>> linkSets(Map<String, List<Long>> links) {
        Map<String, Set<Long>> sets = new HashMap<>();
        links.forEach((userid, departmentIds) -> sets.put(userid, new TreeSet<>(departmentIds)));
        return sets;
    }

    private static WecomDepartmentEntity mirrorDepartment(Long id, String name) {
        WecomDepartmentEntity department = new WecomDepartmentEntity();
        department.setId(id);
        department.setName(name);
        return department;
    }

    private static SysUserEntity account(Number id, String userName, String displayName, String wecomUserid, String status,
                                         boolean deleted) {
        SysUserEntity account = new SysUserEntity();
        account.setId(id.longValue());
        account.setUserName(userName);
        account.setDisplayName(displayName);
        account.setWecomUserid(wecomUserid);
        account.setStatus(status);
        account.setDeleted(deleted);
        return account;
    }

    private static WecomContactClient.Department department(Long id, String name, Long parentId) {
        return new WecomContactClient.Department(id, name, parentId, 0);
    }

    private static WecomContactClient.Member member(String userid, String name, int status, Long... departmentIds) {
        return new WecomContactClient.Member(userid, name, "工程师", status, departmentIds.length == 0 ? null : departmentIds[0],
                List.of(departmentIds));
    }

    private static WecomMemberEntity member(String userid, String name, boolean active) {
        WecomMemberEntity member = new WecomMemberEntity();
        member.setWecomUserid(userid);
        member.setName(name);
        member.setActive(active);
        return member;
    }
}
