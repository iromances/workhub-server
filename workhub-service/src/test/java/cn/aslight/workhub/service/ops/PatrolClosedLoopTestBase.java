package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.NotifyPolicyMapper;
import cn.aslight.workhub.dao.ops.OncallRosterMapper;
import cn.aslight.workhub.dao.ops.PatrolAlertStateMapper;
import cn.aslight.workhub.dao.ops.PatrolSeverityStandardMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketLogMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.mock;

/**
 * 巡检团队问题发现与通报闭环（REQ-8537152e）阶段 1 的测试基座：H2 上按真实迁移建表（工单表 + 阶段 1 迁移），
 * 用生产 Mapper，不连接业务数据库、不调用 AI。
 */
public abstract class PatrolClosedLoopTestBase {
    protected final MutableClock clock = new MutableClock(Instant.parse("2026-12-19T02:00:00Z"));
    private Connection keepAlive;
    protected JdbcTemplate jdbc;
    protected DataSourceTransactionManager manager;
    protected OncallRosterMapper rosterMapper;
    protected NotifyPolicyMapper policyMapper;
    protected PatrolAlertStateMapper stateMapper;
    protected PatrolSeverityStandardMapper standardMapper;
    protected IterationTicketMapper ticketMapper;
    protected IterationTicketLogMapper ticketLogMapper;

    @BeforeEach
    protected void setUpClosedLoopSchema() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        PatrolClosedLoopSchema.apply(keepAlive);

        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(OncallRosterMapper.class);
        configuration.addMapper(NotifyPolicyMapper.class);
        configuration.addMapper(PatrolAlertStateMapper.class);
        configuration.addMapper(PatrolSeverityStandardMapper.class);
        configuration.addMapper(IterationTicketMapper.class);
        configuration.addMapper(IterationTicketLogMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        rosterMapper = sessions.getMapper(OncallRosterMapper.class);
        policyMapper = sessions.getMapper(NotifyPolicyMapper.class);
        stateMapper = sessions.getMapper(PatrolAlertStateMapper.class);
        standardMapper = sessions.getMapper(PatrolSeverityStandardMapper.class);
        ticketMapper = sessions.getMapper(IterationTicketMapper.class);
        ticketLogMapper = sessions.getMapper(IterationTicketLogMapper.class);
        manager = new DataSourceTransactionManager(dataSource);
    }

    protected PatrolSeverityStandardService installStandards() throws Exception {
        for (String file : List.of("V20261228_070000__patrol_severity_standard.sql",
                "V20270101_222500__patrol_severity_automatic.sql")) {
            for (String sql : PatrolClosedLoopSchema.migrationStatements(file)) jdbc.execute(sql);
        }
        var json = new ObjectMapper();
        var audit = new PatrolConfigAudit(mock(SystemAuditService.class), json);
        return new PatrolSeverityStandardService(standardMapper, audit, json);
    }

    @AfterEach
    protected void closeClosedLoopSchema() throws Exception {
        keepAlive.close();
    }

    /** 开关：通报路由与工单时限按参数取值，阶段 2、4 的两个开关保持关闭。 */
    public static ClosedLoopSwitches switches(boolean notifyRouting, boolean ticketSla) {
        return new ClosedLoopSwitches(notifyRouting, ticketSla, false, false, "platform-owner", 24);
    }

    public static final class MutableClock extends Clock {
        private Instant at;

        public MutableClock(Instant at) { this.at = at; }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return this; }

        @Override public Instant instant() { return at; }

        public void advance(long seconds) { at = at.plusSeconds(seconds); }
    }
}
