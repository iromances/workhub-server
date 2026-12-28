package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import cn.aslight.workhub.service.agent.A2aTestSchema;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-79894896：对外入口按凭据计的并发与速率，名额记在 pm_a2a_slot。
 * H2 没有 MySQL 的 utc_timestamp，这里用一个返回同一 JVM 时钟的函数替身给限流窗口计时。
 */
/** 类须是 public：H2 经反射调用下面的函数替身。 */
public class A2aTrafficTest {
    private static final String CREDENTIAL = "cred-a";
    private JdbcTemplate jdbc;
    private A2aTraffic traffic;

    @BeforeEach
    void schema() throws Exception {
        var dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
                + ";MODE=MySQL;LOCK_TIMEOUT=5000;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = dataSource.getConnection()) {
            A2aTestSchema.apply(connection);
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE ALIAS utc_timestamp FOR \"" + A2aTrafficTest.class.getName() + ".utcTimestamp\"");
            }
        }
        jdbc = new JdbcTemplate(dataSource);
        traffic = new A2aTraffic(new CollaborationCommands(new CollaborationStore(jdbc),
                new CollaborationSwitches(true, false, false, true, false), new ObjectMapper(), new DataSourceTransactionManager(dataSource)));
    }

    /** utc_timestamp 的替身：当前 UTC 时刻。精度参数照 MySQL 的写法接收，不影响取值。 */
    public static Timestamp utcTimestamp(int precision) { return Timestamp.from(Instant.now()); }

    @Test
    void aCredentialHoldsAtMostFiveBusySlots() {
        var held = new ArrayList<A2aTraffic.Ticket>();
        for (int i = 0; i < 5; i++) held.add(traffic.enter(CREDENTIAL));

        var refused = assertThrows(A2aProtocol.Rejected.class, () -> traffic.enter(CREDENTIAL));
        assertEquals(429, refused.http);
        assertEquals("RATE_LIMITED", refused.reason);
        assertEquals(5, held.size(), "被拒的请求不留名额");
        // 名额按凭据计，别的凭据不受影响。
        try (var other = traffic.enter("cred-b")) { assertNotNull(other); }

        // 归还一个名额后又能进入；归还只改忙闲标记，重复归还无副作用。
        var first = held.removeFirst();
        first.close();
        first.close();
        try (var again = traffic.enter(CREDENTIAL)) {
            // 最早占住的四个，加上这一个。
            assertEquals(5L, jdbc.queryForObject("select count(*) from pm_a2a_slot where credential_id=? and busy", Long.class, CREDENTIAL));
        }
        // 离开 try 的新名额已归还，剩下最早占住的四个。
        assertEquals(4L, jdbc.queryForObject("select count(*) from pm_a2a_slot where credential_id=? and busy", Long.class, CREDENTIAL));
        held.forEach(A2aTraffic.Ticket::close);
        assertEquals(0L, jdbc.queryForObject("select count(*) from pm_a2a_slot where credential_id=? and busy", Long.class, CREDENTIAL));
    }

    @Test
    void aFullRateWindowIsWaitedForUntilTheOldestRequestAgesOut() {
        // 这一秒里已有 10 个请求，最早的约 0.3 秒前：等它们满一秒（约再等 0.7 秒）后放行，不拒绝。
        for (int i = 0; i < 10; i++) slot(CREDENTIAL, Instant.now().minusMillis(300), false);

        long started = System.nanoTime();
        try (var ticket = traffic.enter(CREDENTIAL)) { assertNotNull(ticket); }
        long waited = (System.nanoTime() - started) / 1_000_000;
        assertTrue(waited >= 400, "应当等窗口腾出名额，实际等待 " + waited + " 毫秒");
        assertTrue(waited < 1_200, "窗口腾出名额后应立即放行，不必等到时限，实际等待 " + waited + " 毫秒");
    }

    @Test
    void aRateWindowThatStaysFullIsRefusedAfterAbout1_2Seconds() {
        // 窗口一直占满（这里把 10 个请求记在将来，它们不会因超时而腾出名额）：最多等约 1.2 秒，然后 429。
        for (int i = 0; i < 10; i++) slot(CREDENTIAL, Instant.now().plusSeconds(3600), false);

        long started = System.nanoTime();
        var refused = assertThrows(A2aProtocol.Rejected.class, () -> traffic.enter(CREDENTIAL));
        long waited = (System.nanoTime() - started) / 1_000_000;
        assertEquals(429, refused.http);
        assertEquals("RATE_LIMITED", refused.reason);
        assertTrue(waited >= 1_200 && waited < 3_000, "等待时长 " + waited + " 毫秒");
        assertEquals(10L, jdbc.queryForObject("select count(*) from pm_a2a_slot where credential_id=?", Long.class, CREDENTIAL), "被拒的请求不留名额");
    }

    @Test
    void staleSlotsAreClearedOnTheNextRequest() {
        // 卡住的名额 20 秒后回收，已归还的一秒后清掉，都不再占并发。
        slot(CREDENTIAL, Instant.now().minusSeconds(21), true);
        slot(CREDENTIAL, Instant.now().minusSeconds(21), true);
        slot(CREDENTIAL, Instant.now().minusSeconds(2), false);

        try (var ticket = traffic.enter(CREDENTIAL)) { assertNotNull(ticket); }
        assertEquals(1L, jdbc.queryForObject("select count(*) from pm_a2a_slot where credential_id=?", Long.class, CREDENTIAL));
    }

    private void slot(String credential, Instant startedAt, boolean busy) {
        jdbc.update("insert into pm_a2a_slot values(?,?,?,?)", UUID.randomUUID().toString(), credential, Timestamp.from(startedAt), busy);
    }
}
