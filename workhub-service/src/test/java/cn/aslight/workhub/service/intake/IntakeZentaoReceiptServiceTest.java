package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.*;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeTestDeployment.*;
import cn.aslight.workhub.service.intake.ZentaoClient.ZentaoTestTask;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真正的 MyBatis/Spring 多连接事务，仅模拟禅道客户端。 */
class IntakeZentaoReceiptServiceTest {
    private final IntakeRecordEntity intake = new IntakeRecordEntity();
    private final ZentaoClient client = mock(ZentaoClient.class);
    private final ZentaoTestTask task = new ZentaoTestTask("123","https://zen.invalid/testtask-view-123.html");
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;
    private IntakeZentaoReceiptService service;
    private IntakeTestDeploymentMapper deployments;

    @BeforeEach void setup() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = source.getConnection();
        jdbc = new JdbcTemplate(source);
        jdbc.execute(DeploymentTestSchema.deploymentMigration());
        jdbc.execute(DeploymentTestSchema.inputMigration());
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(IntakeZentaoReceiptMapper.class);
        configuration.addMapper(IntakeTestDeploymentMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        var transactions = new DataSourceTransactionManager(source);
        transaction = new TransactionTemplate(transactions);
        var intakes = mock(IntakeMapper.class);
        intake.setId(7L);
        when(intakes.findById(7L)).thenReturn(intake);
        deployments = sessions.getMapper(IntakeTestDeploymentMapper.class);
        service = new IntakeZentaoReceiptService(sessions.getMapper(IntakeZentaoReceiptMapper.class), intakes,
                mock(IntakeSubmitTestReviewMapper.class),client,transactions);
    }

    @AfterEach void close() throws Exception { keepAlive.close(); }

    private ZentaoTestTask create() {
        return service.createOrReuse(intake,"tester","测试单","dev");
    }

    @Test void outerRollbackPreservesTheReceiptButRollsBackEveryDeployment() {
        when(client.createTestTask(any(),any(),any(),any(),any())).thenReturn(task);
        transaction.executeWithoutResult(tx -> {
            addDeployment("one",7L);
            addDeployment("two",7L);
            assertEquals(task,create());
            tx.setRollbackOnly();
        });
        assertNull(deployments.find("one"));
        assertNull(deployments.find("two"));
        assertEquals("SUCCESS",service.detail(7L).state());
        assertEquals(task,transaction.execute(tx -> create()));
        verify(client,only()).createTestTask(any(),any(),any(),any(),any());
    }

    @Test void twoConcurrentRequestsCannotBothSend() throws Exception {
        var sending = new CountDownLatch(1);
        var complete = new CountDownLatch(1);
        when(client.createTestTask(any(),any(),any(),any(),any())).thenAnswer(call -> {
            sending.countDown();
            assertTrue(complete.await(5,TimeUnit.SECONDS));
            return task;
        });
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(this::create);
            assertTrue(sending.await(5,TimeUnit.SECONDS));
            try {
                assertThrows(IllegalArgumentException.class,this::create);
                var receipt = service.detail(7L);
                assertFalse(receipt.canReconcile());
                assertThrows(IllegalArgumentException.class,() -> service.reconcile(7L,
                        new Reconciliation(receipt.attemptId(),null,true,"尚未返回"),"dev"));
            } finally {
                complete.countDown();
            }
            assertEquals(task,first.get(5,TimeUnit.SECONDS));
        }
        verify(client,only()).createTestTask(any(),any(),any(),any(),any());
    }

    @Test void ambiguousWriteRequiresEvidenceAndReusesTheRecoveredNumber() {
        when(client.createTestTask(any(),any(),any(),any(),any())).thenThrow(new ZentaoClient.UncertainTestTask());
        when(client.testTaskUrl("123")).thenReturn(task.url());
        assertThrows(IllegalArgumentException.class,this::create);
        var receipt = service.detail(7L);
        assertEquals("UNKNOWN",receipt.state());
        assertTrue(receipt.canReconcile());
        assertThrows(IllegalArgumentException.class,this::create);
        assertThrows(IllegalArgumentException.class,() -> service.reconcile(7L,
                new Reconciliation(receipt.attemptId(),"123",true,"矛盾"),"ops"));
        assertThrows(IllegalArgumentException.class,() -> service.reconcile(7L,
                new Reconciliation(receipt.attemptId(),"123",false,""),"ops"));
        var result = transaction.execute(tx -> service.reconcile(7L,
                new Reconciliation(receipt.attemptId(),"123",false,"已查看原单"),"ops"));
        assertEquals("SUCCESS",result.state());
        assertEquals(task,create());
        assertEquals("ops",jdbc.queryForObject("SELECT operator_name FROM pm_intake_test_zentao_resolution",String.class));
        verify(client,times(1)).createTestTask(any(),any(),any(),any(),any());
    }

    @Test void acknowledgedAbsenceAllowsExactlyOneNewAttemptAndStaleAcknowledgmentIsRejected() {
        when(client.createTestTask(any(),any(),any(),any(),any())).thenThrow(new ZentaoClient.UncertainTestTask())
                .thenThrow(new ZentaoClient.UncertainTestTask()).thenReturn(task);
        assertThrows(IllegalArgumentException.class,this::create);
        var first = new Reconciliation(service.detail(7L).attemptId(),null,true,"已核对没有单据");
        assertEquals("RETRY",service.reconcile(7L,first,"ops").state());
        assertThrows(IllegalArgumentException.class,this::create);
        assertThrows(IllegalArgumentException.class,() -> service.reconcile(7L,first,"ops"));
        var next = new Reconciliation(service.detail(7L).attemptId(),null,true,"已再次核对");
        service.reconcile(7L,next,"ops");
        assertEquals(task,create());
        assertEquals(2,jdbc.queryForObject("SELECT COUNT(*) FROM pm_intake_test_zentao_resolution",Integer.class));
    }

    @Test void interruptedClaimRequiresManualReconciliationEvenWhenOld() {
        jdbc.update("""
                INSERT INTO pm_intake_test_zentao_receipt(intake_id,state,attempt_id,operator_name,updated_at)
                VALUES (7,'SENDING','stale','dev',TIMESTAMPADD(MINUTE,-31,CURRENT_TIMESTAMP))
                """);
        assertThrows(IllegalArgumentException.class,this::create);
        assertTrue(service.detail(7L).canReconcile());
        verifyNoInteractions(client);
        assertEquals("RETRY",service.reconcile(7L,new Reconciliation("stale",null,true,"核对后未找到原单"),"ops").state());
    }

    @Test void knownRejectionDoesNotLeakTheBodyOrBlockAValidResubmit() {
        when(client.createTestTask(any(),any(),any(),any(),any()))
                .thenThrow(new IllegalStateException("private response")).thenReturn(task);
        assertFalse(assertThrows(IllegalArgumentException.class,this::create).getMessage().contains("private"));
        assertEquals("RETRY",service.detail(7L).state());
        assertEquals(task,create());
    }

    private void addDeployment(String name, Long id) {
        deployments.lockResource("instance:shared");
        deployments.insert(new Row(name,id,"job:"+name,"{}","PENDING",null,null,null,null,null,"dev",null,null));
        deployments.addItem(new ReleaseItem(name,id,"cycle","batch",name,"instance:shared",10,"PENDING",null,null,null));
    }

    @Test void independentRegistrationsCannotPassAnUncommittedPredecessor() throws Exception {
        var staged = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> transaction.executeWithoutResult(tx -> {
                addDeployment("first",7L);
                staged.countDown();
                try { assertTrue(started.await(4,TimeUnit.SECONDS)); }
                catch (InterruptedException ex) { throw new AssertionError(ex); }
            }));
            assertTrue(staged.await(4,TimeUnit.SECONDS));
            var second = pool.submit(() -> transaction.executeWithoutResult(tx -> {
                started.countDown();
                addDeployment("next",8L);
            }));
            first.get(5,TimeUnit.SECONDS);
            second.get(5,TimeUnit.SECONDS);
        }
        assertEquals(1,deployments.pending().size());
        assertEquals("first",deployments.pending().getFirst().id());
        assertEquals("等待同组任务结束",deployments.waitingReason("next"));
    }
}
