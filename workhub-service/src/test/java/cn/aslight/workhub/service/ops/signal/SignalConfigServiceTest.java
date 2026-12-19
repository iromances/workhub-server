package cn.aslight.workhub.service.ops.signal;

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
}
