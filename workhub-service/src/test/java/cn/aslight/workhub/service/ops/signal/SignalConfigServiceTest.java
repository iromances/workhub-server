package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.ops.PatrolConfigOptions;
import cn.aslight.workhub.model.ops.signal.SignalConfigEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 每条业务线的信号配置（REQ-8537152e，T-06，AC-20）：参数全部读自配置，业务线单独设置的值优先于全局默认值；
 * 页面修改后下一次归并扫描按新值执行；每次修改记录修改人、旧值与新值。
 */
class SignalConfigServiceTest extends PatrolSignalTestBase {

    /** 信号配置的写入内容：没显式赋值的字段为空，表示沿用全局默认值。 */
    private static final class Req {
        String line = LINE;
        String environment = ENV;
        Boolean enabled = true;
        String agentId = "agent-1";
        Boolean directNotifyEnabled = false;
        String hardSignalTypes;
        Integer spikeThreshold;
        Integer batchWindowSeconds;
        Integer batchSize;
        Integer lineSlots;
        Integer redispatchMinutes;
        String remark;

        SignalModels.SignalConfigRequest build() {
            return new SignalModels.SignalConfigRequest(line, environment, enabled, agentId, directNotifyEnabled, hardSignalTypes,
                    null, null, spikeThreshold, null, null, null, null, batchWindowSeconds, batchSize, lineSlots, redispatchMinutes,
                    null, null, null, null, remark);
        }
    }

    @BeforeEach
    void baseline() {
        merge.ingest(); // 第一次运行只建立水位
    }

    private SignalConfigService.Resolved resolved(String line, String environment) {
        SignalConfigService.Resolved resolved = configs.resolveEnabled().get(SignalConfigService.keyOf(line, environment));
        assertNotNull(resolved, line + " 应已启用");
        return resolved;
    }

    @Test
    void settingsOfTheLineOverrideTheGlobalDefaultsAndTheRestComeFromThem() {
        Req req = new Req();
        req.batchSize = 5;
        req.batchWindowSeconds = 30;
        req.hardSignalTypes = "xxl_job, MQ";
        req.directNotifyEnabled = true;
        req.remark = "试点";

        SignalModels.SignalConfigResponse response = configs.create(req.build(), "ops");

        SignalModels.SignalParams effective = response.effective();
        assertEquals(5, effective.batchSize(), "业务线单独设置的值优先");
        assertEquals(30, effective.batchWindowSeconds());
        assertEquals(List.of("XXL_JOB", "MQ"), effective.hardSignalTypes(), "硬信号白名单统一成大写");
        assertEquals(defaults.spikeThreshold(), effective.spikeThreshold(), "没设置的值取全局默认");
        assertEquals(defaults.stopMinutes(), effective.stopMinutes());
        assertEquals(defaults.redispatchMinutes(), effective.redispatchMinutes());
        assertEquals(defaults.globalSlots(), effective.globalSlots(), "全局会话位不按业务线配置");
        assertTrue(response.directNotifyEnabled());
        assertEquals("巡检员工甲", response.agentName());
        assertEquals("测试线一", response.businessLineName());
        assertEquals("试点", response.remark());
        SignalConfigService.Resolved resolved = resolved(LINE, ENV);
        assertEquals("agent-1", resolved.agentId());
        assertTrue(resolved.directNotifyEnabled());
        assertEquals(5, resolved.params().batchSize());
    }

    @Test
    void anUpdateTakesEffectOnTheNextScanWithoutARestart() {
        SignalModels.SignalConfigResponse response = configs.create(new Req().build(), "ops");
        // 默认激增阈值 50：一个新指纹只有 2 行时算新问题
        distinctSignal(0, "订单 1 扣款失败");
        distinctSignal(0, "订单 2 扣款失败");
        merge.ingest();
        SignalIncidentEntity before = incidentMapper.list(LINE, ENV, null, null, null, null, 10, 0).getFirst();
        assertEquals(SignalSupport.REASON_NEW, before.getReason());

        Req change = new Req();
        change.spikeThreshold = 1;
        change.batchSize = 5;
        configs.update(response.id(), change.build(), "admin");

        // 没有重启：下一次归并扫描按新阈值执行
        distinctSignal(1, "订单 3 扣款失败");
        distinctSignal(1, "订单 4 扣款失败");
        merge.ingest();
        SignalIncidentEntity after = incidentMapper.list(LINE, ENV, null, SignalSupport.REASON_SPIKE, null, null, 10, 0).getFirst();
        assertNotNull(after, "2 次超过新阈值 1：算激增");
        assertEquals(5, resolved(LINE, ENV).params().batchSize());
        verify(audit).operation(eq("admin"), eq("ops:system-alert:manage"), eq("UPDATE"), eq("SIGNAL_CONFIG"),
                eq(String.valueOf(response.id())), contains("\"spikeThreshold\":null"), contains("\"spikeThreshold\":1"),
                eq("SUCCESS"), isNull(), isNull());
        verify(audit).operation(eq("ops"), eq("ops:system-alert:manage"), eq("CREATE"), eq("SIGNAL_CONFIG"),
                eq(String.valueOf(response.id())), isNull(), contains("\"agentId\":\"agent-1\""), eq("SUCCESS"), isNull(), isNull());
    }

    @Test
    void enablingRequiresAnEmployeeThatCanServeTheLine() {
        Req req = new Req();
        req.line = OTHER_LINE; // agent-1 没有这条线的授权
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> configs.create(req.build(), "ops"));
        assertEquals("巡检员工没有该业务线或环境的授权", ex.getMessage());

        req.enabled = false;
        SignalModels.SignalConfigResponse disabled = configs.create(req.build(), "ops");
        assertFalse(disabled.enabled());
        assertTrue(configs.resolveEnabled().isEmpty(), "未启用的线不参与分发");

        when(agentMapper.findAgent("agent-1")).thenReturn(null);
        assertEquals("巡检员工不存在", configs.unavailableReason("agent-1", LINE, ENV));
        assertEquals("未指定巡检员工", configs.unavailableReason(null, LINE, ENV));
    }

    @Test
    void theEmployeeIsOptionalAndThenComesFromTheOrgRelation() {
        Req req = new Req();
        req.agentId = null;

        SignalModels.SignalConfigResponse response = configs.create(req.build(), "ops");

        assertTrue(response.enabled());
        assertNull(response.agentId());
        assertNull(resolved(LINE, ENV).agentId());
        assertFalse(resolved(LINE, ENV).directNotifyEnabled());
    }

    @Test
    void invalidLinesEnvironmentsAndLimitsAreRejected() {
        Req unknownLine = new Req();
        unknownLine.line = "BL999999";
        assertEquals("业务线不存在或已停用: BL999999",
                assertThrows(IllegalArgumentException.class, () -> configs.create(unknownLine.build(), "ops")).getMessage());
        Req badEnvironment = new Req();
        badEnvironment.environment = "UAT";
        assertTrue(assertThrows(IllegalArgumentException.class, () -> configs.create(badEnvironment.build(), "ops")).getMessage()
                .contains("环境不在该业务线支持的范围里"));
        for (var invalid : List.of(
                limit("batchSize", 21), limit("batchSize", 0), limit("lineSlots", 0), limit("lineSlots", 4), limit("spikeThreshold", 0),
                limit("batchWindowSeconds", -5), limit("redispatchMinutes", 0))) {
            assertThrows(IllegalArgumentException.class, () -> configs.create(invalid.build(), "ops"), "非法参数应被拒绝");
        }
        verify(audit, never()).operation(anyString(), anyString(), any(), eq("SIGNAL_CONFIG"), any(), any(), any(), any(), any(), any());

        Req lowerCase = new Req();
        lowerCase.environment = "prod";
        assertEquals("PROD", configs.create(lowerCase.build(), "ops").environmentCode(), "环境统一成大写");
        assertEquals("该业务线在该环境下已有信号配置",
                assertThrows(IllegalArgumentException.class, () -> configs.create(new Req().build(), "ops")).getMessage());
    }

    private static Req limit(String field, int value) {
        Req req = new Req();
        switch (field) {
            case "batchSize" -> req.batchSize = value;
            case "lineSlots" -> req.lineSlots = value;
            case "spikeThreshold" -> req.spikeThreshold = value;
            default -> req.redispatchMinutes = value;
        }
        if ("batchWindowSeconds".equals(field)) req.batchWindowSeconds = value;
        return req;
    }

    @Test
    void optionsListLinesAgentsAndDefaults() {
        SignalModels.SignalConfigOptions options = configs.options();

        assertEquals(2, options.businessLines().size());
        assertEquals("agent-1", options.agents().getFirst().id());
        assertEquals(1, options.agents().getFirst().scopes().size());
        assertEquals(defaults.batchSize(), options.defaults().batchSize());
        assertEquals(List.of("XXL_JOB"), options.defaults().hardSignalTypes());
    }

    @Test
    void deletingTheConfigStopsTheLineAndAudits() {
        SignalModels.SignalConfigResponse response = configs.create(new Req().build(), "ops");

        configs.delete(response.id(), "ops");

        assertNull(configs.find(LINE, ENV));
        assertTrue(configs.resolveEnabled().isEmpty());
        assertEquals(0, configs.list().size());
        verify(audit).operation(eq("ops"), eq("ops:system-alert:manage"), eq("DELETE"), eq("SIGNAL_CONFIG"),
                eq(String.valueOf(response.id())), contains("\"agentId\":\"agent-1\""), isNull(), eq("SUCCESS"), isNull(), isNull());
        configs.delete(99999L, "ops"); // 不存在的配置：静默忽略
        assertEquals("信号配置不存在: " + response.id(),
                assertThrows(IllegalArgumentException.class, () -> configs.get(response.id())).getMessage());
    }

    // ---- v1.4：全部业务线、全部环境与四档回退 ----

    @Test
    void aConfigForAllLinesCoversEveryEnabledLineAndEnvironment() {
        Req req = new Req();
        req.line = "*";
        req.environment = "";
        req.batchSize = 5;

        SignalModels.SignalConfigResponse response = configs.create(req.build(), "ops");

        assertEquals("全部业务线", response.businessLineName());
        assertEquals(List.of("BL000001:PROD", "BL000012:PROD", "BL000012:TEST"), List.copyOf(configs.resolveEnabled().keySet()),
                "展开成每条启用的业务线 × 它支持的每个环境");
        assertEquals(5, resolved(LINE, ENV).params().batchSize());
        assertEquals(5, resolved(OTHER_LINE, ENV).params().batchSize());
        assertEquals("agent-1", resolved(OTHER_LINE, ENV).agentId(), "全局配置里的员工保存时不按某一条业务线校验授权");
        assertTrue(resolved(LINE, "TEST").enabled());
    }

    @Test
    void aConfigForAllLinesWithAnEnvironmentCoversOnlyTheLinesThatSupportIt() {
        Req req = new Req();
        req.line = "*";
        req.environment = "TEST";

        configs.create(req.build(), "ops");

        assertEquals(List.of("BL000012:TEST"), List.copyOf(configs.resolveEnabled().keySet()), "测试线二不支持 TEST，不在范围内");
    }

    @Test
    void theConfigOfTheLineOverridesTheSharedOneFieldByFieldAndDecidesEnabledAndDirectNotify() {
        assertNull(configs.resolve(LINE, ENV), "四档范围里都没有配置行");
        Req shared = new Req();
        shared.line = "*";
        shared.environment = "";
        shared.batchSize = 5;
        shared.spikeThreshold = 10;
        shared.directNotifyEnabled = true;
        configs.create(shared.build(), "ops");
        Req own = new Req();
        own.spikeThreshold = 70;
        own.enabled = false;
        configs.create(own.build(), "ops");

        SignalConfigService.Resolved prod = configs.resolve(LINE, ENV);
        assertFalse(prod.enabled(), "启不启用取最具体的那一行");
        assertFalse(prod.directNotifyEnabled(), "直不直通取最具体的那一行");
        assertEquals(5, prod.params().batchSize(), "业务线留空的值沿用全部业务线的配置");
        assertEquals(70, prod.params().spikeThreshold(), "业务线设置的值优先");
        assertEquals("agent-1", prod.agentId(), "业务线没指定员工时沿用全部业务线配置里的");
        assertEquals(defaults.stopMinutes(), prod.params().stopMinutes(), "几行都没设置的值取系统默认");
        assertEquals("BL000099", configs.resolve("BL000099", ENV).businessLineCode(), "没配过的业务线被全部业务线那份覆盖到");

        // 列表里具体到业务线+环境的那一行显示合并后的生效参数；带通配的行只显示自己设置的值与系统默认值
        assertEquals(List.of("*:", LINE + ":PROD"), configs.list().stream()
                .map(row -> row.businessLineCode() + ":" + row.environmentCode()).toList(), "全部业务线的配置行排在最前");
        assertEquals(5, configs.list().get(1).effective().batchSize(), "业务线那行留空的批大小取自全部业务线那行");
        assertEquals(70, configs.list().get(1).effective().spikeThreshold());
        assertEquals(10, configs.list().get(0).effective().spikeThreshold(), "全部业务线那行显示它自己的值，不拿业务线那行的 70");
        assertEquals(defaults.stopMinutes(), configs.list().get(0).effective().stopMinutes(), "它留空的值显示系统默认值");

        SignalConfigService.Resolved test = configs.resolve(LINE, "TEST");
        assertTrue(test.enabled());
        assertTrue(test.directNotifyEnabled());
        assertEquals(10, test.params().spikeThreshold(), "这个环境只被全部业务线的配置覆盖到");
        assertEquals(List.of("BL000001:PROD", "BL000012:TEST"), List.copyOf(configs.resolveEnabled().keySet()),
                "业务线自己的那一行是停用的：这个范围不进启用的表");
        assertEquals(3, configs.resolveConfigured().size(), "判断有没有配置、用哪份参数时，停用的范围也在");
    }

    @Test
    void aConfigForAllEnvironmentsOnlyNeedsTheEmployeeToServeTheLineSomewhere() {
        Req req = new Req();
        req.environment = ""; // agent-1 只有这条业务线 PROD 的授权

        SignalModels.SignalConfigResponse response = configs.create(req.build(), "ops");

        assertEquals("", response.environmentCode());
        assertEquals(List.of("BL000012:PROD", "BL000012:TEST"), List.copyOf(configs.resolveEnabled().keySet()), "展开成这条业务线支持的每个环境");
        assertEquals("agent-1", resolved(LINE, ENV).agentId());
        assertEquals("agent-1", resolved(LINE, "TEST").agentId(), "保存时只要求员工服务这条业务线；派发时再按具体环境校验授权");

        Req other = new Req();
        other.line = OTHER_LINE;
        other.environment = "";
        assertEquals("巡检员工没有该业务线或环境的授权",
                assertThrows(IllegalArgumentException.class, () -> configs.create(other.build(), "ops")).getMessage(),
                "员工对这条业务线的任何环境都没有授权时仍然拒绝");
    }

    // ---- v1.8：编辑可以改业务线与环境，改了范围才按新增的规则校验 ----

    @Test
    void anUpdateCanMoveTheConfigToAnotherScope() {
        SignalModels.SignalConfigResponse response = configs.create(new Req().build(), "ops");
        Req unauthorized = new Req();
        unauthorized.environment = "TEST"; // agent-1 只有这条业务线 PROD 的授权
        assertEquals("巡检员工没有该业务线或环境的授权",
                assertThrows(IllegalArgumentException.class, () -> configs.update(response.id(), unauthorized.build(), "admin")).getMessage(),
                "改了范围后员工按新的范围校验授权");

        Req moved = new Req();
        moved.environment = "TEST";
        moved.agentId = null;

        SignalModels.SignalConfigResponse updated = configs.update(response.id(), moved.build(), "admin");

        assertEquals(response.id(), updated.id(), "还是原来那一条记录");
        assertEquals("TEST", updated.environmentCode());
        assertNull(configs.find(LINE, ENV), "原来的范围不再有配置");
        assertEquals(List.of("BL000012:TEST"), List.copyOf(configs.resolveEnabled().keySet()), "按新的范围生效");
        verify(audit).operation(eq("admin"), eq("ops:system-alert:manage"), eq("UPDATE"), eq("SIGNAL_CONFIG"),
                eq(String.valueOf(response.id())), contains("\"environmentCode\":\"PROD\""), contains("\"environmentCode\":\"TEST\""),
                eq("SUCCESS"), isNull(), isNull());
    }

    @Test
    void anUpdateToAnotherScopeIsCheckedLikeACreate() {
        SignalModels.SignalConfigResponse response = configs.create(new Req().build(), "ops");
        Req allEnvironments = new Req();
        allEnvironments.environment = "";
        configs.create(allEnvironments.build(), "ops");

        Req taken = new Req();
        taken.environment = "";
        assertEquals("该业务线在该环境下已有信号配置",
                assertThrows(IllegalArgumentException.class, () -> configs.update(response.id(), taken.build(), "admin")).getMessage(),
                "改成与另一条配置相同的范围");
        Req badEnvironment = new Req();
        badEnvironment.environment = "UAT";
        assertTrue(assertThrows(IllegalArgumentException.class, () -> configs.update(response.id(), badEnvironment.build(), "admin"))
                .getMessage().contains("环境不在该业务线支持的范围里"));
        Req unknownLine = new Req();
        unknownLine.line = "BL999999";
        assertEquals("业务线不存在或已停用: BL999999",
                assertThrows(IllegalArgumentException.class, () -> configs.update(response.id(), unknownLine.build(), "admin")).getMessage());
        assertEquals(2, configs.list().size(), "被拒绝的修改没有落库");
        assertNotNull(configs.find(LINE, ENV));

        Req shared = new Req();
        shared.line = "*";
        shared.environment = "TEST";
        assertEquals("全部业务线", configs.update(response.id(), shared.build(), "admin").businessLineName(), "挪到全部业务线也可以");
    }

    @Test
    void aConfigOnADisabledLineStaysEditableAsLongAsTheScopeIsNotChanged() {
        SignalModels.SignalConfigResponse response = configs.create(new Req().build(), "ops");
        // 配置建好后这条业务线停用了：启用的业务线里不再有它
        when(roster.businessLines()).thenReturn(List.of(
                new PatrolConfigOptions.BusinessLineOption(OTHER_LINE, "测试线二", List.of("PROD"))));

        Req change = new Req();
        change.spikeThreshold = 1;

        assertEquals(1, configs.update(response.id(), change.build(), "admin").effective().spikeThreshold(),
                "范围没变：不校验业务线是否仍启用，参数照常能改");
    }

    @Test
    void aConfigForAllLinesIsUniquePerEnvironmentAndItsEmployeeIsNotCheckedAgainstOneLine() {
        AgentDefinitionEntity outsider = staff("agent-2", "巡检员工乙",
                "[{\"businessLineCode\":\"" + OTHER_LINE + "\",\"environmentCode\":\"PROD\"}]");
        when(agentMapper.findAgent("agent-2")).thenReturn(outsider);
        Req req = new Req();
        req.line = "*";
        req.agentId = "agent-2";
        assertEquals("全部业务线", configs.create(req.build(), "ops").businessLineName(), "员工只有别的业务线的授权也能存：派发时逐个范围校验");

        Req duplicate = new Req();
        duplicate.line = "*";
        assertEquals("全部业务线在该环境下已有信号配置",
                assertThrows(IllegalArgumentException.class, () -> configs.create(duplicate.build(), "ops")).getMessage());
        Req allEnvironments = new Req();
        allEnvironments.line = "*";
        allEnvironments.environment = "";
        configs.create(allEnvironments.build(), "ops");

        Req forLine = new Req();
        forLine.agentId = "agent-2";
        assertEquals("巡检员工没有该业务线或环境的授权",
                assertThrows(IllegalArgumentException.class, () -> configs.create(forLine.build(), "ops")).getMessage(),
                "具体业务线的配置照常校验授权");
        assertEquals(2, configs.list().size());
    }
}
