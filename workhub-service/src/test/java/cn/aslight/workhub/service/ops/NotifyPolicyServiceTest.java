package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.ops.NotifyPolicyEntity;
import cn.aslight.workhub.model.ops.NotifyPolicyRequest;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 通报策略（REQ-8537152e）：业务线 BL000012 启用、BL000099 停用。 */
class NotifyPolicyServiceTest extends PatrolClosedLoopTestBase {
    private final Map<String, BusinessLineEntity> linesByName = new LinkedHashMap<>();
    private NotifyPolicyService service;

    @BeforeEach
    void setUpPolicy() {
        linesByName.put("BL000012", line("BL000012", true, "测试业务线"));
        linesByName.put("BL000099", line("BL000099", false, "停用业务线"));
        var lines = mock(BusinessLineMapper.class);
        when(lines.findByCode(anyString())).thenAnswer(invocation -> linesByName.get(invocation.getArgument(0)));
        when(lines.findAll(nullable(String.class))).thenAnswer(invocation -> List.copyOf(linesByName.values()));
        service = new NotifyPolicyService(policyMapper, lines, clock);
    }

    @Test
    void p0ReminderHasItsOwnLimitsAndFallbackIndependentOfProgress() {
        var created = service.create(new NotifyPolicyRequest("BL000012", "PROD", "P0",
                List.of("INBOX"), 5, 60, 12, "FIX", 15, null, 90), "admin");
        assertEquals(90, created.overdueReminderMinutes());
        assertEquals(90, PatrolNotifications.intervalMinutes(service.resolve("BL000012", "PROD", "P0")));
        assertEquals(15, service.list("BL000012").getFirst().progressMinutes());
        assertEquals(90, service.list("BL000012").getFirst().overdueReminderMinutes());
        for (int value : List.of(0, 1441)) {
            assertThrows(IllegalArgumentException.class, () -> service.update(created.id(),
                    new NotifyPolicyRequest("BL000012", "PROD", "P0", List.of("INBOX"), null, null, null,
                            null, null, null, value), "admin"));
        }
        for (int value : List.of(1, 1440)) {
            var edited = service.update(created.id(), new NotifyPolicyRequest("BL000012", "PROD", "P0",
                    List.of("INBOX"), null, null, null, null, null, null, value), "admin");
            assertEquals(value, edited.overdueReminderMinutes());
        }
        service.update(created.id(), new NotifyPolicyRequest("BL000012", "PROD", "P0",
                List.of("INBOX"), 5, null, null), "admin");
        assertEquals(60, PatrolNotifications.intervalMinutes(service.resolve("BL000012", "PROD", "P0")));
        assertEquals(60, PatrolNotifications.intervalMinutes(null));
        assertNull(service.update(created.id(), new NotifyPolicyRequest("BL000012", "PROD", "P1",
                List.of("INBOX"), 30, null, null, null, 5, null, 30), "admin").overdueReminderMinutes());
    }

    @Test
    void createNormalizesInputAndResolvesWithEnvironmentFallback() {
        var created = service.create(new NotifyPolicyRequest("BL000012", "prod", "p1", List.of("wecom", "inbox"), 30, 240, 12), "admin");

        assertEquals("PROD", created.environmentCode());
        assertEquals("P1", created.severity());
        assertEquals(List.of("WECOM", "INBOX"), created.channels(), "渠道去重并保持先后");
        assertEquals(30, created.respondMinutes());
        assertEquals(240, created.resolveMinutes());
        assertEquals(12, created.suppressHours());
        assertEquals("测试业务线", created.businessLineName());
        assertEquals("admin", created.createdBy());

        assertEquals(created.id(), service.resolve("BL000012", "PROD", "P1").getId());
        assertEquals(created.id(), service.resolve("BL000012", "prod", "p1").getId(), "环境与级别大小写不敏感");
        assertNull(service.resolve("BL000012", "TEST", "P1"), "生产环境的策略不覆盖测试环境");
        assertNull(service.resolve("BL000012", "PROD", "P2"), "没有配置的级别没有策略");

        var all = service.create(new NotifyPolicyRequest("BL000012", null, "P0", List.of("INBOX"), null, null, null), "admin");
        assertEquals(OncallRosterService.ALL_ENVIRONMENTS, all.environmentCode());
        assertEquals(all.id(), service.resolve("BL000012", "TEST", "P0").getId(), "该环境没有时退回全部环境的策略");
        assertEquals(created.id(), service.resolve("BL000012", "PROD", "P1").getId(), "同级别下具体环境优先于全部环境");
    }

    @Test
    void createRejectsInvalidScopeChannelsAndLimits() {
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new NotifyPolicyRequest("BL000013", "", "P1", List.of("INBOX"), 30, 240, null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new NotifyPolicyRequest("BL000099", "", "P1", List.of("INBOX"), 30, 240, null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new NotifyPolicyRequest(" ", "", "P1", List.of("INBOX"), 30, 240, null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new NotifyPolicyRequest("BL000012", "", "P4", List.of("INBOX"), 30, 240, null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new NotifyPolicyRequest("BL000012", "", "P1", List.of(), 30, 240, null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new NotifyPolicyRequest("BL000012", "", "P1", List.of("INBOX", "SMS"), 30, 240, null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new NotifyPolicyRequest("BL000012", "", "P1", List.of("INBOX"), 0, 240, null), "admin"));
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new NotifyPolicyRequest("BL000012", "", "P1", List.of("INBOX"), 30, 44641, null), "admin"));
        assertEquals(0, service.list(null).size());
    }

    @Test
    void duplicateScopeSeverityIsRejectedPerEnvironment() {
        service.create(new NotifyPolicyRequest("BL000012", "PROD", "P1", List.of("INBOX"), 30, 240, null), "admin");
        assertThrows(IllegalArgumentException.class,
                () -> service.create(new NotifyPolicyRequest("BL000012", "PROD", "P1", List.of("WECOM"), 60, 480, null), "admin"));
        service.create(new NotifyPolicyRequest("BL000012", "PROD", "P0", List.of("INBOX"), 30, 240, null), "admin");
        service.create(new NotifyPolicyRequest("BL000012", "TEST", "P1", List.of("INBOX"), 30, 240, null), "admin");
        assertEquals(3, service.list(null).size());
    }

    @Test
    void updateChangesChannelsAndLimitsAndMayMoveThePolicyToAnotherScope() {
        var created = service.create(new NotifyPolicyRequest("BL000012", "PROD", "P1", List.of("INBOX"), 30, 240, null), "admin");
        service.create(new NotifyPolicyRequest("BL000012", "TEST", "P2", List.of("INBOX"), 30, 240, null), "admin");

        var updated = service.update(created.id(),
                new NotifyPolicyRequest("BL000012", "PROD", "P1", List.of("INBOX", "WECOM"), 15, 480, 6), "operator");

        assertEquals(created.id(), updated.id());
        assertEquals(List.of("INBOX", "WECOM"), updated.channels());
        assertEquals(15, updated.respondMinutes());
        assertEquals(480, updated.resolveMinutes());
        assertEquals(6, updated.suppressHours());

        // 改到别的环境与级别：还是原来那一条记录，按新的范围生效；环境与级别照新增的规则归一化
        var moved = service.update(created.id(), new NotifyPolicyRequest("BL000012", " test ", "p0", List.of("WECOM"), 15, 480, 6), "operator");
        assertEquals("TEST", moved.environmentCode());
        assertEquals("P0", moved.severity());
        assertEquals(2, service.list(null).size());
        assertEquals(moved.id(), service.resolve("BL000012", "TEST", "P0").getId());
        assertNull(service.resolve("BL000012", "PROD", "P1"), "原来的范围不再有策略");
    }

    @Test
    void updateRejectsAScopeAnotherPolicyUsesAndInvalidValues() {
        var created = service.create(new NotifyPolicyRequest("BL000012", "PROD", "P1", List.of("INBOX"), 30, 240, null), "admin");
        service.create(new NotifyPolicyRequest("BL000012", "TEST", "P1", List.of("INBOX"), 30, 240, null), "admin");

        assertEquals("该业务线在该环境下已配置P1的通报策略", assertThrows(IllegalArgumentException.class, () -> service.update(created.id(),
                new NotifyPolicyRequest("BL000012", "TEST", "p1", List.of("INBOX"), 15, 480, 6), "operator")).getMessage(),
                "改成与另一条策略的业务线、环境、级别都相同");
        assertThrows(IllegalArgumentException.class, () -> service.update(created.id(),
                new NotifyPolicyRequest("BL000012", "PROD", "P4", List.of("INBOX"), 15, 480, 6), "operator"), "级别每次都校验");
        assertThrows(IllegalArgumentException.class, () -> service.update(created.id(),
                new NotifyPolicyRequest("BL000012", "PROD", "P1", List.of(), 15, 480, 6), "operator"), "渠道每次都校验");
        assertThrows(IllegalArgumentException.class, () -> service.update(created.id(),
                new NotifyPolicyRequest("BL000012", "PROD", "P1", List.of("INBOX"), 15, 480, 99999), "operator"), "时限每次都校验");
        assertEquals("业务线不存在或未启用: BL000099", assertThrows(IllegalArgumentException.class, () -> service.update(created.id(),
                new NotifyPolicyRequest("BL000099", "PROD", "P1", List.of("INBOX"), 15, 480, 6), "operator")).getMessage(),
                "改到停用的业务线");
        assertEquals(2, service.list(null).size());
        assertEquals("P1", service.list(null).getFirst().severity(), "被拒绝的修改没有落库");
        assertEquals("PROD", service.list(null).getFirst().environmentCode());
        assertThrows(IllegalArgumentException.class, () -> service.update(999L,
                new NotifyPolicyRequest("BL000012", "PROD", "P1", List.of("INBOX"), 15, 480, 6), "operator"));
    }

    @Test
    void aPolicyOnADisabledLineStaysEditableAsLongAsTheLineIsNotChanged() {
        var created = service.create(new NotifyPolicyRequest("BL000012", "PROD", "P1", List.of("INBOX"), 30, 240, null), "admin");
        linesByName.get("BL000012").setEnabled(false); // 策略建好后这条业务线停用了

        var edited = service.update(created.id(),
                new NotifyPolicyRequest("BL000012", "PROD", "P2", List.of("WECOM"), 15, 480, 6), "operator");

        assertEquals(created.id(), edited.id());
        assertEquals("P2", edited.severity(), "业务线没变：不校验它是否仍启用，级别与时限照常能改");

        var shared = service.update(created.id(), new NotifyPolicyRequest("*", "", "P2", List.of("WECOM"), 15, 480, 6), "operator");
        assertEquals("*", shared.businessLineCode(), "挪到全部业务线也可以");
    }

    @Test
    void improvementPolicyAlwaysHasAnIndividualInboxRoute() {
        assertThrows(IllegalArgumentException.class, () -> service.create(
                new NotifyPolicyRequest("BL000012", "PROD", "P3", List.of("WECOM"), null, null, 24), "operator"));
        var p3 = service.create(new NotifyPolicyRequest("BL000012", "PROD", "P3", List.of("INBOX"), null, null, 24), "operator");
        assertEquals(List.of("INBOX"), p3.channels());
        assertThrows(IllegalArgumentException.class, () -> service.update(p3.id(),
                new NotifyPolicyRequest("BL000012", "PROD", "P3", List.of("WECOM"), null, null, 24), "operator"));
    }

    @Test
    void channelsParsingKeepsOrderAndFallsBackToInbox() {
        assertEquals(List.of("INBOX", "WECOM"), NotifyPolicyService.channels(policy("INBOX,WECOM")));
        assertEquals(List.of("WECOM"), NotifyPolicyService.channels(policy(" wecom , , WECOM ")));
        assertEquals(List.of("INBOX"), NotifyPolicyService.channels(policy(" ")));
        assertEquals(List.of("INBOX"), NotifyPolicyService.channels(policy("")));
    }

    @Test
    void deleteRemovesPolicy() {
        var created = service.create(new NotifyPolicyRequest("BL000012", "", "P1", List.of("INBOX"), 30, 240, null), "admin");

        service.delete(created.id(), "admin");

        assertNull(service.resolve("BL000012", "PROD", "P1"));
        assertThrows(IllegalArgumentException.class, () -> service.delete(created.id(), "admin"));
    }

    // ---- v1.4：全部业务线与四档回退 ----

    @Test
    void resolveTakesTheMostSpecificOfTheFourScopes() {
        var everyLine = service.create(new NotifyPolicyRequest("*", null, "P1", List.of("INBOX"), 60, 480, 24), "admin");
        var everyLineProd = service.create(new NotifyPolicyRequest("*", "PROD", "P1", List.of("WECOM"), 45, 360, 18), "admin");
        var line = service.create(new NotifyPolicyRequest("BL000012", "", "P1", List.of("INBOX", "WECOM"), 30, 240, 12), "admin");
        var lineTest = service.create(new NotifyPolicyRequest("BL000012", "TEST", "P1", List.of("INBOX"), 15, 120, 6), "admin");

        assertEquals(lineTest.id(), service.resolve("BL000012", "TEST", "P1").getId(), "业务线+环境最具体");
        assertEquals(line.id(), service.resolve("BL000012", "PROD", "P1").getId(), "业务线的全部环境优先于全部业务线的生产环境");
        assertEquals(everyLineProd.id(), service.resolve("BL000013", "PROD", "P1").getId(), "别的业务线用全部业务线的生产环境");
        assertEquals(everyLine.id(), service.resolve("BL000013", "TEST", "P1").getId());
        assertEquals(line.id(), service.resolve("BL000012", null, "P1").getId(), "没有环境编码按全部环境找");
        assertNull(service.resolve("BL000012", "PROD", "P0"), "级别不回退：没配的级别就是没有策略");
        assertNull(service.resolve("BL000012", "PROD", null));
    }

    @Test
    void allBusinessLinesIsAnAllowedScope() {
        var created = service.create(new NotifyPolicyRequest(" * ", "prod", "p1", List.of("wecom"), 30, 240, null), "admin");

        assertEquals("*", created.businessLineCode());
        assertEquals("全部业务线", created.businessLineName());
        assertEquals("PROD", created.environmentCode());
        assertEquals("全部业务线在该环境下已配置P1的通报策略", assertThrows(IllegalArgumentException.class,
                () -> service.create(new NotifyPolicyRequest("*", "PROD", "P1", List.of("INBOX"), 30, 240, null), "admin")).getMessage());
        service.create(new NotifyPolicyRequest("*", "", "P1", List.of("INBOX"), 30, 240, null), "admin");
        service.create(new NotifyPolicyRequest("BL000012", "PROD", "P1", List.of("INBOX"), 30, 240, null), "admin");

        assertEquals(3, service.list(null).size(), "全部业务线与具体业务线、全部环境与具体环境互不重复");
        assertEquals(2, service.list("*").size());
        assertEquals("全部业务线", service.list("*").getFirst().businessLineName());
    }

    private static NotifyPolicyEntity policy(String channels) {
        var policy = new NotifyPolicyEntity();
        policy.setChannels(channels);
        return policy;
    }

    private static BusinessLineEntity line(String code, boolean enabled, String name) {
        var line = new BusinessLineEntity();
        line.setBusinessLineCode(code);
        line.setBusinessLineName(name);
        line.setEnabled(enabled);
        return line;
    }
}
