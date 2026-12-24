package cn.aslight.workhub.service.ops.lts;

import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@code lts.alert} 配置组 → 运行时配置。未启用时什么都不校验；启用后必填项、取值范围、密钥类型逐项把关，报错里不带密钥内容。 */
class LtsAlertRuntimeConfigServiceTest {

    private static final String GROUP = "lts.alert";
    /** 仅用于测试的值，不是任何真实账号的密钥。 */
    private static final String AK = "ak-plain-value-for-test";
    private static final String SK = "sk-plain-value-for-test";

    private final SysConfigService sysConfig = mock(SysConfigService.class);
    private final LtsAlertRuntimeConfigService service = new LtsAlertRuntimeConfigService(sysConfig);
    private final Map<String, String> values = new HashMap<>(Map.of(
            "enabled", "true", "region", "cn-north-4", "projectId", "071fe245-9cf6-4d75-822d-000000000001"));

    /** 一份能用的配置：ak、sk 是加密类型。之后可以单独改某一项再读。 */
    private void enable() {
        when(sysConfig.findPlainValues(GROUP)).thenReturn(values);
        when(sysConfig.findPlainValue(GROUP, "ak")).thenReturn("******");
        when(sysConfig.findPlainValue(GROUP, "sk")).thenReturn("******");
        when(sysConfig.requireSecretValue(GROUP, "ak")).thenReturn(AK);
        when(sysConfig.requireSecretValue(GROUP, "sk")).thenReturn(SK);
    }

    /** 按当前配置读取，返回应当抛出的那条错误。 */
    private IllegalStateException rejected() {
        enable();
        return assertThrows(IllegalStateException.class, service::current);
    }

    @Test
    void missingOrFalseSwitchMeansDisabledAndNothingElseIsRead() {
        when(sysConfig.findPlainValues(GROUP)).thenReturn(Map.of());
        var absent = service.current();
        assertFalse(absent.enabled()); assertNull(absent.ak()); assertNull(absent.sk());

        values.put("enabled", "false");
        enable();
        assertFalse(service.current().enabled());
        verify(sysConfig, never()).requireSecretValue(anyString(), anyString());
        verify(sysConfig, never()).findPlainValue(anyString(), anyString());

        values.put("enabled", "maybe");
        assertEquals("LTS系统配置非法：lts.alert.enabled", rejected().getMessage());
    }

    @Test
    void enabledConfigGetsDefaultsAndTheRegionsStandardEndpoint() {
        enable();

        var config = service.current();

        assertTrue(config.enabled());
        assertEquals("https://lts.cn-north-4.myhuaweicloud.com", config.endpoint());
        assertEquals(AK, config.ak());
        assertEquals(SK, config.sk());
        assertEquals(5, config.connectTimeoutSeconds()); assertEquals(30, config.requestTimeoutSeconds());
        assertEquals(500, config.pageSize()); assertEquals(2000, config.maxEventsPerRun()); assertEquals(10, config.lookbackMinutes());
        assertTrue(config.reconcileCount()); assertEquals(4, config.maxConcurrency());
        assertEquals("JSON", config.contentFormat());
        assertEquals("appName", config.serviceField()); assertEquals("level", config.levelField()); assertEquals("ERROR", config.errorLevel());
        assertEquals("logger_name", config.loggerField()); assertEquals("message", config.messageField());
        assertEquals("stack_trace", config.stackTraceField()); assertEquals("TID", config.traceIdField());
        // 这两项默认不配：没配时按 Trace ID、请求 ID 检索会被明确拒绝，而不是悄悄忽略条件。
        assertNull(config.errorTypeField()); assertNull(config.requestIdField());
    }

    @Test
    void optionalValuesAreReadWithTheirRanges() {
        values.putAll(Map.ofEntries(
                Map.entry("endpoint", "https://lts.example.internal///"), Map.entry("contentFormat", "text"), Map.entry("pageSize", "1000"),
                Map.entry("maxEventsPerRun", "3000"), Map.entry("lookbackMinutes", "30"), Map.entry("reconcileCount", "false"),
                Map.entry("maxConcurrency", "8"), Map.entry("requestTimeoutSeconds", "45"), Map.entry("serviceField", "service.name"),
                Map.entry("errorTypeField", "error.type"), Map.entry("requestIdField", "request.id")));
        enable();

        var config = service.current();

        assertEquals("https://lts.example.internal", config.endpoint());
        assertEquals("TEXT", config.contentFormat());
        assertEquals(1000, config.pageSize()); assertEquals(3000, config.maxEventsPerRun()); assertEquals(30, config.lookbackMinutes());
        assertFalse(config.reconcileCount()); assertEquals(8, config.maxConcurrency()); assertEquals(45, config.requestTimeoutSeconds());
        assertEquals("service.name", config.serviceField()); assertEquals("error.type", config.errorTypeField()); assertEquals("request.id", config.requestIdField());
    }

    @Test
    void invalidValuesAreRejectedOneItemAtATime() {
        values.put("region", "CN_NORTH_4");
        assertEquals("LTS系统配置非法：lts.alert.region", rejected().getMessage());
        values.put("region", "cn-north-4");

        values.put("endpoint", "http://lts.cn-north-4.myhuaweicloud.com");
        assertEquals("LTS系统配置非法：lts.alert.endpoint（必须是 https 地址）", rejected().getMessage());
        values.put("endpoint", "https://user:pass@lts.cn-north-4.myhuaweicloud.com");
        assertEquals("LTS系统配置非法：lts.alert.endpoint（必须是 https 地址）", rejected().getMessage());
        values.remove("endpoint");

        values.put("pageSize", "2001");
        assertEquals("LTS系统配置非法：lts.alert.pageSize", rejected().getMessage());
        values.put("pageSize", "0");
        assertEquals("LTS系统配置非法：lts.alert.pageSize", rejected().getMessage());
        values.remove("pageSize");

        values.put("maxConcurrency", "17");
        assertEquals("LTS系统配置非法：lts.alert.maxConcurrency", rejected().getMessage());
        values.remove("maxConcurrency");

        values.put("serviceField", "app name");
        assertEquals("LTS系统配置非法：lts.alert.serviceField", rejected().getMessage());
        values.remove("serviceField");

        values.put("contentFormat", "XML");
        assertEquals("LTS系统配置非法：lts.alert.contentFormat", rejected().getMessage());
        values.remove("contentFormat");

        values.put("reconcileCount", "yes");
        assertEquals("LTS系统配置非法：lts.alert.reconcileCount", rejected().getMessage());
        values.remove("reconcileCount");

        values.remove("projectId");
        assertEquals("LTS系统配置缺失：lts.alert.projectId", rejected().getMessage());
    }

    @Test
    void secretsMustBeEncryptedTypeItemsAndAreNeverEchoedInErrors() {
        enable();
        when(sysConfig.findPlainValue(GROUP, "ak")).thenReturn(null);
        assertEquals("LTS系统配置缺失：lts.alert.ak", assertThrows(IllegalStateException.class, service::current).getMessage());

        // 配成了明文类型：只说「必须是加密类型」，不带明文值。
        when(sysConfig.findPlainValue(GROUP, "ak")).thenReturn("******");
        when(sysConfig.findPlainValue(GROUP, "sk")).thenReturn(SK);
        when(sysConfig.requireSecretValue(GROUP, "sk"))
                .thenThrow(new IllegalArgumentException("密钥配置不存在、未启用或不是加密类型：" + GROUP + ".sk"));
        String message = assertThrows(IllegalStateException.class, service::current).getMessage();
        assertEquals("LTS系统配置非法：lts.alert.sk（必须是加密类型）", message);
        assertFalse(message.contains(AK)); assertFalse(message.contains(SK));
    }

    @Test
    void sourceBindingIgnoresTheKeysButFollowsEverythingElse() {
        enable();
        var client = new LtsLogSourceClient(service);
        var first = service.current();

        // 换了 SK：来源绑定不变，旧回执照样能核对。
        when(sysConfig.requireSecretValue(GROUP, "sk")).thenReturn(SK + "-rotated");
        var rotated = service.current();
        assertEquals(client.targetBinding(first), client.targetBinding(rotated));

        values.put("pageSize", "100");
        assertNotEquals(client.targetBinding(first), client.targetBinding(service.current()));

        // 去掉密钥的副本里没有 AK、SK（这份才允许进摘要）。
        assertFalse(rotated.withoutSecrets().toString().contains(AK));
        assertFalse(rotated.withoutSecrets().toString().contains(SK));
        assertEquals(AK, rotated.ak());
    }
}
