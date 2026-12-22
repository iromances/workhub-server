package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.integration.wecom.WecomContactClient;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** REQ-c90e9b73：审批单显示名的取名顺序——管理员映射、企微通讯录、调用方给的兜底。 */
class WecomApprovalAccessTest {
    private static final String GROUP = "wecom.approval";
    private static final WecomApprovalAccess.Scope SCOPE = new WecomApprovalAccess.Scope("demo", "mock-only", Map.of());

    private final SysConfigService config = mock(SysConfigService.class);
    private final WecomContactClient client = mock(WecomContactClient.class);
    private final WecomApprovalAccess access = new WecomApprovalAccess(config, new WecomApprovalDirectory(client));

    @Test
    void prefersTheMappingMaintainedByTheAdmin() {
        directory("u1", "张三", 8L, "研发部");
        doReturn(" 配置里的名字 ").when(config).findPlainValue(GROUP, "user.u1");
        doReturn("配置里的部门").when(config).findPlainValue(GROUP, "department.8");

        assertEquals("配置里的名字", access.displayName(SCOPE, "user", "u1", "待核实"));
        assertEquals("配置里的部门", access.displayName(SCOPE, "department", "8", "待核实"));
    }

    @Test
    void resolvesUsersAndDepartmentsFromTheWecomDirectory() {
        directory("u1", "张三", 8L, "研发部");

        assertEquals("张三", access.displayName(SCOPE, "user", "u1", "待核实"), "申请人：userid → 姓名");
        assertEquals("研发部", access.displayName(SCOPE, "department", "8", "待核实"), "提单部门：部门 id → 名称");
        assertEquals("张三", access.displayName(SCOPE, "user", "u1", "u1"), "审批人下拉兜底是 userid 时也一样换成姓名");
    }

    @Test
    void keepsTheCallersFallbackWhenNothingMatches() {
        directory("u1", "张三", 8L, "研发部");

        assertEquals("待核实", access.displayName(SCOPE, "user", "u9", "待核实"), "人不在通讯录里");
        assertEquals("待核实", access.displayName(SCOPE, "department", "99", "待核实"), "部门不在可见范围内");
        assertEquals("u9", access.displayName(SCOPE, "user", "u9", "u9"));
        assertEquals("详情里的名字", access.displayName(SCOPE, "user", "u9", "详情里的名字"), "企微详情直接给了名字就用它");
        assertEquals("待核实", access.displayName(SCOPE, "member", "u1", "待核实"), "只认 user、department 两个前缀");
    }

    @Test
    void anInvalidIdNeitherReadsTheConfigNorTheDirectory() {
        for (String id : new String[]{null, "", "bad id!", "x".repeat(65)}) {
            assertEquals("待核实", access.displayName(SCOPE, "user", id, "待核实"));
            assertEquals("待核实", access.displayName(SCOPE, "department", id, "待核实"));
        }
        verifyNoInteractions(client);
        verify(config, never()).findPlainValue(any(), any());
    }

    @Test
    void aDirectoryFailureKeepsTheFallback() {
        doThrow(new IllegalArgumentException("企微应用缺少通讯录查看权限，请联系管理员在企微后台开通"))
                .when(client).members(any(), any());

        assertEquals("待核实", access.displayName(SCOPE, "user", "u1", "待核实"));
        assertEquals("u1", access.displayName(SCOPE, "user", "u1", "u1"));
        assertEquals("待核实", access.displayName(SCOPE, "department", "8", "待核实"));
    }

    @Test
    void doesNotLoadTheDirectoryWhenTheMappingAlreadyAnswers() {
        doReturn("配置里的名字").when(config).findPlainValue(GROUP, "user.u1");

        assertEquals("配置里的名字", access.displayName(SCOPE, "user", "u1", "待核实"));
        verifyNoInteractions(client);
    }

    private void directory(String userid, String name, long partyId, String department) {
        doReturn(List.of(new WecomContactClient.Member(userid, name, null, 1, null, List.of())))
                .when(client).members("demo", "mock-only");
        doReturn(List.of(new WecomContactClient.Department(partyId, department, 1L, 1)))
                .when(client).departments("demo", "mock-only");
    }
}
