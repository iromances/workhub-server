package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.im.AgentImBindingMapper;
import cn.aslight.workhub.dao.im.AgentImGroupSettingMapper;
import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.dao.im.AgentIntegrationLinkMapper;
import cn.aslight.workhub.dao.im.ImAgentIntegrationSchema;
import cn.aslight.workhub.dao.im.ImIdentityMapper;
import cn.aslight.workhub.dao.im.ImPermissionUserMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * REQ-f28567e3 T-05、T-08 服务层测试的 H2（MODE=MySQL）底座：用真实迁移建表（一期、改名、关联三份迁移，含关联表和待送达表），灌几个账号；
 * Mapper 走 MyBatis-Spring 的 SqlSessionTemplate，服务里的 TransactionTemplate 才管得住它们。
 */
final class ImServiceTestDatabase implements AutoCloseable {
    static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 24, 10, 0, 0);

    final JdbcDataSource source = new JdbcDataSource();
    final JdbcTemplate jdbc;
    final DataSourceTransactionManager transactions;
    private final Connection keepAlive;
    private final SqlSessionTemplate sessions;

    private ImServiceTestDatabase() throws Exception {
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = source.getConnection();
        jdbc = new JdbcTemplate(source);
        ImAgentIntegrationSchema.create(jdbc);
        ImAgentIntegrationSchema.migrate(jdbc);
        // 账号：shihao 有邮箱；wangwu、noview、admin 没有；lisi 已停用
        jdbc.update("INSERT INTO sys_user (user_name, display_name, email, status, deleted) VALUES "
                + "('shihao', '石浩', 'shihao@example.com', 'ACTIVE', 0), "
                + "('wangwu', '王五', NULL, 'ACTIVE', 0), "
                + "('noview', '无权', NULL, 'ACTIVE', 0), "
                + "('admin', '管理员', NULL, 'ACTIVE', 0), "
                + "('lisi', '李四', NULL, 'DISABLED', 0)");
        transactions = new DataSourceTransactionManager(source);
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        for (Class<?> mapper : List.of(AgentImBindingMapper.class, AgentImTaskMapper.class, AgentImGroupSettingMapper.class,
                AgentIntegrationLinkMapper.class, ImIdentityMapper.class, UserMapper.class, ImPermissionUserMapper.class)) {
            configuration.addMapper(mapper);
        }
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(source);
        factory.setConfiguration(configuration);
        sessions = new SqlSessionTemplate(factory.getObject());
    }

    static ImServiceTestDatabase create() {
        try {
            return new ImServiceTestDatabase();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    <T> T mapper(Class<T> type) {
        return sessions.getMapper(type);
    }

    int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    @Override
    public void close() throws Exception {
        keepAlive.close();
    }
}
