package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.mcp.security.SensitiveDataMasker;
import cn.aslight.workhub.model.ops.BusinessLogSearchRequest;
import cn.aslight.workhub.model.ops.ElkSystemAlertLog;
import cn.aslight.workhub.model.ops.SystemAlertScopeResponse;
import cn.aslight.workhub.model.ops.SystemAlertScopeServiceResponse;
import cn.aslight.workhub.model.ops.SystemAlertScopeStreamResponse;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BusinessLogSearchServiceTest {

    private static final Instant NOW = Instant.parse("2026-08-23T00:00:00Z");

    @Test
    void shouldSearchSelectedScopeAndMaskSensitiveLogContent() {
        SystemAlertScopeService scopeService = mock(SystemAlertScopeService.class);
        ElasticsearchSystemAlertClient client = mock(ElasticsearchSystemAlertClient.class);
        McpAuditLogger auditLogger = mock(McpAuditLogger.class);
        when(scopeService.list("BL000001", "PROD", true)).thenReturn(List.of(selectedScope()));
        when(client.searchLogs(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(Integer.class)))
                .thenReturn(new ElasticsearchSystemAlertClient.LogSearchResult(List.of(new ElkSystemAlertLog(
                        "event-1", "scf-payment", "INFO", "BcmEventServer",
                        "phone=13800138000 password=plain Authorization: Bearer abc123 accountNo=6222021234567890 remote=10.20.30.40",
                        null, null, "trace-1", "req-1", Instant.parse("2026-08-22T23:58:00Z")
                )), false));
        BusinessLogSearchService service = new BusinessLogSearchService(
                scopeService, client, Clock.fixed(NOW, ZoneOffset.UTC), new SensitiveDataMasker(), auditLogger);

        var response = service.search(new BusinessLogSearchRequest(
                "BL000001", "prod", List.of("scf-payment"), List.of("INFO"),
                "2026-08-22T23:50:00Z", "2026-08-23T00:00:00Z",
                "查询当日交易明细", null, null, 20));

        assertEquals(1, response.count());
        assertTrue(response.dataMasked());
        String message = response.items().getFirst().message();
        assertTrue(message.contains("138****8000"));
        assertTrue(message.contains("password=******"));
        assertTrue(message.contains("Authorization: ******"));
        assertTrue(!message.contains("abc123"));
        assertTrue(message.contains("************7890"));
        assertTrue(message.contains("10.20.30.***"));
        verify(client).searchLogs(
                eq("scf-payment-*,scf-saps-*"), eq(List.of("scf-payment")), eq("PROD"), eq(List.of("INFO")),
                eq(Instant.parse("2026-08-22T23:50:00Z")), eq(NOW), eq("查询当日交易明细"),
                eq(null), eq(null), eq(20));
        verify(auditLogger).record(any());
    }

    @Test
    void shouldRejectServiceOutsideSelectedScopeAndLongInfoRange() {
        SystemAlertScopeService scopeService = mock(SystemAlertScopeService.class);
        when(scopeService.list("BL000001", "PROD", true)).thenReturn(List.of(selectedScope()));
        BusinessLogSearchService service = new BusinessLogSearchService(
                scopeService, mock(ElasticsearchSystemAlertClient.class), Clock.fixed(NOW, ZoneOffset.UTC),
                new SensitiveDataMasker(), mock(McpAuditLogger.class));

        IllegalArgumentException denied = assertThrows(IllegalArgumentException.class, () -> service.search(
                new BusinessLogSearchRequest("BL000001", "prod", List.of("other-service"), List.of("INFO"),
                        "2026-08-22T23:50:00Z", "2026-08-23T00:00:00Z", null, null, null, 20)));
        assertTrue(denied.getMessage().contains("不在业务线日志关注范围"));

        IllegalArgumentException tooLong = assertThrows(IllegalArgumentException.class, () -> service.search(
                new BusinessLogSearchRequest("BL000001", "prod", List.of("scf-payment"), List.of("INFO"),
                        "2026-08-21T23:00:00Z", "2026-08-23T00:00:00Z", null, null, null, 20)));
        assertTrue(tooLong.getMessage().contains("24小时"));
    }

    @Test
    void shouldRejectEmptySelectedServicesAndChangedScopeBeforeQuery() {
        var scopes=mock(SystemAlertScopeService.class); var client=mock(ElasticsearchSystemAlertClient.class);
        var service=new BusinessLogSearchService(scopes,client,Clock.fixed(NOW,ZoneOffset.UTC),new SensitiveDataMasker(),mock(McpAuditLogger.class));
        var request=new BusinessLogSearchRequest("BL000001","prod",List.of(),List.of(),null,null,null,null,null,20);
        when(scopes.list("BL000001","PROD",true)).thenReturn(List.of(new SystemAlertScopeResponse(1L,"BL000001","PROD","SELECTED",List.of(),List.of("logs-*"),true,null,null,null)));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.search(request))
                .getMessage().contains("没有启用服务"));
        when(scopes.list("BL000001","PROD",true)).thenReturn(List.of(new SystemAlertScopeResponse(1L,"BL000001","TEST","ALL",List.of(),List.of("logs-*"),true,null,null,null)));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.search(request))
                .getMessage().contains("范围已变化或停用"));
        org.mockito.Mockito.verifyNoInteractions(client);
    }

    @Test
    void shouldPreserveActualExecutionAndExposeContentTruncationWithoutSensitiveFilters() {
        var scopes=mock(SystemAlertScopeService.class); var client=mock(ElasticsearchSystemAlertClient.class);
        when(scopes.list("BL000001","PROD",true)).thenReturn(List.of(selectedScope()));
        var receipt=new LogQueryReceipt("a".repeat(64),NOW,NOW,"b".repeat(64),List.of(
                new cn.aslight.workhub.model.ops.BusinessLogQueryEvidence.Activity("scf-payment",3,NOW.minusSeconds(1),"c".repeat(64))));
        when(client.searchLogs(any(),any(),any(),any(),any(),any(),any(),any(),any(),any(Integer.class))).thenReturn(
                new ElasticsearchSystemAlertClient.LogSearchResult(List.of(),false,receipt),
                new ElasticsearchSystemAlertClient.LogSearchResult(List.of(new ElkSystemAlertLog("id","scf-payment","ERROR",null,"x".repeat(4001),null,null,null,null,NOW.minusSeconds(1))),false,receipt));
        var service=new BusinessLogSearchService(scopes,client,Clock.fixed(NOW,ZoneOffset.UTC),new SensitiveDataMasker(),mock(McpAuditLogger.class));
        var request=new BusinessLogSearchRequest("BL000001","prod",List.of("scf-payment"),List.of(),null,null,"private-search-value",null,null,20);
        var response=service.search(request); var proof=response.executionEvidence();
        assertTrue(proof.complete()); assertEquals(receipt.activities(),proof.activities()); assertEquals(NOW,proof.startedAt());
        var json=new tools.jackson.databind.ObjectMapper();
        assertEquals(AccountingExecutionEvidenceService.hash(json.writeValueAsString(proof.definition())),proof.definitionHash());
        assertTrue(!json.writeValueAsString(proof).contains("private-search-value"));
        var sanitized=new cn.aslight.workhub.service.agent.AgentToolData(json).sanitize(response);
        var roundtrip=json.treeToValue(json.valueToTree(sanitized).path("executionEvidence"),cn.aslight.workhub.model.ops.BusinessLogQueryEvidence.class);
        assertEquals(proof,roundtrip);
        var cut=service.search(request); assertTrue(cut.truncated()); assertTrue(!cut.executionEvidence().complete());
        assertEquals(4000,cut.items().getFirst().message().length());
    }

    // ---- REQ-a365eca5 聚类视图 ----

    private static final Instant CLUSTER_FROM = Instant.parse("2026-08-22T23:50:00Z");

    private BusinessLogSearchService clusterService(ElasticsearchSystemAlertClient client, McpAuditLogger auditLogger) {
        SystemAlertScopeService scopeService = mock(SystemAlertScopeService.class);
        when(scopeService.list("BL000001", "PROD", true)).thenReturn(List.of(selectedScope()));
        return new BusinessLogSearchService(scopeService, client, Clock.fixed(NOW, ZoneOffset.UTC),
                new SensitiveDataMasker(), auditLogger);
    }

    private static ElkSystemAlertLog log(String id, String service, String level, String message, String traceId, long secondsAgo) {
        return new ElkSystemAlertLog(id, service, level, "PayService", message, null, null, traceId, null,
                NOW.minusSeconds(secondsAgo));
    }

    private static ElasticsearchSystemAlertClient.LogCountSummary summary(long total, String service, String level, long count) {
        return new ElasticsearchSystemAlertClient.LogCountSummary(total,
                List.of(new ElasticsearchSystemAlertClient.ServiceLevelCount(service, level, count)), false);
    }

    private static BusinessLogSearchRequest clustered(Integer sampleLimit) {
        return new BusinessLogSearchRequest("BL000001", "prod", null, List.of("ERROR"), CLUSTER_FROM.toString(),
                NOW.toString(), null, null, null, null, "clustered", null, sampleLimit);
    }

    @Test
    void clustered_sampleCoveringEveryHitGivesExactCountsPerMessageTemplate() {
        ElasticsearchSystemAlertClient client = mock(ElasticsearchSystemAlertClient.class);
        when(client.countLogs(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(summary(5, "scf-payment", "ERROR", 3));
        when(client.fetchLogSamples(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(new ElasticsearchSystemAlertClient.LogSamples(List.of(
                        log("e1", "scf-payment", "ERROR", "订单 123 扣款失败", "trace-1", 10),
                        log("e2", "scf-payment", "ERROR", "订单 456 扣款失败", "trace-2", 20),
                        log("e3", "scf-saps", "ERROR", "余额不足", "trace-3", 30),
                        log("e4", "scf-payment", "ERROR", "订单 789 扣款失败", "trace-1", 40),
                        log("e5", "scf-saps", "ERROR", "余额不足", null, 50)), true));

        var response = clusterService(client, mock(McpAuditLogger.class)).searchClustered(clustered(null));

        assertEquals("EXACT", response.countKind());
        assertEquals(5L, response.totalHits());
        assertEquals(5, response.sampleSize());
        assertEquals(1.0, response.coverage());
        assertEquals(2, response.clusters().size());
        var top = response.clusters().getFirst();
        assertEquals("scf-payment", top.service());
        assertEquals(3, top.count());
        assertEquals(2, top.samples().size());
        assertEquals(List.of("trace-1", "trace-2"), top.traceIds());
        assertEquals(NOW.minusSeconds(40), top.firstAt());
        assertEquals(NOW.minusSeconds(10), top.lastAt());
        assertEquals(2, response.clusters().get(1).count());
        assertEquals("scf-saps", response.clusters().get(1).service());
        assertTrue(!top.messageTemplate().contains("123") && !top.messageTemplate().contains("456"));
        assertEquals(1, response.byServiceLevel().size());
        assertFalse(response.truncated());
        verify(client).fetchLogSamples(eq("scf-payment-*,scf-saps-*"), eq(List.of("scf-payment", "scf-saps")), eq("PROD"),
                eq(List.of("ERROR")), eq(CLUSTER_FROM), eq(NOW), eq(null), eq(null), eq(null), eq(null), eq(5));
        verify(client, org.mockito.Mockito.never()).searchLogs(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt());
    }

    @Test
    void clustered_partialSampleIsLabelledWithItsCoverage() {
        ElasticsearchSystemAlertClient client = mock(ElasticsearchSystemAlertClient.class);
        when(client.countLogs(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(summary(100, "scf-payment", "ERROR", 100));
        when(client.fetchLogSamples(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(new ElasticsearchSystemAlertClient.LogSamples(List.of(
                        log("e1", "scf-payment", "ERROR", "订单 1 扣款失败", "t1", 10),
                        log("e2", "scf-payment", "ERROR", "订单 2 扣款失败", "t2", 20),
                        log("e3", "scf-payment", "ERROR", "余额不足", "t3", 30),
                        log("e4", "scf-payment", "ERROR", "余额不足", "t4", 40)), true));

        var response = clusterService(client, mock(McpAuditLogger.class)).searchClustered(clustered(4));

        assertEquals("SAMPLE", response.countKind());
        assertEquals(100L, response.totalHits());
        assertEquals(4, response.sampleSize());
        assertEquals(0.04, response.coverage());
        assertEquals(4, response.clusters().stream().mapToInt(cluster -> cluster.count()).sum());
        assertEquals(2, response.clusters().size());
    }

    @Test
    void clustered_rejectedAggregationKeepsOnlySampleCountsAndSaysSo() {
        ElasticsearchSystemAlertClient client = mock(ElasticsearchSystemAlertClient.class);
        when(client.countLogs(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new ElasticsearchSystemAlertClient.LogCountUnavailableException("HTTP 400", null));
        when(client.fetchLogSamples(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(new ElasticsearchSystemAlertClient.LogSamples(List.of(
                        log("e1", "scf-payment", "ERROR", "余额不足", "t1", 10)), false));

        var response = clusterService(client, mock(McpAuditLogger.class)).searchClustered(clustered(null));

        assertNull(response.totalHits());
        assertTrue(response.byServiceLevel().isEmpty());
        assertNull(response.coverage());
        assertEquals("SAMPLE", response.countKind());
        assertEquals(1, response.clusters().getFirst().count());
        assertTrue(response.note() != null && response.note().contains("样本"));
    }

    @Test
    void clustered_rejectsUnknownViewAndClusterOnlyArgumentsOnTheRawView() {
        ElasticsearchSystemAlertClient client = mock(ElasticsearchSystemAlertClient.class);
        BusinessLogSearchService service = clusterService(client, mock(McpAuditLogger.class));

        assertThrows(IllegalArgumentException.class, () -> service.searchClustered(new BusinessLogSearchRequest(
                "BL000001", "PROD", null, List.of("ERROR"), null, null, null, null, null, null, "summary", null, null)));
        assertThrows(IllegalArgumentException.class, () -> service.search(new BusinessLogSearchRequest(
                "BL000001", "PROD", null, List.of("ERROR"), null, null, null, null, null, null, null, "PayException", null)));
        assertThrows(IllegalArgumentException.class, () -> service.search(new BusinessLogSearchRequest(
                "BL000001", "PROD", null, List.of("ERROR"), null, null, null, null, null, null, null, null, 50)));
        assertThrows(IllegalArgumentException.class, () -> service.searchClustered(clustered(5_000)));
        assertThrows(IllegalArgumentException.class, () -> service.search(clustered(null)));
        verifyNoInteractions(client);
    }

    @Test
    void clustered_capsTheClusterListAndMarksItTruncated() {
        ElasticsearchSystemAlertClient client = mock(ElasticsearchSystemAlertClient.class);
        when(client.countLogs(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(summary(40, "scf-payment", "ERROR", 40));
        List<ElkSystemAlertLog> distinct = new java.util.ArrayList<>();
        for (int i = 0; i < 40; i++) {
            distinct.add(log("e" + i, "scf-payment", "ERROR", "错误类型" + (char) ('A' + i / 10) + " 变体" + switch (i % 10) {
                case 0 -> "一"; case 1 -> "二"; case 2 -> "三"; case 3 -> "四"; case 4 -> "五";
                case 5 -> "六"; case 6 -> "七"; case 7 -> "八"; case 8 -> "九"; default -> "十";
            }, null, i));
        }
        when(client.fetchLogSamples(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(new ElasticsearchSystemAlertClient.LogSamples(distinct, false));

        var response = clusterService(client, mock(McpAuditLogger.class)).searchClustered(clustered(null));

        assertEquals(30, response.clusterCount());
        assertTrue(response.truncated());
        assertEquals("EXACT", response.countKind());
    }

    @Test
    void clustered_samplesAreMaskedAndStacksAreCutToThirtyLines() {
        ElasticsearchSystemAlertClient client = mock(ElasticsearchSystemAlertClient.class);
        when(client.countLogs(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(summary(1, "scf-payment", "ERROR", 1));
        String stack = String.join("\n", java.util.Collections.nCopies(50, "\tat cn.aslight.pay.PayService.call(PayService.java:1)"));
        when(client.fetchLogSamples(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt()))
                .thenReturn(new ElasticsearchSystemAlertClient.LogSamples(List.of(new ElkSystemAlertLog(
                        "e1", "scf-payment", "ERROR", "PayService", "扣款失败 password=plain remote=10.20.30.40",
                        "PayException", stack, "trace-1", null, NOW.minusSeconds(1))), false));

        var response = clusterService(client, mock(McpAuditLogger.class)).searchClustered(clustered(null));

        var sample = response.clusters().getFirst().samples().getFirst();
        assertTrue(sample.message().contains("password=******"));
        assertTrue(!sample.message().contains("plain"));
        assertEquals(30, sample.stackTrace().lines().count());
        assertEquals("PayException", response.clusters().getFirst().errorType());
    }

    @Test
    void clustered_noHitsSkipsTheSampleQuery() {
        ElasticsearchSystemAlertClient client = mock(ElasticsearchSystemAlertClient.class);
        when(client.countLogs(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new ElasticsearchSystemAlertClient.LogCountSummary(0, List.of(), false));

        var response = clusterService(client, mock(McpAuditLogger.class)).searchClustered(clustered(null));

        assertTrue(response.clusters().isEmpty());
        assertEquals(0, response.sampleSize());
        assertEquals("EXACT", response.countKind());
        assertNull(response.coverage());
        verify(client, org.mockito.Mockito.never()).fetchLogSamples(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), anyInt());
    }

    @Test
    void clustered_failedSampleQueryIsAuditedAndPropagated() {
        ElasticsearchSystemAlertClient client = mock(ElasticsearchSystemAlertClient.class);
        McpAuditLogger auditLogger = mock(McpAuditLogger.class);
        when(client.countLogs(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(summary(3, "scf-payment", "ERROR", 3));
        when(client.fetchLogSamples(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt()))
                .thenThrow(new IllegalStateException("ELK连接或响应异常"));

        assertThrows(IllegalStateException.class,
                () -> clusterService(client, auditLogger).searchClustered(clustered(null)));
        org.mockito.ArgumentCaptor<Map<String, Object>> captor = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(auditLogger).record(captor.capture());
        assertEquals("FAILED", captor.getValue().get("result"));
        assertEquals("clustered", captor.getValue().get("view"));
    }

    private SystemAlertScopeResponse selectedScope() {
        return new SystemAlertScopeResponse(
                1L, "BL000001", "PROD", "SELECTED",
                List.of(
                        new SystemAlertScopeServiceResponse(1L, "支付", "scf-payment", true),
                        new SystemAlertScopeServiceResponse(2L, "账务", "scf-saps", true),
                        new SystemAlertScopeServiceResponse(3L, "停用", "disabled", false)
                ),
                List.of("scf-payment-*", "scf-saps-*"), true, null, null, null);
    }

    // ---- REQ-ac608c0d 日志来源按范围选择 ----

    /** 改成 LTS 来源的范围：索引模式还留着，读取目标是两条日志流。 */
    private SystemAlertScopeResponse ltsScope() {
        return new SystemAlertScopeResponse(
                1L, "BL000001", "PROD", "SELECTED",
                List.of(new SystemAlertScopeServiceResponse(1L, "支付", "scf-payment", true)),
                List.of("scf-payment-*"), true, null, null, null, "LTS",
                List.of(new SystemAlertScopeStreamResponse(1L, "group-1", "stream-a"),
                        new SystemAlertScopeStreamResponse(2L, "group-1", "stream-b")));
    }

    private BusinessLogSearchService service(SystemAlertScopeService scopes, List<LogSearchPort> ports) {
        return new BusinessLogSearchService(scopes, ports, Clock.fixed(NOW, ZoneOffset.UTC), new SensitiveDataMasker(),
                mock(McpAuditLogger.class));
    }

    @Test
    void ltsScopeIsSearchedThroughTheLtsPortByLogStreamsAndReportsItsSource() {
        var scopes = mock(SystemAlertScopeService.class); var elkClient = mock(ElasticsearchSystemAlertClient.class);
        when(scopes.list("BL000001", "PROD", true)).thenReturn(List.of(ltsScope()));
        var lts = mock(LogSearchPort.class);
        when(lts.sourceType()).thenReturn("LTS");
        when(lts.searchLogs(any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt())).thenReturn(
                new LogSearchPort.SearchResult(List.of(log("e1", "scf-payment", "ERROR", "余额不足", "t1", 10)), false,
                        new LogQueryReceipt("a".repeat(64), NOW, NOW, "b".repeat(64), List.of())));

        var response = service(scopes, List.of(new ElasticsearchLogSearchAdapter(elkClient), lts)).search(
                new BusinessLogSearchRequest("BL000001", "prod", List.of("scf-payment"), List.of("ERROR"),
                        "2026-08-22T23:50:00Z", "2026-08-23T00:00:00Z", null, null, null, 20));

        assertEquals("LTS", response.sourceType()); assertEquals(1, response.count());
        // indexPatterns 字段名没变，内容换成该范围的读取目标（日志组/日志流）。
        assertEquals(List.of("group-1/stream-a", "group-1/stream-b"), response.indexPatterns());
        assertEquals(List.of("group-1/stream-a", "group-1/stream-b"), response.executionEvidence().definition().indexPatterns());
        verify(lts).searchLogs(eq("group-1/stream-a,group-1/stream-b"), eq(List.of("scf-payment")), eq("PROD"), eq(List.of("ERROR")),
                eq(Instant.parse("2026-08-22T23:50:00Z")), eq(NOW), eq(null), eq(null), eq(null), eq(20));
        verifyNoInteractions(elkClient);
    }

    @Test
    void ltsScopeWithoutStreamsOrWithoutInstalledPortIsRejectedBeforeAnyQuery() {
        var scopes = mock(SystemAlertScopeService.class); var elkClient = mock(ElasticsearchSystemAlertClient.class);
        var noStreams = new SystemAlertScopeResponse(1L, "BL000001", "PROD", "SELECTED", List.of(),
                List.of("scf-payment-*"), true, null, null, null, "LTS", List.of());
        when(scopes.list("BL000001", "PROD", true)).thenReturn(List.of(noStreams));
        var lts = mock(LogSearchPort.class);
        var service = service(scopes, List.of(new ElasticsearchLogSearchAdapter(elkClient), lts));
        var request = new BusinessLogSearchRequest("BL000001", "prod", null, List.of(), null, null, null, null, null, 20);

        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.search(request)).getMessage().contains("没有配置日志流"));
        // 范围是 LTS、实现却没装进来：明确报错，不回退到 ELK 去读别的库。
        when(scopes.list("BL000001", "PROD", true)).thenReturn(List.of(ltsScope()));
        var onlyElk = service(scopes, List.of(new ElasticsearchLogSearchAdapter(elkClient)));
        assertTrue(assertThrows(IllegalStateException.class, () -> onlyElk.search(request)).getMessage().contains("日志来源未安装：LTS"));
        verifyNoInteractions(elkClient, lts);
    }

    @Test
    void clusteredViewUsesLtsCountsAndSamplesWhenTheScopeIsLts() {
        var scopes = mock(SystemAlertScopeService.class);
        when(scopes.list("BL000001", "PROD", true)).thenReturn(List.of(ltsScope()));
        var lts = mock(LogSearchPort.class);
        when(lts.sourceType()).thenReturn("LTS");
        when(lts.countLogs(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(
                new LogSearchPort.CountSummary(3, List.of(new LogSearchPort.ServiceLevelCount("scf-payment", "ERROR", 3)), false));
        when(lts.fetchLogSamples(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), anyInt())).thenReturn(
                new LogSearchPort.Samples(List.of(
                        log("e1", "scf-payment", "ERROR", "订单 1 扣款失败", "t1", 10),
                        log("e2", "scf-payment", "ERROR", "订单 2 扣款失败", "t2", 20),
                        log("e3", "scf-payment", "ERROR", "余额不足", "t3", 30)), false));

        var response = service(scopes, List.of(lts)).searchClustered(clustered(null));

        assertEquals("EXACT", response.countKind()); assertEquals(3L, response.totalHits()); assertEquals(2, response.clusters().size());
        assertEquals(1, response.byServiceLevel().size()); assertEquals(3L, response.byServiceLevel().getFirst().count());
        verify(lts).fetchLogSamples(eq("group-1/stream-a,group-1/stream-b"), eq(List.of("scf-payment")), eq("PROD"),
                eq(List.of("ERROR")), eq(CLUSTER_FROM), eq(NOW), eq(null), eq(null), eq(null), eq(null), eq(3));
    }
}
