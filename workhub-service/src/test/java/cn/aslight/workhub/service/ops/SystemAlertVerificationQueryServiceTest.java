package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.*;
import cn.aslight.workhub.dao.ops.SystemAlertReceiptPartitions.Partition;
import cn.aslight.workhub.dao.ops.SystemAlertReceiptPartitions.Session;
import cn.aslight.workhub.dao.ops.signal.SignalRowMapper;
import cn.aslight.workhub.dao.notification.NotificationMapper;
import cn.aslight.workhub.model.ops.*;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.observability.ElkAlertProperties;
import cn.aslight.workhub.service.agent.*;
import cn.aslight.workhub.service.notification.*;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.mybatis.spring.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import tools.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.sql.Connection;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 实际采集事务/Mapper/看板查询/脱敏/复查解释器贯通；外部来源仅为本地夹具。 */
class SystemAlertVerificationQueryServiceTest {
    private final ObjectMapper json=new ObjectMapper(); private final MutableClock clock=new MutableClock();
    private SqlSessionTemplate sql;
    private Connection connection; private JdbcTemplate jdbc; private SystemAlertCollectionMapper collections;
    private SystemAlertScopeIngestionMapper ingestion; private SystemAlertScopeMapper scopes;
    private SystemAlertCollectionStore store; private SystemAlertVerificationQueryService query;
    private ElkAlertRuntimeConfigService configs; private ElkAlertProperties properties;
    private LogSourceRouter router; private SystemAlertLogSource lts; private SystemAlertService alerts; private TransactionInterceptor tx;
    @BeforeEach void setup() throws Exception {
        var db=new JdbcDataSource();db.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL");connection=db.getConnection();jdbc=new JdbcTemplate(db);
        Path schema=Path.of("../workhub-bootstrap/src/main/resources/db/schema/mysql");
        String base=Files.readString(schema.resolve("V1__init.sql"));
        for(String table:List.of("ops_system_alert_event","ops_system_alert_subsystem","sys_notification")) create(base,table);
        jdbc.execute("ALTER TABLE ops_system_alert_event ADD event_category VARCHAR(32) DEFAULT 'SYSTEM_ERROR'");
        String scopeSql=Files.readString(schema.resolve("V20260821_113000__add_system_alert_business_line_scope.sql"));
        for(String table:List.of("ops_system_alert_scope","ops_system_alert_scope_service","ops_system_alert_scope_index","ops_system_alert_scope_sync_state"))create(scopeSql,table);
        String rules=Files.readString(schema.resolve("V20260805_180000__add_system_alert_filter_rules.sql"));
        create(rules,"ops_system_alert_rule");create(rules,"ops_system_alert_rule_keyword");
        jdbc.execute(Files.readString(schema.resolve("V20261104_155928__add_system_alert_collection_progress.sql")));
        jdbc.execute(Files.readString(schema.resolve("V20261112_140809__add_system_alert_collection_failure_escalation.sql")));
        jdbc.execute(Files.readString(schema.resolve("V20261211_001500__system_alert_collection_resume_point.sql")));
        // REQ-ac608c0d：来源列与日志流表用真实迁移脚本建；信号来源表不在这份夹具里，跳过那条 UPDATE。
        for(String statement:Files.readString(schema.resolve("V20261225_000500__system_alert_log_source.sql")).split(";"))
            if(!statement.isBlank()&&!statement.contains("UPDATE ops_signal_source")) jdbc.execute(statement);
        jdbc.update("INSERT INTO ops_system_alert_scope(id,business_line_code,environment_code,watch_mode,enabled) VALUES(1,'BL000012','TEST','ALL',1)");
        jdbc.update("INSERT INTO ops_system_alert_scope_index(scope_id,index_pattern) VALUES(1,'workhub-*')");
        var cfg=new Configuration();cfg.setMapUnderscoreToCamelCase(true);
        for(var type:List.of(SystemAlertReceiptCleanupMapper.class,SignalRowMapper.class,SystemAlertCollectionMapper.class,SystemAlertScopeIngestionMapper.class,SystemAlertScopeMapper.class,SystemAlertMapper.class,NotificationMapper.class))cfg.addMapper(type);
        var factory=new SqlSessionFactoryBean();factory.setDataSource(db);factory.setConfiguration(cfg);sql=new SqlSessionTemplate(factory.getObject());
        collections=sql.getMapper(SystemAlertCollectionMapper.class);ingestion=sql.getMapper(SystemAlertScopeIngestionMapper.class);scopes=sql.getMapper(SystemAlertScopeMapper.class);
        var tx=new TransactionInterceptor();tx.setTransactionManager(new DataSourceTransactionManager(db));tx.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        store=proxy(new SystemAlertCollectionStore(collections,ingestion,json,clock,ZoneOffset.UTC),tx);
        properties=new ElkAlertProperties();properties.setEnabled(true);properties.setBaseUrl("http://127.0.0.1:1");configs=new ElkAlertRuntimeConfigService(properties);
        lts=mock(SystemAlertLogSource.class);when(lts.sourceType()).thenReturn("LTS");
        router=new LogSourceRouter(List.of(new ElasticsearchSystemAlertClient(configs),lts));
        alerts=new SystemAlertService(sql.getMapper(SystemAlertMapper.class),mock(SystemAuditService.class));this.tx=tx;
        query=proxy(new SystemAlertVerificationQueryService(alerts,scopes,ingestion,collections,router,json,clock,ZoneOffset.UTC),tx);
    }
    @SuppressWarnings("unchecked") private <T> T proxy(T value,TransactionInterceptor tx) {var proxy=new ProxyFactory(value);proxy.setProxyTargetClass(true);proxy.addAdvice(tx);return (T)proxy.getProxy();}
    @AfterEach void close() throws Exception {connection.close();}

    @Test void persistedEmptyErrorWindowWithRealServiceActivitySuppliesUsableAgentEvidence() {
        commit(List.of(),true,activities("a")); var result=read("a");assertTrue(result.executionEvidence().complete(),result.executionEvidence().problems().toString());
        assertEquals(0,result.totalCount());assertEquals(1,result.executionEvidence().pageCount());
        assertTrue(inspect(result).problems().isEmpty(),inspect(result).problems().toString());
        assertEquals(clock.instant().minusSeconds(1),inspect(result).dataAt());
    }
    @Test void actualErrorRowsRemainVisibleForAgentJudgmentAndDeletedRowsNeverProveRecovery() {
        commit(List.of(event("one","a")),true,activities("a"));var result=read("a");
        assertTrue(result.executionEvidence().complete(),result.executionEvidence().problems().toString());assertEquals(1,result.totalCount());assertTrue(inspect(result).problems().isEmpty());
        jdbc.update("DELETE FROM ops_system_alert_event");var deleted=read("a");assertEquals(0,deleted.totalCount());assertProblem(deleted,"QUERY_CONTENT_DIFFERS_FROM_COLLECTION");
    }
    @Test void modifiedPayloadOrAdditionalUncollectedRowsAreNotConsistentEvidence() {
        commit(List.of(event("one","a")),true,activities("a"));jdbc.update("UPDATE ops_system_alert_event SET message='changed'");assertProblem(read("a"),"QUERY_CONTENT_DIFFERS_FROM_COLLECTION");
        jdbc.update("UPDATE ops_system_alert_event SET message='fixture'");
        ingestion.insertLogEvent(scope(),"a",event("extra","a"),now().minusSeconds(1),"SYSTEM_ERROR","ELK");assertProblem(read("a"),"QUERY_CONTENT_DIFFERS_FROM_COLLECTION");
    }
    @Test void changedDuplicateSourceContentIsRetainedButCannotCertify() {
        commit(List.of(event("one","a")),true,activities("a"));clock.advance(1);
        var changed=new ElkSystemAlertLog("one","a","ERROR","title","mutated",null,null,null,null,clock.instant().minusSeconds(2));
        commit(List.of(changed),true,activities("a"));assertEquals("PARTIAL",ingestion.findSyncState(1L).lastStatus());assertProblem(read("a"),"COLLECTION_CONTENT_UNPROVEN");
    }
    @Test void ignoredErrorsAreIncludedAndSanitizedInsteadOfDisappearing() {
        jdbc.update("INSERT INTO ops_system_alert_rule(id,rule_name,action,match_scope,match_mode) VALUES(1,'fixture','IGNORE','MESSAGE','ANY')");
        jdbc.update("INSERT INTO ops_system_alert_rule_keyword(rule_id,keyword) VALUES(1,'fixture')");
        var log=new ElkSystemAlertLog("one","a","ERROR","title","fixture Authorization: Bearer private-secret",null,null,null,null,clock.instant().minusSeconds(1));
        commit(List.of(log),true,activities("a"));var result=read("a");assertTrue(result.executionEvidence().complete(),result.executionEvidence().problems().toString());
        assertEquals(0,result.totalCount());assertEquals(1,result.executionEvidence().ignoredCount());assertEquals(log,result.executionEvidence().ignoredEvents().getFirst());
        var safe=new AgentToolData(json).sanitize(result);assertFalse(safe.toString().contains("private-secret"));assertTrue(inspect(result).problems().isEmpty());
        jdbc.update("UPDATE ops_system_alert_rule_keyword SET keyword='different'");assertProblem(read("a"),"COLLECTION_PAGE_CHAIN_INVALID");
    }
    @Test void pagesMustBeCompleteAndLinkedEvenWhenFinalPageIsEmpty() {
        commit(List.of(event("one","a")),false,List.of());var middle=read("a");assertProblem(middle,"COLLECTION_COVERAGE_UNPROVEN");
        commit(List.of(),true,activities("a"));assertTrue(read("a").executionEvidence().complete());
        jdbc.update("DELETE FROM ops_system_alert_collection_page WHERE page_number=1");assertProblem(read("a"),"COLLECTION_PAGE_CHAIN_INCOMPLETE");
    }
    @Test void receiptTamperingAndMissingLegacyFieldsAreExplicitlyUnproven() {
        commit(List.of(),true,activities("a"));var page=collections.latestComplete(1L);
        jdbc.update("UPDATE ops_system_alert_collection_page SET receipt_hash='bad'");assertProblem(read("a"),"COLLECTION_PAGE_CHAIN_INVALID");
        var legacy=(tools.jackson.databind.node.ObjectNode)json.readTree(page.receiptJson());legacy.remove("recordTimeZone");String old=json.writeValueAsString(legacy);
        jdbc.update("UPDATE ops_system_alert_collection_page SET receipt_json=?,receipt_hash=?",old,AccountingExecutionEvidenceService.hash(old));assertProblem(read("a"),"COLLECTION_DEFINITION_CHANGED");
    }
    @Test void selectedFullScopeRequiresActivityForEveryServiceButAllModeNeverInventsExpectedServices() {
        commit(List.of(),true,activities("a"));assertProblem(read(null),"SERVICE_ACTIVITY_COVERAGE_UNPROVEN");
        jdbc.update("UPDATE ops_system_alert_scope SET watch_mode='SELECTED'");
        for(String name:List.of("a","b")) jdbc.update("INSERT INTO ops_system_alert_scope_service(scope_id,subsystem_name,service_name) VALUES(1,?,?)",name,name);
        commit(List.of(),true,activities("a"));assertProblem(read(null),"SERVICE_ACTIVITY_COVERAGE_UNPROVEN");clock.advance(1);
        commit(List.of(),true,activities("a","b"));assertTrue(read(null).executionEvidence().complete(),read(null).executionEvidence().problems().toString());
        assertProblem(read("outside"),"SERVICE_ACTIVITY_COVERAGE_UNPROVEN");
    }
    @Test void changedTargetDisabledScopeAndUncoveredEndDoNotReuseOldCollection() {
        commit(List.of(),true,activities("a"));var before=read("a").executionEvidence();
        var later=query.query("BL000012","TEST","a",now().minusMinutes(5),now().plusSeconds(1),1,30);
        assertProblem(later,"COLLECTION_COVERAGE_UNPROVEN");assertEquals(before.availableThrough(),later.executionEvidence().availableThrough());
        properties.setBaseUrl("http://127.0.0.1:2");assertProblem(read("a"),"COLLECTION_EXECUTION_INVALID");
        jdbc.update("UPDATE ops_system_alert_scope SET enabled=0");assertProblem(read("a"),"COLLECTION_SCOPE_UNAVAILABLE");
    }
    @Test void truncatedAndPaginatedResultsCannotSupportPassingSample() {
        commit(List.of(event("one","a"),event("two","a")),true,activities("a"));
        assertProblem(query.query("BL000012","TEST","a",now().minusMinutes(5),now(),1,1),"QUERY_RESULTS_INCOMPLETE");
        assertProblem(query.query("BL000012","TEST","a",now().minusMinutes(5),now(),2,30),"QUERY_RESULTS_INCOMPLETE");
        var claim=store.claim(scope(),rules(),5,30);store.commit(claim,new SystemAlertLogSource.ErrorPage(List.of(),null,true,true,execution(activities("a"))));
        assertProblem(read("a"),"TRUNCATED_EVIDENCE");
    }
    @Test void freshQueryWithSameStoredWindowDoesNotCreateNewSourceEvent() {
        commit(List.of(),true,activities("a"));var first=read("a");var a=inspect(first);clock.advance(5);
        var same=query.query("BL000012","TEST","a",LocalDateTime.ofInstant(first.executionEvidence().from(),ZoneOffset.UTC),LocalDateTime.ofInstant(first.executionEvidence().to(),ZoneOffset.UTC),1,30);
        var b=inspect(same);assertTrue(b.problems().isEmpty());assertEquals(a.eventKey(),b.eventKey());assertEquals(a.dataAt(),b.dataAt());
    }
    @Test void previousCursorAndStoredContentHashAreValidatedSeparately() {
        commit(List.of(event("one","a")),false,List.of());commit(List.of(),true,activities("a"));
        var page=collections.latestComplete(1L);var raw=(tools.jackson.databind.node.ObjectNode)json.readTree(page.receiptJson());raw.put("previousPositionHash","0".repeat(64));
        String altered=json.writeValueAsString(raw);jdbc.update("UPDATE ops_system_alert_collection_page SET receipt_json=?,receipt_hash=? WHERE id=?",altered,AccountingExecutionEvidenceService.hash(altered),page.id());
        assertProblem(read("a"),"COLLECTION_DEFINITION_CHANGED");
    }
    @Test void oversizedReceiptWindowsAreRejectedBeforeLoadingTheirContent() {
        commit(List.of(),true,activities("a"));
        jdbc.update("UPDATE ops_system_alert_collection_page SET receipt_json=REPEAT('x',8388609)");
        assertProblem(read("a"),"COLLECTION_PROOF_LIMIT_EXCEEDED");
    }
    @Test void oversizedIgnoredContentIsExplicitlyIncompleteAndDoesNotBloatReceipts() {
        jdbc.update("INSERT INTO ops_system_alert_rule(id,rule_name,action,match_scope,match_mode) VALUES(1,'fixture','IGNORE','ALL_TEXT','ANY')");
        jdbc.update("INSERT INTO ops_system_alert_rule_keyword(rule_id,keyword) VALUES(1,'fixture')");
        var log=new ElkSystemAlertLog("one","a","ERROR","title","fixture",null,"x".repeat(20_000),null,null,clock.instant().minusSeconds(1));
        commit(List.of(log),true,activities("a"));var response=read("a");assertProblem(response,"TRUNCATED_EVIDENCE");
        assertTrue(collections.receiptBytes(collections.find(1L).windowId())<20_000);assertEquals("PARTIAL",ingestion.findSyncState(1L).lastStatus());
    }

    @Test void failedActivityQueryPreservesCollectedErrorsAndPartialState() {
        var claim=store.claim(scope(),rules(),5,30);
        var execution=new LogQueryReceipt(target(),clock.instant(),clock.instant(),"b".repeat(64),List.of(),"SERVICE_ACTIVITY_QUERY_FAILED");
        store.commit(claim,new SystemAlertLogSource.ErrorPage(List.of(event("one","a")),null,true,false,execution));
        assertEquals("PARTIAL",ingestion.findSyncState(1L).lastStatus());assertEquals(1,read("a").totalCount());assertProblem(read("a"),"SERVICE_ACTIVITY_QUERY_FAILED");
    }

    @Test void ltsScopeIsVerifiedAgainstItsOwnSourceAndStoresEventsAsLts() {
        // 范围改成 LTS 来源并配一条日志流；索引模式留着不删，是「改回去就能回滚」的前提。
        jdbc.update("UPDATE ops_system_alert_scope SET source_type='LTS'");
        jdbc.update("INSERT INTO ops_system_alert_scope_stream(scope_id,log_group_id,log_stream_id,sort_order) VALUES(1,'group-1','stream-1',0)");
        when(lts.runtime(any())).thenReturn(new SystemAlertLogSource.Runtime(true,10,30,"c".repeat(64)));
        commitLts(List.of(event("one","a")),true,"c".repeat(64));
        var result=read("a");
        assertTrue(result.executionEvidence().complete(),result.executionEvidence().problems().toString());
        assertEquals("c".repeat(64),result.executionEvidence().targetBindingHash());
        assertEquals("LTS",jdbc.queryForObject("SELECT source_type FROM ops_system_alert_event",String.class));
        // 现在的来源绑定与采集时不一致，这批证据不能再用。
        when(lts.runtime(any())).thenReturn(new SystemAlertLogSource.Runtime(true,10,30,"d".repeat(64)));
        assertProblem(read("a"),"COLLECTION_EXECUTION_INVALID");
        // 来源被停用：证据不完整，但已经采到的事件照常可见。
        when(lts.runtime(any())).thenReturn(new SystemAlertLogSource.Runtime(false,10,30,"c".repeat(64)));
        var disabled=read("a");assertProblem(disabled,"COLLECTOR_DISABLED");assertEquals(1,disabled.totalCount());
        // 事件不是以这个来源的身份入库的：不能算进这份证据。
        jdbc.update("UPDATE ops_system_alert_event SET source_type='ELK'");
        assertProblem(read("a"),"QUERY_CONTENT_NOT_IN_COLLECTION");
    }
    @Test void sourceWithoutInstalledImplementationIsReportedNotSilentlyTreatedAsElk() {
        jdbc.update("UPDATE ops_system_alert_scope SET source_type='LTS'");
        jdbc.update("INSERT INTO ops_system_alert_scope_stream(scope_id,log_group_id,log_stream_id,sort_order) VALUES(1,'group-1','stream-1',0)");
        commit(List.of(),true,activities("a"));
        var onlyElk=proxy(new SystemAlertVerificationQueryService(alerts,scopes,ingestion,collections,
                new LogSourceRouter(List.of(new ElasticsearchSystemAlertClient(configs))),json,clock,ZoneOffset.UTC),tx);
        var result=onlyElk.query("BL000012","TEST","a",now().minusMinutes(5),now(),1,30);
        assertProblem(result,"COLLECTION_RECEIPT_UNREADABLE");assertEquals(0,result.totalCount());
    }

    private void commitLts(List<ElkSystemAlertLog> events,boolean complete,String binding) {
        var value=scope();value.setSourceType("LTS");value.setLogStreams(ingestion.findStreams(List.of(1L)));
        var claim=store.claim(value,rules(),10,30);
        var execution=new LogQueryReceipt(binding,clock.instant(),clock.instant(),"b".repeat(64),activities("a"));
        store.commit(claim,new SystemAlertLogSource.ErrorPage(events,complete?null:new SystemAlertLogSource.Position("{\"version\":1,\"sequences\":[]}",binding),complete,false,execution));
    }

    @Test void databaseSecondPrecisionAcceptsOnlyRealRoundingAndRejectsOtherTimeChanges() {
        var log=event("one","a");var scope=scope();var at=LocalDateTime.ofInstant(log.occurredAt(),ZoneOffset.UTC);
        var stored=new SystemAlertStoredEvent(1L,"BL000012","TEST","a","ERROR","SYSTEM_ERROR","title","fixture",null,null,null,null,at,"ELK","one");
        assertTrue(SystemAlertEventProof.matches(stored,scope,log,"SYSTEM_ERROR",ZoneOffset.UTC));
        var fraction=new ElkSystemAlertLog("one","a","ERROR","title","fixture",null,null,null,null,log.occurredAt().plusNanos(700_000_000));
        assertTrue(SystemAlertEventProof.matches(stored,scope,fraction,"SYSTEM_ERROR",ZoneOffset.UTC));
        var shifted=new ElkSystemAlertLog("one","a","ERROR","title","fixture",null,null,null,null,log.occurredAt().plusSeconds(2));
        assertFalse(SystemAlertEventProof.matches(stored,scope,shifted,"SYSTEM_ERROR",ZoneOffset.UTC));
    }

    @Nested
    class ReceiptCleanup {
        private SystemAlertReceiptCleanupService cleanup;
        private SystemAlertReceiptCleanupMapper receipts;

        private final Session session = mock(Session.class);
        private final LocalDate first = LocalDate.of(2026, 11, 4);
        private final List<Partition> layout = new ArrayList<>();

        @BeforeEach
        void prepare() {
            // H2 模拟分区位置及 DDL。实际 MySQL 的默认日期、整月 ADD 和 DROP 在独立测试库验证。
            jdbc.execute("ALTER TABLE ops_system_alert_collection_page ADD partition_date DATE DEFAULT DATE '2026-11-04'");
            var partitions = mock(SystemAlertReceiptPartitions.class);
            when(partitions.exclusive(any())).thenAnswer(a -> a.<java.util.function.Function<Session, Object>>getArgument(0).apply(session));
            receipts = sql.getMapper(SystemAlertReceiptCleanupMapper.class);
            cleanup = new SystemAlertReceiptCleanupService(receipts, query, partitions,
                    new DataSourceTransactionManager(jdbc.getDataSource()), clock);
            layout.add(new Partition(first, first.plusDays(1)));
            layout.add(new Partition(first.plusDays(1), LocalDate.of(2027, 1, 1)));
            when(session.layout()).thenAnswer(a -> List.copyOf(layout));
            doAnswer(a -> {
                Partition p = a.getArgument(0);
                jdbc.update("DELETE FROM ops_system_alert_collection_page WHERE partition_date>=? AND partition_date<?",
                        p.lower(), p.upper());
                layout.remove(p);
                return null;
            }).when(session).drop(any());
        }

        private void newDay() {
            jdbc.execute("ALTER TABLE ops_system_alert_collection_page ALTER COLUMN partition_date SET DEFAULT DATE '"
                    + now().toLocalDate() + "'");
        }

        @Test
        void onlyExpiredReceiptsDisappearWhilePatrolStillSeesTheSameSignal() {
            jdbc.execute("ALTER TABLE ops_system_alert_event ADD COLUMN fingerprint VARCHAR(64)");
            jdbc.execute("ALTER TABLE ops_system_alert_event ADD COLUMN incident_id BIGINT");
            var patrol = sql.getMapper(SignalRowMapper.class);
            commit(List.of(event("patrol", "a")), true, activities("a"));
            String expired = collections.find(1L).windowId();
            var signal = patrol.findAfter(0, patrol.findMaxId(), 10).getFirst();
            assertEquals("patrol", signal.getSourceEventId());
            clock.advance(600);
            commit(List.of(), true, activities("a"));
            var state = collections.find(1L);
            var proof = read("a").executionEvidence();
            assertTrue(proof.complete());
            clock.advance(7 * 86400 - 600);
            assertEquals(0, cleanup.cleanup(false).dropped(), "恰好七天不能删");
            clock.advance(86400);
            assertEquals(new SystemAlertReceiptCleanupService.Result(0, 1, 0, 0, 1), cleanup.cleanup(true));
            assertEquals(1, collections.pages(expired).size());
            assertEquals(1, cleanup.cleanup(false).dropped());
            assertEquals(0, cleanup.cleanup(false).dropped());
            assertTrue(collections.pages(expired).isEmpty());
            assertEquals(state, collections.find(1L));
            var signals = patrol.findAfter(0, patrol.findMaxId(), 10);
            assertEquals(1, signals.size());
            assertEquals(signal.getId(), signals.getFirst().getId());
            assertEquals(signal.getSourceEventId(), signals.getFirst().getSourceEventId());
            var verified = query.query("BL000012", "TEST", "a", state.toTime().minusMinutes(5), state.toTime(), 1, 30);
            assertTrue(verified.executionEvidence().complete());
            assertEquals(proof.receiptChainHash(), verified.executionEvidence().receiptChainHash());
            // 新窗口会回看上一个窗口末尾五分钟。即使它覆盖了旧时间段，也不能凭空证明旧事件已恢复。
            var historical = query.query("BL000012","TEST","a",state.toTime().minusMinutes(15),
                    state.toTime().minusMinutes(10),1,30);
            assertEquals(1, historical.totalCount());
            assertProblem(historical, "QUERY_CONTENT_DIFFERS_FROM_COLLECTION");
        }

        @Test
        void ordinaryRetryContinuesTheSamePageChainWhileExpiredHistoryIsDeleted() {
            commit(List.of(), true, activities("a"));
            clock.advance(60);
            commit(List.of(), true, activities("a"));
            clock.advance(86400);
            newDay();
            commit(List.of(), false, List.of());
            var claim = store.claim(scope(), rules(), 5, 30);
            store.fail(claim, "temporary failure", false);
            var pending = collections.find(1L);
            clock.advance(8 * 86400);
            assertEquals(1, cleanup.cleanup(false).dropped());
            assertEquals(pending, collections.find(1L));
            var retry = store.claim(scope(), rules(), 5, 30);
            assertEquals(pending.windowId(), retry.state().windowId());
            assertNotNull(store.position(retry.state()));
            assertEquals(store.position(pending), store.position(retry.state()));
            store.commit(retry, new SystemAlertLogSource.ErrorPage(List.of(), null, true, false, execution(activities("a"))));
            assertTrue(query.hasIntactChain(1L, pending.windowId(), 2));
            assertEquals(pending.toTime(), collections.find(1L).coveredUntil());
        }

        @Test
        void activeAndRestartedWindowKeepTheirPagesAndResumePosition() {
            commit(List.of(event("partial","a")), false, List.of());
            var partial = collections.find(1L);
            clock.advance(8 * 86400);
            assertEquals(0, cleanup.cleanup(false).dropped());
            var claim = store.claim(scope(), rules(), 5, 30);
            assertNotNull(store.position(claim.state()));
            store.fail(claim, "PIT expired", true);
            var restarted = collections.find(1L);
            assertNotEquals(partial.windowId(), restarted.windowId());
            assertEquals("ERROR", restarted.status());
            assertEquals(0, cleanup.cleanup(false).dropped());
            assertEquals(restarted, collections.find(1L));
            assertEquals(1, collections.pages(partial.windowId()).size());
            var next = store.claim(scope(), rules(), 5, 30);
            assertEquals(partial.readDownTo(), SystemAlertCollectionStore.readTo(next.state()));
            assertEquals(0, cleanup.cleanup(false).dropped());
            store.commit(next, new SystemAlertLogSource.ErrorPage(List.of(), null, true, false, execution(activities("a"))));
            assertEquals("COMPLETE", collections.find(1L).status());
            assertEquals(partial.toTime(), collections.find(1L).coveredUntil());
        }

        @Test
        void newerBrokenChainDoesNotEvictLastIntactChainOrSplitCrossDayWindow() {
            commit(List.of(), false, List.of());
            commit(List.of(), true, activities("a"));
            String good = collections.find(1L).windowId();
            clock.advance(60);
            commit(List.of(), true, activities("a"));
            String broken = collections.find(1L).windowId();
            jdbc.update("UPDATE ops_system_alert_collection_page SET receipt_hash='invalid' WHERE window_id=?", broken);
            clock.advance(86400);
            newDay();
            commit(List.of(), false, List.of());
            String active = collections.find(1L).windowId();
            clock.advance(8 * 86400);
            assertTrue(query.hasIntactChain(1L, good, 2));
            assertFalse(query.hasIntactChain(1L, broken, 1));
            assertEquals(3, cleanup.cleanup(false).protectedPages());
            assertEquals(2, collections.pages(good).size());
            assertEquals(1, collections.pages(broken).size());
            commit(List.of(), true, activities("a"));
            clock.advance(60);
            commit(List.of(), true, activities("a"));
            assertEquals(0, cleanup.cleanup(false).dropped());
            assertEquals(2, collections.pages(active).size(), "末页还在七天内，不能只删首页");
        }

        @Test
        void moveWholeWindowWhenLastPageWasWrittenLate() {
            commit(List.of(), false, List.of());
            var pending = collections.find(1L);
            clock.advance(8 * 86400);
            commit(List.of(), true, activities("a"));
            clock.advance(60);
            newDay();
            commit(List.of(), true, activities("a"));
            assertEquals(2, cleanup.cleanup(false).protectedPages());
            assertEquals(2, collections.pages(pending.windowId()).size());
            assertTrue(query.hasIntactChain(1L, pending.windowId(), 2));
            assertEquals(2, receipts.windows(now().toLocalDate(), now().toLocalDate().plusDays(1)).size());
        }

        @Test
        void eachScopeKeepsOwnEvidenceAndDdlFailureCanRetryAfterMoves() {
            commit(List.of(), true, activities("a"));
            var old = collections.latestComplete(1L);
            clock.advance(60);
            commit(List.of(), true, activities("a"));
            var second = scope();
            second.setId(2L);
            var claim = store.claim(second, rules(), 5, 30);
            store.commit(claim, new SystemAlertLogSource.ErrorPage(List.of(), null, true, false, execution(activities("a"))));
            var other = collections.latestComplete(2L);
            clock.advance(8 * 86400);
            assertEquals(2, cleanup.cleanup(true).protectedPages());
            var part = layout.getFirst();
            doThrow(new IllegalStateException("metadata lock timeout")).doAnswer(a -> {
                jdbc.update("DELETE FROM ops_system_alert_collection_page WHERE partition_date=?", first);
                return null;
            }).when(session).drop(part);
            assertThrows(IllegalStateException.class, () -> cleanup.cleanup(false));
            assertEquals(1, collections.pages(old.windowId()).size());
            assertEquals(1, cleanup.cleanup(false).dropped());
            assertTrue(collections.pages(old.windowId()).isEmpty());
            assertEquals(List.of(other), collections.pages(other.windowId()));
            assertTrue(query.hasIntactChain(1L, collections.latestComplete(1L).windowId(), 1));
        }

        @Test
        void mismatchedMovedProofRollsBackWithoutDroppingPartition() {
            commit(List.of(), true, activities("a"));
            var end = collections.latestComplete(1L);
            clock.advance(8 * 86400);
            var changed = spy(receipts);
            doReturn(List.of(new SystemAlertReceiptCleanupMapper.PageProof(end.id(), 1, "changed")))
                    .when(changed).proofs(any(), eq(now().toLocalDate()), any());
            var partitions = mock(SystemAlertReceiptPartitions.class);
            when(partitions.exclusive(any())).thenAnswer(a -> a.<java.util.function.Function<Session, Object>>getArgument(0).apply(session));
            var guarded = new SystemAlertReceiptCleanupService(changed, query, partitions,
                    new DataSourceTransactionManager(jdbc.getDataSource()), clock);
            assertThrows(IllegalStateException.class, () -> guarded.cleanup(false));
            verify(session, never()).drop(any());
            assertEquals(1, receipts.windows(first, first.plusDays(1)).size());
            assertEquals(List.of(end), collections.pages(end.windowId()));
        }

        @Test
        void insertionAfterInventoryCannotBeSilentlyDropped() {
            commit(List.of(), true, activities("a"));
            clock.advance(8 * 86400);
            var changed = spy(receipts);
            doAnswer(a -> {
                var proofs = receipts.proofs(a.getArgument(0), a.getArgument(1), a.getArgument(2));
                jdbc.update("""
                        INSERT INTO ops_system_alert_collection_page
                        SELECT RANDOM_UUID(),scope_id,'unexpected',1,definition_hash,from_time,to_time,
                               0,receipt_json,receipt_hash,created_at,?
                        FROM ops_system_alert_collection_page LIMIT 1
                        """, first);
                return proofs;
            }).when(changed).proofs(any(), eq(now().toLocalDate()), any());
            var partitions = mock(SystemAlertReceiptPartitions.class);
            when(partitions.exclusive(any())).thenAnswer(a -> a.<java.util.function.Function<Session, Object>>getArgument(0).apply(session));
            var guarded = new SystemAlertReceiptCleanupService(changed, query, partitions,
                    new DataSourceTransactionManager(jdbc.getDataSource()), clock);
            assertThrows(IllegalStateException.class, () -> guarded.cleanup(false));
            verify(session, never()).drop(any());
            assertEquals(1, collections.pages("unexpected").size());
        }

        @Test
        void changedStateAtFinalGuardPreventsDrop() {
            commit(List.of(), true, activities("a"));
            var latest = collections.latestComplete(1L);
            clock.advance(8 * 86400);
            var changed = spy(receipts);
            doReturn(new SystemAlertReceiptCleanupMapper.Scope(1L, latest.windowId(), latest.toTime(), "ERROR"))
                    .when(changed).guard(1L);
            var partitions = mock(SystemAlertReceiptPartitions.class);
            when(partitions.exclusive(any())).thenAnswer(a -> a.<java.util.function.Function<Session, Object>>getArgument(0).apply(session));
            var guarded = new SystemAlertReceiptCleanupService(changed, query, partitions,
                    new DataSourceTransactionManager(jdbc.getDataSource()), clock);
            assertThrows(IllegalStateException.class, () -> guarded.cleanup(false));
            verify(session, never()).drop(any());
            assertEquals(List.of(latest), collections.pages(latest.windowId()));
        }

        @Test
        void extensionPrecedesRecoveryAndPreviewDoesNotWrite() {
            var gap = LocalDate.of(2026, 12, 1);
            layout.clear();
            layout.add(new Partition(first, gap));
            assertEquals(1, cleanup.cleanup(true).months());
            verify(session, never()).appendMonth(any());
            doAnswer(a -> { layout.add(new Partition(gap, gap.plusMonths(1))); return null; })
                    .when(session).appendMonth(gap);
            cleanup.extend();
            assertEquals(0, cleanup.cleanup(false).months());
            verify(session, times(1)).appendMonth(gap);
            verify(session, never()).drop(any());
        }
    }

    private void assertProblem(SystemAlertDashboardResponse response,String problem) { assertFalse(response.executionEvidence().complete());assertTrue(response.executionEvidence().problems().contains(problem),response.executionEvidence().problems().toString()); }
    private SystemAlertDashboardResponse read(String service) {return query.query("BL000012","TEST",service,now().minusMinutes(5),now(),1,30);}
    private SystemAlertScopeEntity scope() { var value=scopes.findById(1L);value.setServices(ingestion.findServices(List.of(1L)));value.setIndexPatterns(List.of("workhub-*"));value.setIndexPatternExpression("workhub-*");value.setLogStreams(ingestion.findStreams(List.of(1L)));return value; }
    private List<SystemAlertRuleEntity> rules() {var values=ingestion.findEnabledRules();for(var rule:values)rule.setKeywords(ingestion.findRuleKeywords(List.of(rule.getId())).stream().map(SystemAlertRuleKeywordEntity::keyword).toList());return values;}
    private void commit(List<ElkSystemAlertLog> events,boolean complete,List<BusinessLogQueryEvidence.Activity> activities) {
        var claim=store.claim(scope(),rules(),5,30);var next=complete?null:new SystemAlertLogSource.Position("{\"version\":1,\"sequences\":[]}",target());
        store.commit(claim,new SystemAlertLogSource.ErrorPage(events,next,complete,false,execution(activities)));
    }
    private String target() {return ElasticsearchSystemAlertClient.targetBinding(configs.current(null,"workhub-*"));}
    private LogQueryReceipt execution(List<BusinessLogQueryEvidence.Activity> activities) {return new LogQueryReceipt(target(),clock.instant(),clock.instant(),"b".repeat(64),activities);}
    private List<BusinessLogQueryEvidence.Activity> activities(String...names) {return Arrays.stream(names).map(name->new BusinessLogQueryEvidence.Activity(name,1,clock.instant().minusSeconds(1),"a".repeat(64))).toList();}
    private ElkSystemAlertLog event(String id,String service) {return new ElkSystemAlertLog(id,service,"ERROR","title","fixture",null,null,null,null,clock.instant().minusSeconds(1));}
    private LocalDateTime now(){return LocalDateTime.ofInstant(clock.instant(),ZoneOffset.UTC);}
    private void create(String sql,String table){var match=Pattern.compile("(?s)CREATE TABLE (?:IF NOT EXISTS )?`"+table+"`.*?;",Pattern.CASE_INSENSITIVE).matcher(sql);assertTrue(match.find());jdbc.execute(match.group().replaceAll("(?i)ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", ""));}
    /** 数字员工取证器已随任务模式删除（REQ-c051a911）；这里保留它对系统预警证据的换算口径：事件键=工具:定义摘要:目标绑定摘要:采集窗口，数据时间=各服务最近活动时间的最小值。 */
    private record Fact(String eventKey, Instant dataAt, List<String> problems) { }
    private Fact inspect(SystemAlertDashboardResponse result) {
        var proof=result.executionEvidence();Instant dataAt=null;var problems=new ArrayList<String>();
        if(!proof.complete()||proof.problems()==null||!proof.problems().isEmpty()) {problems.add("COLLECTION_COVERAGE_UNPROVEN");if(proof.problems()!=null) problems.addAll(proof.problems());}
        for(var activity:proof.activities()) {
            if(proof.from()==null||proof.to()==null||activity.latestAt().isBefore(proof.from())||activity.latestAt().isAfter(proof.to())) problems.add("DATA_OUTSIDE_QUERY_WINDOW");
            if(dataAt==null||activity.latestAt().isBefore(dataAt)) dataAt=activity.latestAt();
        }
        return new Fact("monitor.system.alerts:"+proof.definitionHash()+":"+proof.targetBindingHash()+":"+proof.windowId(),dataAt,List.copyOf(problems));
    }
    private static class MutableClock extends Clock {private Instant at=Instant.parse("2026-11-04T08:00:00Z");public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}public Instant instant(){return at;}void advance(long seconds){at=at.plusSeconds(seconds);}}
}
