package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.ops.OncallRole;
import cn.aslight.workhub.model.ops.OncallRosterRequest;
import cn.aslight.workhub.model.ops.PatrolConfigOptions;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 值班与责任表（REQ-8537152e）：业务线 BL000012 启用、BL000099 停用；alice、bob 是平台活跃用户。 */
class OncallRosterServiceTest extends PatrolClosedLoopTestBase {
    private final Map<String, BusinessLineEntity> linesByName = new LinkedHashMap<>();
    private OncallRosterService service;

    @BeforeEach
    void setUpRoster() {
        linesByName.put("BL000012", line("BL000012", true, "测试业务线"));
        linesByName.put("BL000099", line("BL000099", false, "停用业务线"));
        var lines = mock(BusinessLineMapper.class);
        when(lines.findByCode(anyString())).thenAnswer(invocation -> linesByName.get(invocation.getArgument(0)));
        when(lines.findAll(nullable(String.class))).thenAnswer(invocation -> List.copyOf(linesByName.values()));
        var users = mock(UserMapper.class);
        when(users.findActiveUsers()).thenReturn(List.of(
                new UserOptionResponse("alice", "Alice", "BL000012"), new UserOptionResponse("bob", null, "BL000012")));
        service = new OncallRosterService(rosterMapper, lines, users, switches(false, false), clock);
    }

    @Test
    void optionsListEnabledLinesWithEnvironmentsAndActiveUsers() {
        linesByName.get("BL000012").setSupportedEnvironments(" test , PROD ,test");
        linesByName.put("BL000013", line("BL000013", true, "没有配环境的线"));

        var options = service.options();

        assertEquals(List.of(
                new PatrolConfigOptions.BusinessLineOption("BL000012", "测试业务线", List.of("TEST", "PROD")),
                new PatrolConfigOptions.BusinessLineOption("BL000013", "没有配环境的线", List.of())),
                options.businessLines(), "停用的业务线不出现，环境大写去重，没配环境的是空列表");
        assertEquals(List.of(new PatrolConfigOptions.UserOption("alice", "Alice"), new PatrolConfigOptions.UserOption("bob", null)),
                options.users());
        assertEquals(24, options.defaultSuppressHours());
    }

    @Test
    void resolveUsesTheEnvironmentFirstAndFallsBackToAllEnvironments() {
        service.create(new OncallRosterRequest("BL000012", "prod", "primary", "alice", true, null), "admin");
        service.create(new OncallRosterRequest("BL000012", "", "BACKUP", "bob", true, "夜间兜底"), "admin");

        assertEquals(List.of("alice"), service.resolve("BL000012", "PROD", OncallRole.PRIMARY));
        assertEquals(List.of("alice"), service.resolve("BL000012", "prod", OncallRole.PRIMARY), "环境编码大小写不敏感");
        assertEquals(List.of(), service.resolve("BL000012", "TEST", OncallRole.PRIMARY), "生产环境的主值班不覆盖测试环境");
        assertEquals(List.of("bob"), service.resolve("BL000012", "TEST", OncallRole.BACKUP), "该环境没有备值班时退回全部环境");
        assertEquals(List.of("bob"), service.resolve("BL000012", null, OncallRole.BACKUP), "没有环境编码按全部环境查找");
        assertEquals(List.of(), service.resolve("BL000013", "PROD", OncallRole.PRIMARY));
    }

    @Test
    void createRejectsUnknownOrDisabledLineBadRoleUnknownUserAndDuplicates() {
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new OncallRosterRequest("BL000013", "", "PRIMARY", "alice", true, null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new OncallRosterRequest("BL000099", "", "PRIMARY", "alice", true, null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new OncallRosterRequest("BL000012", "", "MANAGER", "alice", true, null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new OncallRosterRequest("BL000012", "", "", "alice", true, null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new OncallRosterRequest("BL000012", "", "PRIMARY", "nobody", true, null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new OncallRosterRequest(" ", "", "PRIMARY", "alice", true, null), "admin"));
        assertEquals(0, service.list(null).size());
    }

    @Test
    void duplicateScopeRoleUserIsRejectedPerEnvironment() {
        service.create(new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "alice", true, null), "admin");
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "alice", true, null), "admin"));
        // 同一个人可以在另一个环境、另一个角色各有一条
        service.create(new OncallRosterRequest("BL000012", "TEST", "PRIMARY", "alice", true, null), "admin");
        service.create(new OncallRosterRequest("BL000012", "PROD", "BACKUP", "alice", true, null), "admin");
        assertEquals(3, service.list(null).size());
    }

    @Test
    void listCarriesLineRoleAndUserDisplayNames() {
        service.create(new OncallRosterRequest("BL000012", null, "biz_owner", "bob", true, "对账口径"), "admin");
        var response = service.list("BL000012").getFirst();

        assertEquals("BL000012", response.businessLineCode());
        assertEquals("测试业务线", response.businessLineName());
        assertEquals(OncallRosterService.ALL_ENVIRONMENTS, response.environmentCode());
        assertEquals("BIZ_OWNER", response.role());
        assertEquals("业务负责人", response.roleLabel());
        assertEquals("bob", response.userName());
        assertEquals("bob", response.displayName(), "用户没有姓名时显示用户名");
        assertTrue(response.enabled());
        assertEquals("对账口径", response.remark());
        assertEquals("admin", response.createdBy());
        assertEquals(0, service.list("BL000013").size());
    }

    @Test
    void updateChangesEnabledAndRemarkAndADisabledPersonIsNoLongerResolved() {
        var created = service.create(new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "alice", true, "最初"), "admin");

        var updated = service.update(created.id(), new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "alice", false, "休假"), "operator");

        assertFalse(updated.enabled());
        assertEquals("休假", updated.remark());
        assertEquals("alice", updated.userName());
        assertEquals("PRIMARY", updated.role());
        assertEquals(clock.instant().atOffset(java.time.ZoneOffset.UTC).toLocalDateTime(), updated.updatedAt());
        assertEquals(List.of(), service.resolve("BL000012", "PROD", OncallRole.PRIMARY), "停用后不再参与路由");

        var kept = service.update(created.id(), new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "alice", null, "  "), "operator");
        assertFalse(kept.enabled(), "修改时不传是否启用：保持原状，不把停用的人重新启用");
        assertTrue(kept.remark() == null);

        service.update(created.id(), new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "alice", true, null), "operator");
        assertEquals(List.of("alice"), service.resolve("BL000012", "PROD", OncallRole.PRIMARY));
        assertTrue(service.list(null).getFirst().remark() == null);
    }

    // ---- v1.8：编辑可以改业务线、环境、角色、用户 ----

    @Test
    void updateCanChangeTheLineEnvironmentRoleAndUser() {
        var created = service.create(new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "alice", true, "最初"), "admin");

        // 换人、换环境；角色、环境与首尾空格照新增的规则归一化
        var moved = service.update(created.id(), new OncallRosterRequest("BL000012", " test ", "primary", " bob ", true, "换人"), "operator");

        assertEquals(created.id(), moved.id(), "还是原来那一条记录");
        assertEquals("TEST", moved.environmentCode());
        assertEquals("PRIMARY", moved.role());
        assertEquals("bob", moved.userName());
        assertEquals(1, service.list(null).size());
        assertEquals(List.of("bob"), service.resolve("BL000012", "TEST", OncallRole.PRIMARY), "改完后按新的范围路由");
        assertEquals(List.of(), service.resolve("BL000012", "PROD", OncallRole.PRIMARY), "原来的范围不再有主值班");
    }

    @Test
    void updateRejectsARangeAnotherRecordUsesBadRolesAndUnknownUsers() {
        var created = service.create(new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "alice", true, null), "admin");
        service.create(new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "bob", true, null), "admin");

        assertEquals("该用户已是该业务线在该环境下的主值班", assertThrows(IllegalArgumentException.class, () -> service.update(created.id(),
                new OncallRosterRequest("BL000012", "prod", "PRIMARY", "bob", true, null), "admin")).getMessage(),
                "改成与另一条记录的业务线、环境、角色、用户都相同；环境不分大小写");
        assertThrows(IllegalArgumentException.class, () -> service.update(created.id(),
                new OncallRosterRequest("BL000012", "PROD", "MANAGER", "alice", true, null), "admin"), "角色每次都校验");
        assertThrows(IllegalArgumentException.class, () -> service.update(created.id(),
                new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "nobody", true, null), "admin"), "用户每次都校验");
        assertEquals("alice", service.list(null).getFirst().userName(), "被拒绝的修改没有落库");
        assertEquals("PROD", service.list(null).getFirst().environmentCode());
    }

    @Test
    void updateChecksThatTheLineIsEnabledOnlyWhenTheLineChanges() {
        var created = service.create(new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "alice", true, null), "admin");
        linesByName.get("BL000012").setEnabled(false); // 记录建好后这条业务线停用了

        var edited = service.update(created.id(),
                new OncallRosterRequest("BL000012", "PROD", "BACKUP", "alice", true, "业务线停用后改角色"), "operator");
        assertEquals("BACKUP", edited.role(), "业务线没变：不校验它是否仍启用，照常能改");

        assertEquals("业务线不存在或未启用: BL000013", assertThrows(IllegalArgumentException.class, () -> service.update(created.id(),
                new OncallRosterRequest("BL000013", "PROD", "PRIMARY", "alice", true, null), "operator")).getMessage(),
                "改到别的业务线：那一条必须启用");

        var shared = service.update(created.id(), new OncallRosterRequest("*", "PROD", "PRIMARY", "alice", true, null), "operator");
        assertEquals("*", shared.businessLineCode());
        assertEquals("全部业务线", shared.businessLineName());
    }

    @Test
    void deleteRemovesTheRowAndRejectsUnknownIds() {
        var created = service.create(new OncallRosterRequest("BL000012", "", "BACKUP", "bob", true, null), "admin");

        service.delete(created.id(), "admin");

        assertEquals(0, service.list(null).size());
        assertThrows(IllegalArgumentException.class, () -> service.delete(created.id(), "admin"));
        assertThrows(IllegalArgumentException.class, () -> service.update(999L,
                new OncallRosterRequest("BL000012", "", "PRIMARY", "alice", true, null), "admin"));
    }

    // ---- v1.4：全部业务线与四档回退 ----

    @Test
    void theLineComesFirstAndARoleMissingThereIsTakenFromAllLines() {
        service.create(new OncallRosterRequest("*", "", "PRIMARY", "bob", true, "全局兜底"), "admin");
        service.create(new OncallRosterRequest("*", "", "BACKUP", "bob", true, null), "admin");
        service.create(new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "alice", true, null), "admin");

        assertEquals(List.of("alice"), service.resolve("BL000012", "PROD", OncallRole.PRIMARY), "业务线自己配了这个角色就用它的");
        assertEquals(List.of("bob"), service.resolve("BL000012", "PROD", OncallRole.BACKUP), "业务线没配这个角色：用全部业务线的");
        assertEquals(List.of("bob"), service.resolve("BL000012", "TEST", OncallRole.PRIMARY), "业务线没配这个环境：用全部业务线的");
        assertEquals(List.of("bob"), service.resolve("BL000013", "PROD", OncallRole.PRIMARY), "没配过值班的业务线也用全部业务线的");
        assertEquals(List.of(), service.resolve("BL000012", "PROD", OncallRole.BIZ_OWNER), "哪里都没配的角色返回空");
    }

    @Test
    void aLineScopeWithOnlyDisabledPeopleFallsBackToAllLines() {
        var disabled = service.create(new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "alice", true, null), "admin");
        service.create(new OncallRosterRequest("*", "", "PRIMARY", "bob", true, null), "admin");
        assertEquals(List.of("alice"), service.resolve("BL000012", "PROD", OncallRole.PRIMARY));

        service.update(disabled.id(), new OncallRosterRequest("BL000012", "PROD", "PRIMARY", "alice", false, "休假"), "admin");

        assertEquals(List.of("bob"), service.resolve("BL000012", "PROD", OncallRole.PRIMARY), "业务线这一档没有启用的人时退到全部业务线");
    }

    @Test
    void allBusinessLinesIsAnAllowedScopeAndIsListedByName() {
        var created = service.create(new OncallRosterRequest(" * ", null, "PRIMARY", "bob", true, "兜底"), "admin");

        assertEquals("*", created.businessLineCode());
        assertEquals("全部业务线", created.businessLineName());
        assertEquals(OncallRosterService.ALL_ENVIRONMENTS, created.environmentCode());
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new OncallRosterRequest("*", "", "primary", "bob", true, null), "admin"), "同一范围内同角色同用户不能重复");
        service.create(new OncallRosterRequest("*", "PROD", "PRIMARY", "bob", true, null), "admin");
        service.create(new OncallRosterRequest("BL000012", "", "PRIMARY", "alice", true, null), "admin");

        assertEquals(2, service.list("*").size(), "按全部业务线筛选");
        assertEquals(1, service.list("BL000012").size());
        assertEquals(3, service.list(null).size());
        assertEquals("全部业务线", service.list("*").getFirst().businessLineName());
    }

    private static BusinessLineEntity line(String code, boolean enabled, String name) {
        var line = new BusinessLineEntity();
        line.setBusinessLineCode(code);
        line.setBusinessLineName(name);
        line.setEnabled(enabled);
        return line;
    }
}
