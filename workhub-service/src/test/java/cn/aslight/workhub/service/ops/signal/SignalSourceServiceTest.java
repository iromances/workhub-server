package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalSourceEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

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

/** 信号源登记（REQ-8537152e，T-05）：内置来源、新增来源的校验与增删改、写入准入。 */
class SignalSourceServiceTest extends PatrolSignalTestBase {

    private static SignalModels.SignalSourceRequest request(String name, String type, String mode, Integer interval, Boolean enabled) {
        return new SignalModels.SignalSourceRequest(name, type, mode, interval, enabled, "说明");
    }

    private SignalSourceEntity source(String code) {
        return sources.list().stream().filter(source -> code.equals(source.getSourceCode())).findFirst().orElseThrow();
    }

    @Test
    void theBuiltInSourcesAreSeededWithTheAgreedSwitches() {
        List<SignalSourceEntity> all = sources.list();

        assertEquals(7, all.size());
        assertTrue(source("ELK").getEnabled());
        assertEquals("LOG", source("ELK").getSignalType());
        assertEquals("SCHEDULED", source("ELK").getCollectMode());
        assertTrue(source("XXL_JOB").getEnabled());
        assertEquals("STATE", source("XXL_JOB").getSignalType());
        for (String deferred : List.of("MQ", "SENTRY", "SERVER", "SERVICE")) {
            assertFalse(source(deferred).getEnabled(), deferred + " 本期不接，登记后停用");
        }
        assertFalse(source("ELK_SLOW_SQL").getEnabled(), "慢 SQL 默认不参与巡检（v1.9）");
        assertEquals("LOG", source("ELK_SLOW_SQL").getSignalType());
        assertEquals(Set.of("ELK"), sources.enabledLogCodes());
        assertEquals(Set.of("XXL_JOB"), sources.enabledStateCodes());
    }

    @Test
    void slowSqlIsABuiltInSourceThatStaysOffUntilItIsSwitchedOn() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> sources.delete("ELK_SLOW_SQL", "ops")).getMessage().contains("不能删除"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> sources.create("ELK_SLOW_SQL", request("慢 SQL", "LOG", "SCHEDULED", 60, true), "ops")).getMessage().contains("已存在"));

        SignalSourceEntity enabled = sources.update("ELK_SLOW_SQL", request("慢 SQL", "LOG", "SCHEDULED", 60, true), "ops");

        assertTrue(enabled.getEnabled());
        assertEquals(Set.of("ELK", "ELK_SLOW_SQL"), sources.enabledLogCodes(), "打开后慢 SQL 参与归并");
        verify(audit).operation(eq("ops"), eq("ops:system-alert:manage"), eq("UPDATE"), eq("SIGNAL_SOURCE"), eq("ELK_SLOW_SQL"),
                anyString(), anyString(), eq("SUCCESS"), isNull(), isNull());

        sources.update("ELK_SLOW_SQL", request("慢 SQL", "LOG", "SCHEDULED", 60, false), "ops");
        assertEquals(Set.of("ELK"), sources.enabledLogCodes(), "再关掉就又不参与");
    }

    @Test
    void theSlowSqlSourceSeedCanBeAppliedAgainWithoutTouchingTheSwitch() throws Exception {
        sources.update("ELK_SLOW_SQL", request("慢 SQL", "LOG", "SCHEDULED", 60, true), "ops");
        long before = jdbc.queryForObject("SELECT COUNT(*) FROM ops_signal_source", Long.class);

        for (String sql : slowSqlSourceStatements()) jdbc.execute(sql);

        assertEquals(before, jdbc.queryForObject("SELECT COUNT(*) FROM ops_signal_source", Long.class), "迁移重复执行不重复登记");
        assertTrue(source("ELK_SLOW_SQL").getEnabled(), "重复执行不改管理员已经打开的开关");
    }

    @Test
    void builtInSourcesCannotBeDeletedOnlyDisabled() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> sources.delete("ELK", "ops"));
        assertTrue(ex.getMessage().contains("不能删除"));

        sources.update("SENTRY", request("Sentry 前端错误", "LOG", "PUSH", null, true), "ops");
        assertEquals(Set.of("ELK", "SENTRY"), sources.enabledLogCodes());
        sources.update("ELK", request("ELK 错误日志", "LOG", "SCHEDULED", 60, false), "ops");
        assertEquals(Set.of("SENTRY"), sources.enabledLogCodes(), "停用的来源不再参与归并");
        assertNotNull(source("ELK"), "停用不等于删除");
    }

    @Test
    void xxlJobTaskFailuresAreABuiltInSourceThatCanOnlyBeDisabled() throws Exception {
        applyXxlJobTaskSourceMigration();
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> sources.delete("XXL_JOB_TASK", "ops"));
        assertTrue(ex.getMessage().contains("不能删除"));

        sources.update("XXL_JOB_TASK", request("xxljob 任务失败", "LOG", "SCHEDULED", 60, false), "ops");
        assertFalse(sources.enabledLogCodes().contains("XXL_JOB_TASK"), "停用后归并与采集都跳过它");
        assertNotNull(source("XXL_JOB_TASK"));
    }

    @Test
    void aCustomSourceCanBeRegisteredUpdatedAndRemoved() {
        SignalSourceEntity created = sources.create(" sentry_web ", request("Sentry 网页端", "log", "push", null, true), "ops");

        assertEquals("SENTRY_WEB", created.getSourceCode(), "来源编码统一成大写");
        assertEquals("LOG", created.getSignalType());
        assertEquals("PUSH", created.getCollectMode());
        assertNull(created.getDefaultIntervalSeconds(), "实时推送的来源没有采集周期");
        assertTrue(created.getEnabled());
        verify(audit).operation(eq("ops"), eq("ops:system-alert:manage"), eq("CREATE"), eq("SIGNAL_SOURCE"), eq("SENTRY_WEB"),
                isNull(), contains("SENTRY_WEB"), eq("SUCCESS"), isNull(), isNull());

        SignalSourceEntity updated = sources.update("SENTRY_WEB", request("Sentry 网页端", "STATE", "SCHEDULED", 120, true), "admin");
        assertEquals("STATE", updated.getSignalType());
        assertEquals(120, updated.getDefaultIntervalSeconds());
        verify(audit).operation(eq("admin"), eq("ops:system-alert:manage"), eq("UPDATE"), eq("SIGNAL_SOURCE"), eq("SENTRY_WEB"),
                anyString(), anyString(), eq("SUCCESS"), isNull(), isNull());

        assertThrows(IllegalArgumentException.class, () -> sources.delete("SENTRY_WEB", "ops"), "启用中的来源要先停用");
        sources.update("SENTRY_WEB", request("Sentry 网页端", "STATE", "SCHEDULED", 120, false), "admin");
        sources.delete("SENTRY_WEB", "ops");
        assertEquals(7, sources.list().size());
        verify(audit).operation(eq("ops"), eq("ops:system-alert:manage"), eq("DELETE"), eq("SIGNAL_SOURCE"), eq("SENTRY_WEB"),
                anyString(), isNull(), eq("SUCCESS"), isNull(), isNull());
        verify(audit, never()).operation(anyString(), anyString(), eq("CREATE"), eq("SIGNAL_SOURCE"), eq("NOPE"),
                any(), any(), any(), any(), any());
    }

    @Test
    void registrationValidatesTheCodeTypeModeAndInterval() {
        for (var invalid : List.of(
                request("名字", "METRIC", "SCHEDULED", 60, true),
                request("名字", "LOG", "REALTIME", 60, true),
                request("名字", "LOG", "SCHEDULED", null, true),
                request("名字", "LOG", "SCHEDULED", 0, true),
                request("", "LOG", "SCHEDULED", 60, true),
                new SignalModels.SignalSourceRequest("a".repeat(65), "LOG", "SCHEDULED", 60, true, null))) {
            assertThrows(IllegalArgumentException.class, () -> sources.create("NEW_SOURCE", invalid, "ops"));
        }
        assertThrows(IllegalArgumentException.class, () -> sources.create("1BAD", request("名字", "LOG", "SCHEDULED", 60, true), "ops"));
        assertThrows(IllegalArgumentException.class, () -> sources.create("BAD-CODE", request("名字", "LOG", "SCHEDULED", 60, true), "ops"));
        assertThrows(IllegalArgumentException.class, () -> sources.create("ELK", request("名字", "LOG", "SCHEDULED", 60, true), "ops"), "内置来源不能重复登记");
        verify(audit, never()).operation(anyString(), anyString(), eq("CREATE"), eq("SIGNAL_SOURCE"), anyString(), any(), any(), any(), any(), any());
    }

    @Test
    void theWriteGateChecksRegistrationSwitchAndType() {
        assertEquals("ELK", sources.requireWritable("ELK", SignalSourceService.LOG).getSourceCode());
        String disabled = assertThrows(IllegalArgumentException.class, () -> sources.requireWritable("MQ", SignalSourceService.STATE)).getMessage();
        assertTrue(disabled.contains("已停用"));
        String mismatched = assertThrows(IllegalArgumentException.class, () -> sources.requireWritable("XXL_JOB", SignalSourceService.LOG)).getMessage();
        assertTrue(mismatched.contains("状态类"));
        assertThrows(IllegalArgumentException.class, () -> sources.requireWritable("NOPE", SignalSourceService.LOG));
        assertThrows(IllegalArgumentException.class, () -> sources.requireWritable(null, SignalSourceService.LOG));
        assertThrows(IllegalArgumentException.class, () -> sources.get("NOPE"));
    }
}
