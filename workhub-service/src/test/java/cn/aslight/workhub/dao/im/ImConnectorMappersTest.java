package cn.aslight.workhub.dao.im;

import cn.aslight.workhub.model.im.AgentImBindingEntity;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static cn.aslight.workhub.model.im.AgentImBindingEntity.RUN_MODE_SERVER;
import static cn.aslight.workhub.model.im.AgentImBindingEntity.STATUS_ACTIVE;
import static cn.aslight.workhub.model.im.AgentImBindingEntity.STATUS_REMOVED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_ACCEPTED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_COMPLETED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_EXPIRED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_FAILED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_QUEUED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_RECEIVED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_REJECTED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_REPORTED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_REPORT_FAILED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-f28567e3 T-05、T-08 在 Mapper 上补的方法：绑定的重新启用与离线收口，任务的过期、放弃与在途查询，权限持有人的查询。
 * 用真实迁移在 H2（MODE=MySQL）上建表；前两步已有的方法见 {@link ImAgentMappersTest}。
 */
class ImConnectorMappersTest {
    private static final LocalDateTime T1 = LocalDateTime.of(2026, 12, 24, 9, 0, 0);
    private static final LocalDateTime T2 = T1.plusMinutes(1);
    private static final LocalDateTime T3 = T1.plusMinutes(10);

    private Connection keepAlive;
    private SqlSession session;
    private JdbcTemplate jdbc;
    private AgentImBindingMapper bindings;
    private AgentImTaskMapper tasks;
    private ImPermissionUserMapper permissionUsers;

    @BeforeEach
    void setUp() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = source.getConnection();
        jdbc = new JdbcTemplate(source);
        ImAgentIntegrationSchema.create(jdbc);
        ImAgentIntegrationSchema.migrate(jdbc);

        var config = new Configuration(new Environment("test", new JdbcTransactionFactory(), source));
        config.setMapUnderscoreToCamelCase(true);
        for (Class<?> mapper : List.of(AgentImBindingMapper.class, AgentImTaskMapper.class, ImPermissionUserMapper.class)) {
            config.addMapper(mapper);
        }
        session = new SqlSessionFactoryBuilder().build(config).openSession(true);
        bindings = session.getMapper(AgentImBindingMapper.class);
        tasks = session.getMapper(AgentImTaskMapper.class);
        permissionUsers = session.getMapper(ImPermissionUserMapper.class);
    }

    @AfterEach
    void close() throws Exception {
        session.close();
        keepAlive.close();
    }

    @Test
    void reactivateBringsAnInvalidOrRemovedBindingBackWithANewIdentityAndNoRuntimeState() {
        AgentImBindingEntity broken = binding("agent-1", "agt-1", T1);
        bindings.insert(broken);
        bindings.markOnline(broken.getId(), T2);
        bindings.scheduleNextPoll(broken.getId(), T3);
        bindings.markTokenInvalid(broken.getId(), T2);

        assertEquals(1, bindings.reactivate(broken.getId(), "agt-9", "九号分身", "http://platform.test/agent/v1", "mcp:v1:new",
                RUN_MODE_SERVER, 1L, T3));

        AgentImBindingEntity revived = bindings.findById(broken.getId());
        assertEquals(STATUS_ACTIVE, revived.getStatus());
        assertEquals("agt-9", revived.getImAgentId(), "换成了新的分身编号");
        assertEquals("九号分身", revived.getImAgentName());
        assertEquals("http://platform.test/agent/v1", revived.getImGateway());
        assertEquals("mcp:v1:new", revived.getImTokenEncrypted(), "密钥换成了新的密文");
        assertEquals(Boolean.FALSE, revived.getImOnline(), "心跳状态清零");
        assertNull(revived.getLastHeartbeatAt());
        assertNull(revived.getNextPollAt(), "下一轮就拉任务");
        assertEquals(2L, revived.getVersion());
        assertTrue(bindings.listConnectorBindings().stream().anyMatch(row -> row.getId().equals(broken.getId())), "连接器重新接手");

        // 版本不对改不到；新编号被别的绑定行占着时由唯一索引挡住
        assertEquals(0, bindings.reactivate(broken.getId(), "agt-9", "x", "http://platform.test", "mcp:v1:new", RUN_MODE_SERVER, 1L, T3));
        bindings.insert(binding("agent-2", "agt-2", T1));
        Exception taken = assertThrows(Exception.class, () -> bindings.reactivate(broken.getId(), "agt-2", "x", "http://platform.test",
                "mcp:v1:new", RUN_MODE_SERVER, 2L, T3));
        assertTrue(hasDuplicateKey(taken), "分身编号仍受唯一索引约束：" + taken);
    }

    @Test
    void offlineSweepOnlyTouchesActiveBindingsWhoseLastHeartbeatIsTooOld() {
        AgentImBindingEntity stale = binding("agent-1", "agt-1", T1);
        AgentImBindingEntity fresh = binding("agent-2", "agt-2", T1);
        AgentImBindingEntity neverBeat = binding("agent-3", "agt-3", T1);
        AgentImBindingEntity removed = binding("agent-4", "agt-4", T1);
        for (AgentImBindingEntity row : List.of(stale, fresh, neverBeat, removed)) bindings.insert(row);
        bindings.markOnline(stale.getId(), T1);
        bindings.markOnline(fresh.getId(), T3);
        bindings.markOnline(removed.getId(), T3);
        bindings.markRemoved(removed.getId(), T3);
        jdbc.update("UPDATE pm_agent_integration_binding SET platform_online=1 WHERE id=?", neverBeat.getId());

        bindings.markOfflineBefore(T2);

        assertFalse(bindings.findById(stale.getId()).getImOnline(), "最近一次心跳太早：离线");
        assertFalse(bindings.findById(neverBeat.getId()).getImOnline(), "标着在线却从没心跳成功过：离线");
        assertTrue(bindings.findById(fresh.getId()).getImOnline(), "45 秒内有心跳：保持在线");
        assertEquals(Boolean.FALSE, bindings.findById(removed.getId()).getImOnline());
    }

    @Test
    void tasksExpireOnlyBeforeATurnWasStartedAndAbandonClosesEverythingNotYetReported() {
        AgentImBindingEntity binding = binding("agent-1", "agt-1", T1);
        bindings.insert(binding);
        Long received = insertTask(binding.getId(), "tsk-received", STATUS_RECEIVED, T1);
        Long accepted = insertTask(binding.getId(), "tsk-accepted", STATUS_ACCEPTED, T1);
        Long queued = insertTask(binding.getId(), "tsk-queued", STATUS_QUEUED, T1);
        jdbc.update("UPDATE pm_agent_integration_task SET platform_accept_before=? WHERE id=?", T1.plusSeconds(30), received);
        jdbc.update("UPDATE pm_agent_integration_task SET platform_accept_before=? WHERE id=?", T1.plusSeconds(30), accepted);
        jdbc.update("UPDATE pm_agent_integration_task SET platform_accept_before=? WHERE id=?", T3.plusMinutes(4), queued);
        session.clearCache();

        // 平台的接单窗口已过、还没接单的
        assertEquals(List.of("tsk-received"), tasks.listReceivedPastAcceptWindow(T2).stream()
                .map(AgentImTaskEntity::getImTaskId).toList(), "只看还停在「已收到」的，窗口没过的不算");
        assertEquals(List.of(), tasks.listReceivedPastAcceptWindow(T1).stream()
                .map(AgentImTaskEntity::getImTaskId).toList());
        assertEquals(1, tasks.expire(received, "ACCEPT_EXPIRED", "too late", T2));
        AgentImTaskEntity expired = tasks.findById(received);
        assertEquals(STATUS_EXPIRED, expired.getStatus());
        assertEquals("ACCEPT_EXPIRED", expired.getFailureCode());
        assertEquals(T2, expired.getCompletedAt());
        assertNull(expired.getAcceptedAt(), "它没有运行过");
        assertEquals(0, tasks.expire(received, "ACCEPT_EXPIRED", "again", T2), "只生效一次");
        assertEquals(1, tasks.expire(accepted, "ACCEPT_EXPIRED", "too late", T2), "已接单但没发起的也可以过期");
        assertEquals(0, tasks.expire(queued, "ACCEPT_EXPIRED", "too late", T2), "已发起轮次的由收口处理");

        // 在途：已接单、已发起
        session.clearCache();
        assertEquals(List.of("tsk-queued"), tasks.listInFlightByBinding(binding.getId()).stream()
                .map(AgentImTaskEntity::getImTaskId).toList(), "前面已经过期的不算在途");
        Long running = insertTask(binding.getId(), "tsk-running", STATUS_ACCEPTED, T1);
        assertEquals(List.of("tsk-queued", "tsk-running"), tasks.listInFlightByBinding(binding.getId()).stream()
                .map(AgentImTaskEntity::getImTaskId).toList());

        // 放弃：所有还没交回的收口为失败，原本失败的保留原因
        insertTask(binding.getId(), "tsk-completed", STATUS_COMPLETED, T1);
        Long failed = insertTask(binding.getId(), "tsk-failed", STATUS_FAILED, T1);
        jdbc.update("UPDATE pm_agent_integration_task SET failure_code='AGENT_FAILED' WHERE id=?", failed);
        session.clearCache();
        insertTask(binding.getId(), "tsk-expired", STATUS_EXPIRED, T1);
        insertTask(binding.getId(), "tsk-report-failed", STATUS_REPORT_FAILED, T1);
        insertTask(binding.getId(), "tsk-rejected", STATUS_REJECTED, T1);
        insertTask(binding.getId(), "tsk-reported", STATUS_REPORTED, T1);
        Long untouched = insertTask(binding.getId(), "tsk-waiting", STATUS_RECEIVED, T1);

        // 换一个绑定，它的任务不受影响
        AgentImBindingEntity other = binding("agent-2", "agt-2", T1);
        bindings.insert(other);
        Long foreign = insertTask(other.getId(), "tsk-foreign", STATUS_ACCEPTED, T1);

        assertEquals(8, tasks.abandonByBinding(binding.getId(), "AGENT_REMOVED", "分身已删除", T3),
                "已过期 2、已接单 2、已发起 1、已结束未交回 3");

        for (Long id : List.of(received, accepted, queued, running, failed)) {
            assertEquals(STATUS_FAILED, tasks.findById(id).getStatus(), "任务 " + id + " 收口为失败");
            assertEquals(T3, tasks.findById(id).getCompletedAt());
        }
        assertEquals("AGENT_REMOVED", tasks.findById(queued).getFailureCode());
        assertEquals("分身已删除", tasks.findById(queued).getFailureMessage());
        assertEquals("AGENT_REMOVED", tasks.findById(received).getFailureCode(), "过期了却还没交回的也一并收口");
        assertEquals("AGENT_REMOVED", tasks.findById(failed).getFailureCode(), "轮次跑失败了的也换成这个码：对账不再把它当成待交回的");
        for (String imTaskId : List.of("tsk-completed", "tsk-expired", "tsk-report-failed")) {
            assertEquals(STATUS_FAILED, tasks.findByImTaskId(imTaskId).getStatus(), imTaskId + "：已结束却没交回的收口为失败");
        }
        assertEquals(STATUS_REJECTED, tasks.findByImTaskId("tsk-rejected").getStatus(), "已向接入平台报过失败的不动");
        assertEquals(STATUS_REPORTED, tasks.findByImTaskId("tsk-reported").getStatus(), "已交回的不动");
        assertEquals(STATUS_RECEIVED, tasks.findById(untouched).getStatus(), "还没接单的不动");
        assertEquals(STATUS_ACCEPTED, tasks.findById(foreign).getStatus(), "别的绑定的任务不动");
        assertEquals(0, tasks.abandonByBinding(binding.getId(), "AGENT_REMOVED", "again", T3), "再放弃一次没有可收口的");
    }

    @Test
    void permissionHoldersAreActiveUsersOfEnabledRolesAndHonorDisabledParents() {
        jdbc.update("INSERT INTO sys_user (user_name, display_name, status, deleted) VALUES "
                + "('admin', '管理员', 'ACTIVE', 0), ('ops', '运维', 'ACTIVE', 0), ('ex', '离职', 'DISABLED', 0), "
                + "('other', '别人', 'ACTIVE', 0), ('off', '停用角色', 'ACTIVE', 0)");
        jdbc.update("INSERT INTO sys_role (id, role_code, role_name, role_type, enabled, built_in) VALUES "
                + "(90, 'IM_OPS', 'IM 运维', 'CUSTOM', 1, 0), (91, 'IM_OFF', '停用的角色', 'CUSTOM', 0, 0), (92, 'PLAIN', '普通', 'CUSTOM', 1, 0)");
        jdbc.update("INSERT INTO sys_role_permission (role_id, permission_code) VALUES (90, 'agent:integration:manage'), (91, 'agent:integration:manage')");
        jdbc.update("INSERT INTO sys_user_role (user_id, role_id) "
                + "SELECT u.id, r.id FROM sys_user u JOIN sys_role r ON r.role_code IN ('SUPER_ADMIN') WHERE u.user_name = 'admin'");
        for (String pair : List.of("ops:90", "ex:90", "other:92", "off:91")) {
            String[] userAndRole = pair.split(":");
            jdbc.update("INSERT INTO sys_user_role (user_id, role_id) SELECT id, " + userAndRole[1] + " FROM sys_user WHERE user_name = ?",
                    userAndRole[0]);
        }

        assertEquals(List.of("admin", "ops"), permissionUsers.listActiveUserNamesWithPermission("agent:integration:manage"),
                "账号要启用、角色要启用、确实授了这个权限");
        assertEquals(List.of(), permissionUsers.listActiveUserNamesWithPermission("no-such:permission"));

        // 上级目录「Agent团队」停用等于下级全部停用（直接改库后要清掉 MyBatis 的一级缓存）
        jdbc.update("UPDATE sys_permission SET enabled = 0 WHERE permission_code = 'agent-team:view'");
        session.clearCache();
        assertEquals(List.of(), permissionUsers.listActiveUserNamesWithPermission("agent:integration:manage"));
    }

    private static AgentImBindingEntity binding(String agentId, String imAgentId, LocalDateTime at) {
        AgentImBindingEntity entity = new AgentImBindingEntity();
        entity.setAgentId(agentId);
        entity.setImAgentId(imAgentId);
        entity.setImAgentName(imAgentId + "名");
        entity.setImGateway("http://platform.test/agent/v1");
        entity.setImTokenEncrypted("mcp:v1:cipher");
        entity.setRunMode(RUN_MODE_SERVER);
        entity.setStatus(STATUS_ACTIVE);
        entity.setImOnline(false);
        entity.setCreatedBy("tester");
        entity.setCreatedAt(at);
        entity.setUpdatedAt(at);
        entity.setVersion(0L);
        return entity;
    }

    private Long insertTask(Long bindingId, String imTaskId, String status, LocalDateTime at) {
        AgentImTaskEntity entity = new AgentImTaskEntity();
        entity.setBindingId(bindingId);
        entity.setImTaskId(imTaskId);
        entity.setImGroupId("grp_workhub");
        entity.setStatus(status);
        entity.setReportAttempts(0);
        entity.setCreatedAt(at);
        entity.setUpdatedAt(at);
        tasks.insert(entity);
        return entity.getId();
    }

    /** 原生 MyBatis 把唯一索引冲突包成 PersistenceException，一路找下去要能看到重复键的信息。 */
    private static boolean hasDuplicateKey(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            String text = (cause.getClass().getSimpleName() + " " + cause.getMessage()).toUpperCase(Locale.ROOT);
            if (text.contains("23505") || text.contains("DUPLICATE") || text.contains("1062")) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }
}
