package cn.aslight.workhub.service.ops.lts;

import cn.aslight.workhub.model.ops.ElkSystemAlertLog;
import cn.aslight.workhub.model.ops.SystemAlertScopeEntity;
import cn.aslight.workhub.service.ops.LogQueryReceipt;
import cn.aslight.workhub.service.ops.LogSearchPort;
import cn.aslight.workhub.service.ops.SystemAlertLogSource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 华为云 LTS 日志来源，对着本机的假 LTS 跑。假 LTS 按 labels、游标、条数过滤并给条数，和真接口的约定一致。
 * 真接口尚未验证的几点（Design 1.4 的 L-1…L-9：网络可达、日志是不是 JSON、labels 过滤是否生效、序列号的时间含义、
 * 翻页稳定性、count 是否精确）要等拿到密钥后实测；这里只证明客户端按约定发请求、按约定处理响应。
 */
class LtsLogSourceClientTest {

    private static final Instant FROM = Instant.parse("2026-12-25T09:30:00Z");
    private static final Instant TO = Instant.parse("2026-12-25T09:40:00Z");
    private static final String STREAM = "group-1/stream-1";
    private static final String QUERY_PATH = "/v2/project-1/groups/group-1/streams/stream-1/content/query";
    /** 序列号 = 秒（10 位）+ 纳秒（9 位）。 */
    private static final String L1 = "1798191259123456789";     // 09:34:19.123
    private static final String L2 = "1798191300000000000";     // 09:35:00
    private static final String L4 = "1798191540000000000";     // 09:39:00
    private static final String L3 = "1798191599123456789";     // 09:39:59.123
    private static final String L5 = "1798191030000000000";     // 09:30:30
    private static final String OUTSIDE = "1798191700000000000"; // 09:41:40，窗口外
    private static final Instant AT_L1 = Instant.parse("2026-12-25T09:34:19.123Z");
    private static final Instant AT_L2 = Instant.parse("2026-12-25T09:35:00Z");
    private static final Instant AT_L3 = Instant.parse("2026-12-25T09:39:59.123Z");

    private final ObjectMapper json = new ObjectMapper();
    private final List<JsonNode> bodies = Collections.synchronizedList(new ArrayList<>());
    private final List<String> paths = Collections.synchronizedList(new ArrayList<>());
    private final List<String> authorizations = Collections.synchronizedList(new ArrayList<>());
    private final List<String> dates = Collections.synchronizedList(new ArrayList<>());
    private final FakeLts lts = new FakeLts();
    private HttpServer server;
    private LtsAlertRuntimeConfigService configService;
    private LtsLogSourceClient client;

    @BeforeEach
    void startFakeLts() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            JsonNode body = json.readTree(exchange.getRequestBody());
            bodies.add(body);
            paths.add(exchange.getRequestURI().getPath());
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            dates.add(exchange.getRequestHeaders().getFirst("X-Sdk-Date"));
            Reply reply = lts.handle(body);
            byte[] payload = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.status(), payload.length);
            exchange.getResponseBody().write(payload);
            exchange.close();
        });
        server.start();
        configService = mock(LtsAlertRuntimeConfigService.class);
        use(config(500));
        client = new LtsLogSourceClient(configService, json);
    }

    @AfterEach
    void stopFakeLts() {
        if (server != null) server.stop(0);
    }

    // ---------------------------------------------------------------- 采集

    @Test
    void allServiceModeReadsAStreamInOnePageAndReconcilesTheCountWithTheServer() {
        lts.rows(row("a", "ERROR", "first", L1), row("b", "ERROR", "second", L2), row("a", "ERROR", "third", L3));

        var page = client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, null);

        assertTrue(page.complete()); assertNull(page.next()); assertFalse(page.contentTruncated());
        assertEquals(List.of("third", "second", "first"), page.events().stream().map(ElkSystemAlertLog::message).toList());
        assertEquals("a", page.events().get(2).serviceName());
        assertEquals(AT_L1, page.events().get(2).occurredAt());
        // 全部服务模式没有服务清单：服务活动直接从读到的行里攒出来（a 两条、b 一条），不逐个服务去问。
        LogQueryReceipt receipt = page.execution();
        assertNull(receipt.activityIssue());
        assertEquals(client.targetBinding(ltsConfig()), receipt.targetBindingHash());
        assertTrue(receipt.targetBindingHash().matches("[a-f0-9]{64}"));
        assertTrue(receipt.snapshotHash().matches("[a-f0-9]{64}"));
        assertEquals(List.of("a", "b"), receipt.activities().stream().map(item -> item.serviceName()).toList());
        assertEquals(2, receipt.activities().get(0).count());
        assertEquals(AT_L3, receipt.activities().get(0).latestAt());
        assertEquals(LtsLogContentParser.sourceEventId("stream-1", L3), receipt.activities().get(0).latestEventId());
        assertEquals(1, receipt.activities().get(1).count());
        assertEquals(AT_L2, receipt.activities().get(1).latestAt());

        // 两个请求：读一页，再问一遍这个区间一共多少条（条数核对）。
        assertEquals(2, bodies.size());
        assertEquals(List.of(QUERY_PATH, QUERY_PATH), paths);
        JsonNode read = bodies.getFirst();
        assertEquals("1798191000000", read.path("start_time").asText());
        assertEquals("1798191600000", read.path("end_time").asText());
        assertEquals("ERROR", read.at("/labels/level").asText());
        assertFalse(read.path("labels").has("appName"));
        assertTrue(read.path("is_desc").asBoolean());
        assertEquals("init", read.path("search_type").asText());
        assertFalse(read.has("line_num"));
        assertEquals(500, read.path("limit").asInt());
        assertFalse(read.path("is_count").asBoolean());
        assertFalse(read.path("highlight").asBoolean());
        JsonNode counted = bodies.get(1);
        assertTrue(counted.path("is_count").asBoolean());
        assertEquals(1, counted.path("limit").asInt());
        assertEquals("ERROR", counted.at("/labels/level").asText());
        assertEquals("1798191000000", counted.path("start_time").asText());
        assertEquals("1798191600000", counted.path("end_time").asText());
    }

    @Test
    void everyRequestCarriesTheAkSkSignatureHeaders() {
        lts.rows(row("a", "ERROR", "only", L1));

        client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, null);

        assertEquals(2, authorizations.size());
        for (String authorization : authorizations) {
            assertTrue(authorization.startsWith("SDK-HMAC-SHA256 Access=ak-test, SignedHeaders=content-type;host;x-sdk-date, Signature="),
                    authorization);
            assertTrue(authorization.matches(".*Signature=[0-9a-f]{64}$"), authorization);
            assertFalse(authorization.contains("sk-test"));
        }
        for (String date : dates) assertTrue(date.matches("\\d{8}T\\d{6}Z"), date);
    }

    @Test
    void pagingContinuesFromTheLastSerialNumberAndSurvivesAClientRestart() throws Exception {
        LtsAlertRuntimeConfig paged = config(2);
        use(paged);
        lts.rows(row("a", "ERROR", "first", L1), row("b", "ERROR", "second", L2), row("a", "ERROR", "third", L3));

        var first = client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, null);

        assertFalse(first.complete());
        assertEquals(List.of("third", "second"), first.events().stream().map(ElkSystemAlertLog::message).toList());
        assertNotNull(first.next());
        assertEquals(client.targetBinding(paged), first.next().targetHash());
        JsonNode cursor = json.readTree(first.next().cursorJson());
        assertEquals(1, cursor.path("version").asInt());
        assertEquals(L2, cursor.at("/sequences/0/lineNum").asText());
        assertEquals(2, cursor.at("/sequences/0/read").asLong());
        assertFalse(cursor.at("/sequences/0/done").asBoolean());
        assertEquals(1, cursor.at("/sequences/0/services/a/count").asLong());
        assertEquals(1798191599123L, cursor.at("/sequences/0/services/a/latestEpochMilli").asLong());

        // 换一个客户端实例接着读：带着游标往回翻，不再重读前面那页。
        var second = new LtsLogSourceClient(configService, json).readErrorPage(STREAM, List.of(), "TEST", FROM, TO, first.next());

        assertTrue(second.complete()); assertNull(second.next());
        assertEquals(List.of("first"), second.events().stream().map(ElkSystemAlertLog::message).toList());
        JsonNode continued = bodies.get(1);
        assertEquals("backwards", continued.path("search_type").asText());
        assertEquals(L2, continued.path("line_num").asText());
        assertEquals(2, continued.path("limit").asInt());
        // 服务活动跨页累计：a 两条（两页各一条）。读到的条数与 LTS 报的总数对得上。
        assertNull(second.execution().activityIssue());
        assertEquals(2, second.execution().activities().get(0).count());
        assertEquals(AT_L3, second.execution().activities().get(0).latestAt());
        assertEquals(1, second.execution().activities().get(1).count());
    }

    @Test
    void selectedServiceModeReadsEachServiceAsItsOwnSequenceThenQueriesActivityPerService() {
        lts.rows(row("a", "ERROR", "a-1", L1), row("b", "ERROR", "b-1", L2), row("a", "ERROR", "a-2", L3));

        var first = client.readErrorPage(STREAM, List.of("a", "b"), "TEST", FROM, TO, null);

        assertFalse(first.complete());
        assertEquals(List.of("a-2", "a-1"), first.events().stream().map(ElkSystemAlertLog::message).toList());
        assertEquals("a", first.events().getFirst().serviceName());

        var last = client.readErrorPage(STREAM, List.of("a", "b"), "TEST", FROM, TO, first.next());

        assertTrue(last.complete());
        assertEquals(List.of("b-1"), last.events().stream().map(ElkSystemAlertLog::message).toList());
        assertNull(last.execution().activityIssue());
        assertEquals(List.of("a", "b"), last.execution().activities().stream().map(item -> item.serviceName()).toList());
        assertEquals(2, last.execution().activities().get(0).count());
        assertEquals(1, last.execution().activities().get(1).count());
        // 每个服务：读一页 + 条数核对 + 服务活动，各一次；全部服务模式那种不带服务名的请求一次没有。
        assertEquals(1, requests("a", "ERROR", false).size());
        assertEquals(1, requests("b", "ERROR", false).size());
        assertEquals(1, requests("a", "ERROR", true).size());
        assertEquals(1, requests("b", "ERROR", true).size());
        assertEquals(0, requests(null, "ERROR", false).size());
        // 服务活动的口径同 ES：不带级别，数的是全部级别的条数。
        List<String> activity = bodies.stream()
                .filter(body -> body.path("is_count").asBoolean() && body.path("labels").has("appName") && !body.path("labels").has("level"))
                .map(body -> body.at("/labels/appName").asText()).sorted().toList();
        assertEquals(List.of("a", "b"), activity);
        assertEquals(6, bodies.size());
    }

    @Test
    void countMismatchFilterMismatchAndStalledPagingAreRecordedAsEvidenceGaps() {
        lts.rows(row("a", "ERROR", "one", L1));
        lts.reportedCount = 5L;
        var mismatch = client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, null);
        assertTrue(mismatch.complete());
        assertEquals("COUNT_MISMATCH group-1/stream-1 应读5 实读1", mismatch.execution().activityIssue());

        // 假 LTS 不理会 labels：按 ERROR 查回来一条 WARN。这条不能交给存储层，丢掉并记成证据缺项。
        reset();
        lts.ignoreLabels = true;
        lts.rows(row("a", "WARN", "wrong level", L1));
        var filtered = client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, null);
        assertTrue(filtered.complete());
        assertEquals(List.of(), filtered.events());
        assertEquals("FILTER_MISMATCH", filtered.execution().activityIssue());

        // 游标那一条又被返回、后面没有更早的：翻不动了，停下并记下；读到的条数自然对不上总数。
        reset();
        use(config(1));
        lts.repeatCursorRow = true;
        lts.rows(row("a", "ERROR", "one", L1), row("a", "ERROR", "two", L2));
        var firstPage = client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, null);
        assertFalse(firstPage.complete());
        var stalled = client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, firstPage.next());
        assertTrue(stalled.complete());
        assertEquals("PAGING_STALLED;COUNT_MISMATCH group-1/stream-1 应读2 实读1", stalled.execution().activityIssue());
    }

    @Test
    void changedBindingOrChangedSequencesRequiresARestartOfTheWindow() throws Exception {
        use(config(1));
        lts.rows(row("a", "ERROR", "one", L1), row("a", "ERROR", "two", L2));
        var stale = new SystemAlertLogSource.Position("{\"version\":1,\"sequences\":[]}", "0".repeat(64));
        assertEquals("LTS目标已变化，重新扫描原区间", assertThrows(SystemAlertLogSource.RestartRequired.class,
                () -> client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, stale)).getMessage());

        var first = client.readErrorPage(STREAM, List.of("a"), "TEST", FROM, TO, null);
        assertNotNull(first.next());
        assertEquals("LTS读取序列已变化，重新扫描原区间", assertThrows(SystemAlertLogSource.RestartRequired.class,
                () -> client.readErrorPage(STREAM, List.of("a", "b"), "TEST", FROM, TO, first.next())).getMessage());
        assertEquals("LTS续读位置无法解析", assertThrows(IllegalStateException.class,
                () -> client.readErrorPage(STREAM, List.of("a"), "TEST", FROM, TO,
                        new SystemAlertLogSource.Position("not json", first.next().targetHash()))).getMessage());
        var done = (ObjectNode) json.readTree(first.next().cursorJson());
        ((ObjectNode) done.at("/sequences/0")).put("done", true);
        assertEquals("LTS续读位置已读完", assertThrows(IllegalStateException.class,
                () -> client.readErrorPage(STREAM, List.of("a"), "TEST", FROM, TO,
                        new SystemAlertLogSource.Position(done.toString(), first.next().targetHash()))).getMessage());
        // 只有第一次真正读了日志，后面几次都没发请求。
        assertEquals(1, bodies.size());
    }

    @Test
    void rowsOutsideTheWindowDuplicatesAndMalformedRowsAreRejected() {
        lts.rows(row("a", "ERROR", "late", OUTSIDE));
        assertEquals("LTS返回日志超出采集区间", assertThrows(IllegalStateException.class,
                () -> client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, null)).getMessage());

        reset();
        lts.rows(row("a", "ERROR", "same", L1), row("a", "ERROR", "same", L1));
        assertEquals("LTS分页返回重复日志", assertThrows(IllegalStateException.class,
                () -> client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, null)).getMessage());

        reset();
        ObjectNode malformed = json.createObjectNode().put("content", "plain");
        malformed.putObject("labels").put("appName", "a").put("level", "ERROR");
        lts.rows(malformed.toString());
        assertEquals("LTS日志缺少序列号", assertThrows(IllegalStateException.class,
                () -> client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, null)).getMessage());
        assertEquals("采集区间无效", assertThrows(IllegalArgumentException.class,
                () -> client.readErrorPage(STREAM, List.of(), "TEST", TO, FROM, null)).getMessage());
    }

    // ---------------------------------------------------------------- 检索

    @Test
    void searchMergesEveryServiceLevelCellNewestFirstAndTruncates() {
        lts.rows(row("a", "ERROR", "a-e", L3), row("a", "WARN", "a-w", L4), row("b", "ERROR", "b-e", L2), row("b", "WARN", "b-w", L5));

        var result = client.searchLogs(STREAM, List.of("a", "b"), "TEST", List.of("ERROR", "WARN"), FROM, TO, null, null, null, 2);

        assertTrue(result.truncated());
        assertEquals(List.of("a-e", "a-w"), result.items().stream().map(ElkSystemAlertLog::message).toList());
        assertEquals(List.of("ERROR", "WARN"), result.items().stream().map(ElkSystemAlertLog::level).toList());
        // 四格（2 个服务 × 2 个级别）各取一次，多取一条用来判断是否截断；外加每个服务一次活动查询。
        assertEquals(4, countRequests(false));
        assertEquals(2, countRequests(true));
        assertEquals(3, requests("a", "ERROR", false).getFirst().path("limit").asInt());
        assertNull(result.receipt().activityIssue());
        assertEquals(List.of("a", "b"), result.receipt().activities().stream().map(item -> item.serviceName()).toList());
        assertEquals(2, result.receipt().activities().get(0).count());
        assertEquals(AT_L3, result.receipt().activities().get(0).latestAt());
        assertEquals(client.targetBinding(ltsConfig()), result.receipt().targetBindingHash());

        var all = client.searchLogs(STREAM, List.of("a", "b"), "TEST", List.of("ERROR", "WARN"), FROM, TO, null, null, null, 10);

        assertFalse(all.truncated());
        assertEquals(List.of("a-e", "a-w", "b-e", "b-w"), all.items().stream().map(ElkSystemAlertLog::message).toList());
    }

    @Test
    void filtersNeedTheMatchingFieldInConfiguration() {
        lts.rows(row("a", "ERROR", "one", L1));
        // 默认配置带 Trace ID 字段（TID）：按 Trace ID 检索直接生效，短语走 keywords。
        client.searchLogs(STREAM, List.of("a"), "TEST", List.of("ERROR"), FROM, TO, "支付", "trace-1", null, 10);
        JsonNode body = requests("a", "ERROR", false).getFirst();
        assertEquals("trace-1", body.at("/labels/TID").asText());
        assertEquals("支付", body.path("keywords").asText());
        assertFalse(body.path("labels").has("request_id"));
        assertEquals(2, bodies.size());

        // 请求 ID、异常类型的字段默认不配：带这类条件检索时明确拒绝，而不是悄悄忽略条件。
        assertEquals("当前LTS配置未提供请求ID字段", assertThrows(IllegalArgumentException.class,
                () -> client.searchLogs(STREAM, List.of("a"), "TEST", List.of("ERROR"), FROM, TO, null, null, "req-1", 10)).getMessage());
        assertEquals("当前LTS配置未提供异常类型字段", assertThrows(IllegalArgumentException.class,
                () -> client.countLogs(STREAM, List.of("a"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, "NPE")).getMessage());
        assertEquals("当前LTS配置未提供异常类型字段", assertThrows(IllegalArgumentException.class,
                () -> client.fetchLogSamples(STREAM, List.of("a"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, "NPE", 5)).getMessage());
        assertEquals(2, bodies.size());

        use(new LtsAlertRuntimeConfig(true, "cn-north-4", endpoint(), "project-1", "ak-test", "sk-test", 5, 30, 500, 2000, 10, true, 4,
                "JSON", "appName", "level", "ERROR", "logger_name", "message", "error_type", "stack_trace", "TID", "request_id"));
        client.fetchLogSamples(STREAM, List.of("a"), "TEST", List.of("ERROR"), FROM, TO, null, "trace-1", "req-1", "NPE", 5);
        JsonNode sampled = bodies.stream().filter(sent -> sent.at("/labels/error_type").asText(null) != null).findFirst().orElseThrow();
        assertEquals("NPE", sampled.at("/labels/error_type").asText());
        assertEquals("req-1", sampled.at("/labels/request_id").asText());
        assertEquals("trace-1", sampled.at("/labels/TID").asText());
    }

    @Test
    void countsAreSummedPerServiceAndLevelOrDeclinedWhenTheyWouldNotBeExact() {
        lts.rows(row("a", "ERROR", "a-1", L1), row("a", "ERROR", "a-2", L3), row("b", "ERROR", "b-1", L2));

        LogSearchPort.CountSummary summary = client.countLogs(STREAM, List.of("a", "b"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, null);

        assertEquals(3L, summary.totalHits());
        assertFalse(summary.servicesTruncated());
        assertEquals(List.of("a", "b"), summary.byServiceLevel().stream().map(LogSearchPort.ServiceLevelCount::service).toList());
        assertEquals(2L, summary.byServiceLevel().get(0).count());
        assertEquals(1L, summary.byServiceLevel().get(1).count());
        assertEquals(2, bodies.size());
        assertTrue(bodies.stream().allMatch(body -> body.path("is_count").asBoolean()));

        // 全部服务模式分不出每个服务多少条，不给精确总数；格数超过预算（64）也不给，都按样本计数。
        var allMode = assertThrows(LogSearchPort.CountUnavailableException.class,
                () -> client.countLogs(STREAM, List.of(), "TEST", List.of("ERROR"), FROM, TO, null, null, null, null));
        assertEquals("LTS 范围的服务或级别较多，未做精确计数", allMode.getMessage());
        List<String> eleven = List.of("s1", "s2", "s3", "s4", "s5", "s6", "s7", "s8", "s9", "s10", "s11");
        assertThrows(LogSearchPort.CountUnavailableException.class,
                () -> client.countLogs(STREAM + ",group-1/stream-2", eleven, "TEST", List.of("ERROR", "WARN", "INFO"), FROM, TO, null, null, null, null));
    }

    @Test
    void samplesAreMergedAcrossCellsCappedAndMarkedWhenACellWasFull() {
        lts.rows(row("a", "ERROR", "a-e", L3), row("a", "ERROR", "a-e2", L4), row("b", "ERROR", "b-e", L2));

        LogSearchPort.Samples two = client.fetchLogSamples(STREAM, List.of("a", "b"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, null, 2);
        assertEquals(List.of("a-e", "a-e2"), two.items().stream().map(ElkSystemAlertLog::message).toList());
        assertTrue(two.truncated());

        LogSearchPort.Samples ten = client.fetchLogSamples(STREAM, List.of("a", "b"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, null, 10);
        assertEquals(List.of("a-e", "a-e2", "b-e"), ten.items().stream().map(ElkSystemAlertLog::message).toList());
        assertFalse(ten.truncated());
    }

    @Test
    void tooManyCellsAreRefusedBeforeAnyRequestAndRowsLeakingAcrossCellsAreAnError() {
        List<String> many = java.util.stream.IntStream.rangeClosed(1, 101).mapToObj(index -> "s" + index).toList();
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> client.searchLogs(STREAM, many, "TEST", List.of("ERROR", "WARN"), FROM, TO, null, null, null, 10));
        assertEquals("LTS日志范围的服务或级别较多，本次需要202个请求，超过上限200；请缩小服务或级别的范围", error.getMessage());
        assertEquals("日志级别不能为空", assertThrows(IllegalArgumentException.class,
                () -> client.searchLogs(STREAM, List.of("a"), "TEST", List.of(), FROM, TO, null, null, null, 10)).getMessage());
        assertTrue(bodies.isEmpty());

        // labels 过滤没生效时别的服务、别的级别的行会混进来：丢掉并记成问题标记，不返回残缺或重复的结果。
        reset();
        lts.ignoreLabels = true;
        lts.rows(row("a", "ERROR", "same", L1));
        var leaked = client.searchLogs(STREAM, List.of("a", "b"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, 10);
        assertEquals("FILTER_MISMATCH", leaked.receipt().activityIssue());
        assertEquals(List.of("same"), leaked.items().stream().map(ElkSystemAlertLog::message).toList());

        // 同一个序列号以两个服务身份各出现一次（过滤条件没生效的另一种样子）：直接报错。
        reset();
        lts.rows(row("a", "ERROR", "same", L1), row("b", "ERROR", "same", L1));
        assertEquals("LTS返回重复日志，过滤条件可能没有生效", assertThrows(IllegalStateException.class,
                () -> client.searchLogs(STREAM, List.of("a", "b"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, 10)).getMessage());
    }

    // ---------------------------------------------------------------- 运行参数与失败

    @Test
    void runtimeComesFromConfigurationAndTheSourceIsRefusedWhenNotUsable() {
        var scope = new SystemAlertScopeEntity();
        assertEquals("LTS", client.sourceType());
        assertEquals(new SystemAlertLogSource.Runtime(true, 10, 30, client.targetBinding(ltsConfig())), client.runtime(scope));

        use(config(500, false, "ak-test", "sk-test", true));
        assertEquals(false, client.runtime(scope).enabled());
        assertEquals("LTS日志来源未启用", assertThrows(IllegalStateException.class,
                () -> client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, null)).getMessage());

        use(config(500, true, " ", "sk-test", true));
        assertEquals("LTS认证配置不完整", assertThrows(IllegalStateException.class, () -> client.runtime(scope)).getMessage());
        use(config(500, true, "ak-test", null, true));
        assertEquals("LTS认证配置不完整", assertThrows(IllegalStateException.class,
                () -> client.searchLogs(STREAM, List.of("a"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, 10)).getMessage());

        assertEquals("LTS来源只支持分页读取", assertThrows(IllegalStateException.class,
                () -> client.readErrors(STREAM, List.of(), "TEST", FROM, event -> { })).getMessage());
        assertTrue(bodies.isEmpty());
    }

    @Test
    void badTargetsAreRejectedBeforeAnyRequest() {
        assertEquals("LTS来源没有配置日志流", assertThrows(IllegalStateException.class,
                () -> client.readErrorPage(" ", List.of(), "TEST", FROM, TO, null)).getMessage());
        assertEquals("LTS日志流目标非法", assertThrows(IllegalStateException.class,
                () -> client.readErrorPage("group-1/stream 1", List.of(), "TEST", FROM, TO, null)).getMessage());
        assertEquals("LTS日志流目标非法", assertThrows(IllegalStateException.class,
                () -> client.searchLogs("group-1", List.of(), "TEST", List.of("ERROR"), FROM, TO, null, null, null, 10)).getMessage());
        assertEquals(List.of("group-1/stream-1", "group-1/stream-2"),
                LtsLogSourceClient.parseTargets("group-1/stream-1, group-1/stream-2").stream().map(LtsLogSourceClient.Target::id).toList());
        assertTrue(bodies.isEmpty());
    }

    @Test
    void httpFailuresAreReportedByCodeWithoutLeakingTheBodyOrTheKey() {
        lts.status = 401;
        assertEquals("LTS认证或授权失败", assertThrows(IllegalStateException.class,
                () -> client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, null)).getMessage());

        reset();
        lts.status = 400;
        lts.fixedBody = "{\"error_code\":\"LTS.0009\",\"error_msg\":\"The request body is invalid.\"}";
        assertEquals("LTS请求失败，HTTP 400：LTS.0009 The request body is invalid.", assertThrows(IllegalStateException.class,
                () -> client.searchLogs(STREAM, List.of("a"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, 10)).getMessage());

        reset();
        // 服务端把密钥回显在报错里、还带一长串废话：密钥先抹掉，说明截到 300 字，正文不整体外带。
        lts.status = 500;
        lts.fixedBody = "{\"code\":\"LTS.0202\",\"message\":\"rejected sk-test and ak-test " + "x".repeat(400) + "\"}";
        String message = assertThrows(IllegalStateException.class,
                () -> client.searchLogs(STREAM, List.of("a"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, 10)).getMessage();
        assertTrue(message.startsWith("LTS请求失败，HTTP 500：LTS.0202 rejected *** and *** "), message);
        String detail = message.substring("LTS请求失败，HTTP 500：".length());
        assertEquals(301, detail.length());
        assertTrue(detail.endsWith("…"));
        assertFalse(message.contains("sk-test")); assertFalse(message.contains("ak-test"));

        reset();
        lts.fixedBody = "not json";
        assertEquals("LTS响应不是有效JSON", assertThrows(IllegalStateException.class,
                () -> client.searchLogs(STREAM, List.of("a"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, 10)).getMessage());

        reset();
        lts.rows(row("a", "ERROR", "one", L1));
        lts.omitCount = true;
        assertEquals("LTS日志条数统计失败：LTS计数缺失或非法", assertThrows(LogSearchPort.CountUnavailableException.class,
                () -> client.countLogs(STREAM, List.of("a"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, null)).getMessage());
    }

    @Test
    void aFailedCountOrActivityQueryBecomesAnExplicitProblemNotAPartialResult() {
        lts.rows(row("a", "ERROR", "one", L1));
        lts.failCountQueries = true;
        var page = client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, null);
        // 条数核对本身失败了：窗口照常读完，证据缺项写明「核对没做成」，不是「核对通过」。
        assertTrue(page.complete());
        assertEquals("COUNT_CHECK_FAILED", page.execution().activityIssue());
        assertEquals(List.of("one"), page.events().stream().map(ElkSystemAlertLog::message).toList());

        var failed = assertThrows(LogSearchPort.CountUnavailableException.class,
                () -> client.countLogs(STREAM, List.of("a"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, null));
        assertEquals("LTS日志条数统计失败：LTS请求失败，HTTP 500：LTS.0202 internal error", failed.getMessage());

        var searched = client.searchLogs(STREAM, List.of("a"), "TEST", List.of("ERROR"), FROM, TO, null, null, null, 10);
        assertEquals(List.of("one"), searched.items().stream().map(ElkSystemAlertLog::message).toList());
        assertEquals("SERVICE_ACTIVITY_QUERY_FAILED", searched.receipt().activityIssue());

        // 配置里关掉条数核对：窗口读完不再发计数请求，回执里也没有核对相关的标记。
        reset();
        lts.rows(row("a", "ERROR", "one", L1));
        use(config(500, true, "ak-test", "sk-test", false));
        var unchecked = client.readErrorPage(STREAM, List.of(), "TEST", FROM, TO, null);
        assertTrue(unchecked.complete());
        assertNull(unchecked.execution().activityIssue());
        assertEquals(1, bodies.size());
        assertFalse(bodies.getFirst().path("is_count").asBoolean());
    }

    // ---------------------------------------------------------------- 夹具

    private String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private LtsAlertRuntimeConfig ltsConfig() {
        return config(500);
    }

    private LtsAlertRuntimeConfig config(int pageSize) {
        return config(pageSize, true, "ak-test", "sk-test", true);
    }

    /** 仅用于测试的密钥值，不是任何真实账号的。 */
    private LtsAlertRuntimeConfig config(int pageSize, boolean enabled, String ak, String sk, boolean reconcile) {
        return new LtsAlertRuntimeConfig(enabled, "cn-north-4", endpoint(), "project-1", ak, sk, 5, 30, pageSize, 2000, 10,
                reconcile, 4, "JSON", "appName", "level", "ERROR", "logger_name", "message", null, "stack_trace", "TID", null);
    }

    private void use(LtsAlertRuntimeConfig value) {
        when(configService.current()).thenReturn(value);
    }

    private String row(String service, String level, String message, String lineNum) {
        String content = json.createObjectNode().put("appName", service).put("level", level).put("message", message).toString();
        ObjectNode row = json.createObjectNode().put("line_num", lineNum).put("content", content);
        row.putObject("labels").put("appName", service).put("level", level);
        return row.toString();
    }

    private void reset() {
        bodies.clear(); paths.clear(); authorizations.clear(); dates.clear();
        lts.restore();
        use(config(500));
    }

    private List<JsonNode> requests(String service, String level, boolean count) {
        return bodies.stream().filter(body -> Objects.equals(body.at("/labels/appName").asText(null), service)
                && Objects.equals(body.at("/labels/level").asText(null), level)
                && body.path("is_count").asBoolean() == count).toList();
    }

    private int countRequests(boolean count) {
        return (int) bodies.stream().filter(body -> body.path("is_count").asBoolean() == count).count();
    }

    private record Reply(int status, String body) {
    }

    /** 本机的假 LTS：按 labels、游标（往回翻、不含游标那条）、条数过滤，带 is_count 时给条数。 */
    private final class FakeLts {
        private final List<JsonNode> rows = new ArrayList<>();
        int status = 200;
        String fixedBody;
        boolean ignoreLabels;
        boolean repeatCursorRow;
        boolean omitCount;
        boolean failCountQueries;
        Long reportedCount;

        void rows(String... entries) {
            for (String entry : entries) {
                try {
                    rows.add(json.readTree(entry));
                } catch (IOException ex) {
                    throw new IllegalStateException(ex);
                }
            }
        }

        void restore() {
            rows.clear();
            status = 200; fixedBody = null; ignoreLabels = false; repeatCursorRow = false;
            omitCount = false; failCountQueries = false; reportedCount = null;
        }

        Reply handle(JsonNode body) throws IOException {
            if (fixedBody != null) return new Reply(status, fixedBody);
            if (status != 200) return new Reply(status, "{\"error_code\":\"LTS.0202\",\"error_msg\":\"unavailable\"}");
            boolean count = body.path("is_count").asBoolean();
            if (count && failCountQueries) return new Reply(500, "{\"error_code\":\"LTS.0202\",\"error_msg\":\"internal error\"}");
            List<JsonNode> matched = new ArrayList<>();
            String cursor = body.path("line_num").asText(null);
            for (JsonNode row : rows) {
                if (!ignoreLabels && !labelsMatch(row.path("labels"), body.path("labels"))) continue;
                if (cursor != null && row.path("line_num").asText().compareTo(cursor) >= 0) continue;
                matched.add(row);
            }
            if (cursor != null && repeatCursorRow) {
                for (JsonNode row : rows) {
                    if (row.path("line_num").asText().equals(cursor)) { matched.addFirst(row); break; }
                }
            }
            // 真接口按 is_desc 倒序返回：最新的（序列号最大的）在前。
            matched.sort(java.util.Comparator.comparing((JsonNode row) -> row.path("line_num").asText()).reversed());
            ObjectNode out = json.createObjectNode();
            if (!(count && omitCount)) out.put("count", reportedCount == null ? matched.size() : reportedCount);
            ArrayNode logs = out.putArray("logs");
            matched.stream().limit(body.path("limit").asInt()).forEach(logs::add);
            return new Reply(200, out.toString());
        }

        private boolean labelsMatch(JsonNode rowLabels, JsonNode wanted) {
            for (Iterator<Map.Entry<String, JsonNode>> it = wanted.fields(); it.hasNext(); ) {
                Map.Entry<String, JsonNode> entry = it.next();
                if (!entry.getValue().asText().equalsIgnoreCase(rowLabels.path(entry.getKey()).asText())) return false;
            }
            return true;
        }
    }
}
