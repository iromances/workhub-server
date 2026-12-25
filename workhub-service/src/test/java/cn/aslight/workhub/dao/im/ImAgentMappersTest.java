package cn.aslight.workhub.dao.im;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.im.AgentImBindingEntity;
import cn.aslight.workhub.model.im.AgentImGroupSettingEntity;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.model.im.ImIdentityEntity;
import cn.aslight.workhub.model.system.UserIdentity;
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
import static cn.aslight.workhub.model.im.AgentImBindingEntity.STATUS_TOKEN_INVALID;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_ACCEPTED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_COMPLETED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_RECEIVED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_REPORTED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_REPORT_FAILED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-f28567e3 T-01：一期迁移建出的表上的四个 Mapper，以及 AgentMapper、UserMapper 新增的方法。
 * 用真实迁移在 H2（MODE=MySQL）上建表，核对状态流转的前置条件、乐观锁、唯一索引和查询范围。
 */
class ImAgentMappersTest {
    private static final LocalDateTime T1 = LocalDateTime.of(2026, 12, 24, 9, 0, 0);
    private static final LocalDateTime T2 = LocalDateTime.of(2026, 12, 24, 9, 0, 2);
    private static final LocalDateTime T3 = LocalDateTime.of(2026, 12, 24, 9, 0, 5);
    private static final LocalDateTime T4 = LocalDateTime.of(2026, 12, 24, 10, 0, 0);

    private Connection keepAlive;
    private SqlSession session;
    private JdbcTemplate jdbc;
    private AgentImBindingMapper bindings;
    private AgentImTaskMapper tasks;
    private AgentImGroupSettingMapper groupSettings;
    private ImIdentityMapper identities;
    private AgentMapper agents;
    private UserMapper users;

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
        for (Class<?> mapper : List.of(AgentImBindingMapper.class, AgentImTaskMapper.class, AgentImGroupSettingMapper.class,
                ImIdentityMapper.class, AgentMapper.class, UserMapper.class)) {
            config.addMapper(mapper);
        }
        session = new SqlSessionFactoryBuilder().build(config).openSession(true);
        bindings = session.getMapper(AgentImBindingMapper.class);
        tasks = session.getMapper(AgentImTaskMapper.class);
        groupSettings = session.getMapper(AgentImGroupSettingMapper.class);
        identities = session.getMapper(ImIdentityMapper.class);
        agents = session.getMapper(AgentMapper.class);
        users = session.getMapper(UserMapper.class);
    }

    @AfterEach
    void close() throws Exception {
        session.close();
        keepAlive.close();
    }

    @Test
    void bindingIsUniqueOnBothSidesLockedByVersionAndMovesBetweenStates() {
        AgentImBindingEntity binding = binding("agent-1", "agt-1", RUN_MODE_SERVER, T1);
        bindings.insert(binding);
        assertNotNull(binding.getId(), "插入后回填自增主键");

        AgentImBindingEntity loaded = bindings.findByAgentId("agent-1");
        assertEquals(binding.getId(), loaded.getId());
        assertEquals("agt-1", loaded.getImAgentId());
        assertEquals("mcp:v1:cipher", loaded.getImTokenEncrypted());
        assertEquals(STATUS_ACTIVE, loaded.getStatus());
        assertEquals(Boolean.FALSE, loaded.getImOnline());
        assertEquals(0L, loaded.getVersion());
        assertEquals(binding.getId(), bindings.findByImAgentId("agt-1").getId());
        assertEquals(binding.getId(), bindings.findById(binding.getId()).getId());
        assertEquals(binding.getId(), bindings.lockById(binding.getId()).getId());
        assertNull(bindings.findById(99L));

        assertDuplicate(() -> bindings.insert(binding("agent-1", "agt-9", RUN_MODE_SERVER, T2)), "agent_id 唯一");
        assertDuplicate(() -> bindings.insert(binding("agent-9", "agt-1", RUN_MODE_SERVER, T2)), "platform_agent_id 唯一");

        // 乐观锁：版本不对改不到；改对了版本加一
        loaded.setImAgentName("石浩分身");
        loaded.setUpdatedAt(T2);
        loaded.setVersion(9L);
        assertEquals(0, bindings.update(loaded));
        loaded.setVersion(0L);
        assertEquals(1, bindings.update(loaded));
        AgentImBindingEntity renamed = bindings.findByAgentId("agent-1");
        assertEquals("石浩分身", renamed.getImAgentName());
        assertEquals(1L, renamed.getVersion());

        // 运行字段：不带版本，也不动 version
        assertEquals(1, bindings.markOnline(binding.getId(), T2));
        assertEquals(1, bindings.scheduleNextPoll(binding.getId(), T3));
        AgentImBindingEntity beat = bindings.findById(binding.getId());
        assertEquals(Boolean.TRUE, beat.getImOnline());
        assertEquals(T2, beat.getLastHeartbeatAt());
        assertEquals(T3, beat.getNextPollAt());
        assertEquals(1L, beat.getVersion());
        assertEquals(1, bindings.markOffline(binding.getId()));
        assertEquals(0, bindings.markOffline(binding.getId()), "已离线时不重复写");

        // 连接器拿启用中的绑定，按 id 排（运行方式现在只有 SERVER，查询里的 run_mode='SERVER' 只是多留的一道条件）；密钥失效的不再心跳
        AgentImBindingEntity second = binding("agent-2", "agt-2", RUN_MODE_SERVER, T2);
        bindings.insert(second);
        AgentImBindingEntity broken = binding("agent-3", "agt-3", RUN_MODE_SERVER, T3);
        bindings.insert(broken);
        assertEquals(List.of(binding.getId(), second.getId(), broken.getId()), bindingIds(bindings.listConnectorBindings()));
        assertEquals(1, bindings.markTokenInvalid(broken.getId(), T3), "密钥失效只在启用时生效一次");
        assertEquals(0, bindings.markTokenInvalid(broken.getId(), T3));
        AgentImBindingEntity invalid = bindings.findById(broken.getId());
        assertEquals(STATUS_TOKEN_INVALID, invalid.getStatus());
        assertEquals(Boolean.FALSE, invalid.getImOnline());
        assertEquals(1L, invalid.getVersion());
        assertEquals(0, bindings.markOnline(broken.getId(), T3), "心跳只对仍启用的绑定生效");
        assertEquals(List.of(binding.getId(), second.getId()), bindingIds(bindings.listConnectorBindings()));
        assertEquals(List.of("agt-3", "agt-2", "agt-1"),
                bindings.findAll().stream().map(AgentImBindingEntity::getImAgentId).toList(), "全部绑定，新的在前");

        assertEquals(1, bindings.markRemoved(binding.getId(), T4));
        assertEquals(0, bindings.markRemoved(binding.getId(), T4), "已删除不重复生效");
        assertEquals(STATUS_REMOVED, bindings.findByAgentId("agent-1").getStatus());
        assertEquals(1, bindings.markRemoved(broken.getId(), T4), "密钥失效的也可以被删除");
    }

    @Test
    void taskPassesEachStateOnceAndRejectsDuplicates() {
        AgentImBindingEntity binding = binding("agent-1", "agt-1", RUN_MODE_SERVER, T1);
        bindings.insert(binding);
        AgentImTaskEntity task = task(binding.getId(), "tsk-1", T1);
        tasks.insert(task);
        assertNotNull(task.getId());
        assertDuplicate(() -> tasks.insert(task(binding.getId(), "tsk-1", T2)), "platform_task_id 唯一：一个任务只处理一次");
        assertEquals(task.getId(), tasks.findByImTaskId("tsk-1").getId());
        assertEquals("tsk-1", tasks.lockById(task.getId()).getImTaskId());
        assertNull(tasks.findById(99L));

        assertEquals(1, tasks.bindRequester(task.getId(), "shihao"));
        assertEquals("shihao", tasks.findById(task.getId()).getRequesterUsername());

        assertEquals(1, tasks.markAccepted(task.getId(), T4, T2));
        assertEquals(0, tasks.markAccepted(task.getId(), T4, T2), "只接单一次");
        AgentImTaskEntity accepted = tasks.findById(task.getId());
        assertEquals(STATUS_ACCEPTED, accepted.getStatus());
        assertEquals(T4, accepted.getImDeadlineAt());
        assertEquals(T2, accepted.getAcceptedAt());

        assertEquals(1, tasks.markQueued(task.getId(), "conv-1", "run-1", "new-provider/glm-5.3-flash", T2));
        assertEquals(0, tasks.markQueued(task.getId(), "conv-2", "run-2", "m", T3), "只发起一轮：改不到就不该再发起");
        assertEquals("tsk-1", tasks.findByRunId("run-1").getImTaskId());
        AgentImTaskEntity queued = tasks.findById(task.getId());
        assertEquals("QUEUED", queued.getStatus());
        assertEquals("conv-1", queued.getConversationId());
        assertEquals("new-provider/glm-5.3-flash", queued.getModelUsed());

        assertEquals(1, tasks.finish(task.getId(), STATUS_COMPLETED, T3, null, null, T3));
        assertEquals(0, tasks.finish(task.getId(), STATUS_COMPLETED, T3, null, null, T3), "只收口一次");
        assertEquals(1, tasks.markReported(task.getId(), T3));
        assertEquals(0, tasks.markReported(task.getId(), T3), "已交回不再变");
        AgentImTaskEntity reported = tasks.findById(task.getId());
        assertEquals(STATUS_REPORTED, reported.getStatus());
        assertEquals(T3, reported.getCompletedAt());
    }

    @Test
    void reportFailureIsRetriedUntilReportedAndRejectionAndDuplicateOnlyApplyEarly() {
        AgentImBindingEntity binding = binding("agent-1", "agt-1", RUN_MODE_SERVER, T1);
        bindings.insert(binding);

        // 交回失败：留在交回失败，重试次数累加；交回成功后不再变
        AgentImTaskEntity failing = task(binding.getId(), "tsk-1", T1);
        tasks.insert(failing);
        tasks.markAccepted(failing.getId(), T4, T1);
        assertEquals(0, tasks.markReportFailed(failing.getId(), T1), "还没发起轮次不能交回");
        tasks.markQueued(failing.getId(), "conv-1", "run-1", "m", T1);
        assertEquals(0, tasks.markReportFailed(failing.getId(), T1), "轮次没结束不能交回");
        tasks.finish(failing.getId(), STATUS_COMPLETED, T2, null, null, T2);
        assertEquals(1, tasks.markReportFailed(failing.getId(), T2));
        assertEquals(1, tasks.markReportFailed(failing.getId(), T3));
        AgentImTaskEntity twice = tasks.findById(failing.getId());
        assertEquals(STATUS_REPORT_FAILED, twice.getStatus());
        assertEquals(2, twice.getReportAttempts());
        assertEquals(1, tasks.listByStatus(STATUS_REPORT_FAILED, 10).size());
        assertEquals(1, tasks.markReported(failing.getId(), T3));
        assertEquals(0, tasks.markReported(failing.getId(), T3), "已交回不再变");
        assertEquals(0, tasks.markReportFailed(failing.getId(), T3));

        // 发起人没对应上：没接单就拒绝，或先接单再拒绝，都只生效一次；已拒绝的不再接单
        AgentImTaskEntity early = task(binding.getId(), "tsk-2", T2);
        tasks.insert(early);
        assertEquals(1, tasks.markRejected(early.getId(), "SENDER_UNMAPPED", "你的平台账号（lisi）还没有对应 WorkHub 账号", T2));
        assertEquals(0, tasks.markRejected(early.getId(), "x", "y", T3));
        assertEquals(0, tasks.markAccepted(early.getId(), T4, T3));
        assertNull(tasks.findById(early.getId()).getCompletedAt(), "没有运行过，不写 completed_at");
        AgentImTaskEntity late = task(binding.getId(), "tsk-3", T2);
        tasks.insert(late);
        tasks.markAccepted(late.getId(), T4, T2);
        assertEquals(1, tasks.markRejected(late.getId(), "FORBIDDEN", "无权限", T3));
        AgentImTaskEntity running = task(binding.getId(), "tsk-4", T2);
        tasks.insert(running);
        tasks.markAccepted(running.getId(), T4, T2);
        tasks.markQueued(running.getId(), "conv-4", "run-4", "m", T2);
        assertEquals(0, tasks.markRejected(running.getId(), "x", "y", T3), "已发起轮次的不能再拒绝");

        // 别的实例已处理：只对还没接单的本方记录生效
        AgentImTaskEntity duplicate = task(binding.getId(), "tsk-5", T3);
        tasks.insert(duplicate);
        assertEquals(1, tasks.markDuplicate(duplicate.getId(), T3));
        assertEquals(0, tasks.markDuplicate(duplicate.getId(), T3));
        assertEquals(0, tasks.markAccepted(duplicate.getId(), T4, T3));
    }

    @Test
    void taskQueriesScopeByAgentStatusAndReconciliation() {
        AgentImBindingEntity mine = binding("agent-1", "agt-1", RUN_MODE_SERVER, T1);
        bindings.insert(mine);
        AgentImBindingEntity other = binding("agent-2", "agt-2", RUN_MODE_SERVER, T1);
        bindings.insert(other);
        for (int index = 1; index <= 4; index++) {
            AgentImTaskEntity task = task(mine.getId(), "tsk-" + index, T1.plusSeconds(index));
            tasks.insert(task);
            tasks.markAccepted(task.getId(), T4, T1.plusSeconds(index));
        }
        tasks.insert(task(other.getId(), "tsk-9", T2));

        // 员工维度的任务列表：只看这个绑定的，新的在前，带分页
        assertEquals(List.of("tsk-4", "tsk-3", "tsk-2", "tsk-1"), taskIds(tasks.listByAgentId("agent-1", 0, 10)));
        assertEquals(List.of("tsk-4", "tsk-3"), taskIds(tasks.listByAgentId("agent-1", 0, 2)));
        assertEquals(4, tasks.countByAgentId("agent-1"));
        assertEquals(1, tasks.countByAgentId("agent-2"));
        assertEquals(0, tasks.countByAgentId("agent-none"));

        // 对账：接单后过了给定时间还没发起轮次的
        assertEquals(4, tasks.countByStatus(STATUS_ACCEPTED));
        assertEquals(List.of("tsk-1", "tsk-2", "tsk-3"), taskIds(tasks.listAcceptedBefore(T1.plusSeconds(3))));
        assertEquals(List.of(), tasks.listAcceptedBefore(T1), "都还没超时");

        // 对账：已发起、轮次已经结束却还没收口的（轮次终态 COMPLETED、FAILED、CANCELLED）
        jdbc.update("INSERT INTO pm_agent_run (id, agent_id, status) VALUES ('run-1', 'agent-1', 'COMPLETED'), ('run-2', 'agent-1', 'RUNNING')");
        for (String id : List.of("tsk-1", "tsk-2", "tsk-3")) {
            tasks.markQueued(tasks.findByImTaskId(id).getId(), "conv-" + id, id.equals("tsk-1") ? "run-1" : "run-2", "m", T3);
        }
        assertEquals(List.of("tsk-1"), taskIds(tasks.listQueuedWithFinishedRuns()));
        assertEquals(1, tasks.countByStatus(STATUS_ACCEPTED));
    }

    @Test
    void groupSettingIsOneRowPerBindingAndGroupAndOverwrittenByUpsert() {
        groupSettings.upsert(setting(1L, "grp-1", "new-provider/glm-5.4", "high", "shihao", T1));
        AgentImGroupSettingEntity loaded = groupSettings.findByBindingAndGroup(1L, "grp-1");
        assertNotNull(loaded.getId());
        assertEquals("new-provider/glm-5.4", loaded.getModel());
        assertEquals("high", loaded.getReasoningLevel());
        assertEquals(T1, loaded.getUpdatedAt());

        groupSettings.upsert(setting(1L, "grp-1", "new-provider/glm-5.3-flash", null, "shihao", T2));
        assertEquals(1, count("pm_agent_integration_group_setting"), "同一个绑定在同一个群只有一行");
        AgentImGroupSettingEntity switched = groupSettings.findByBindingAndGroup(1L, "grp-1");
        assertEquals(loaded.getId(), switched.getId());
        assertEquals("new-provider/glm-5.3-flash", switched.getModel());
        assertNull(switched.getReasoningLevel());
        assertEquals(T2, switched.getUpdatedAt());

        groupSettings.upsert(setting(1L, "grp-2", "m", null, "shihao", T3));
        groupSettings.upsert(setting(2L, "grp-1", "other", null, "lisi", T3));
        assertNull(groupSettings.findByBindingAndGroup(1L, "grp-none"));
        assertEquals(List.of("grp-2", "grp-1"),
                groupSettings.listByBinding(1L).stream().map(AgentImGroupSettingEntity::getImGroupId).toList(), "最近改过的在前");
        assertEquals(3, count("pm_agent_integration_group_setting"), "两个绑定、三个群各一行");
        assertEquals(2, groupSettings.deleteByBinding(1L));
        assertEquals(0, groupSettings.deleteByBinding(1L));
        assertEquals(1, count("pm_agent_integration_group_setting"));
    }

    @Test
    void identityMapsBothWaysOnce() {
        ImIdentityEntity identity = identity("shihao", "石浩", "zhangsan", ImIdentityEntity.SOURCE_CREATE, "system", T1);
        identities.insert(identity);
        assertNotNull(identity.getId());
        assertDuplicate(() -> identities.insert(identity("shihao", "石浩", "lisi", "ADMIN", "admin", T2)), "platform_user_id 唯一");
        assertDuplicate(() -> identities.insert(identity("lisi", "李四", "zhangsan", "ADMIN", "admin", T2)), "一个账号只对应一个平台用户");

        identities.insert(identity("lisi", "李四", "lisi", ImIdentityEntity.SOURCE_ADMIN, "admin", T2));
        assertEquals("zhangsan", identities.findByImUserId("shihao").getUsername());
        assertEquals("shihao", identities.findByUsername("zhangsan").getImUserId());
        assertEquals(ImIdentityEntity.SOURCE_ADMIN, identities.findByUsername("lisi").getSource());
        assertNull(identities.findByImUserId("wangwu"));
        assertNull(identities.findByUsername("wangwu"));
        assertEquals(List.of("lisi", "shihao"), identities.findAll().stream().map(ImIdentityEntity::getImUserId).toList(), "最近建立的在前");

        assertEquals(1, identities.deleteByImUserId("shihao"));
        assertEquals(0, identities.deleteByImUserId("shihao"));
        assertNull(identities.findByUsername("zhangsan"));
    }

    @Test
    void agentImSharedIsOffByDefaultAndDoesNotTouchTheConfigVersion() {
        jdbc.update("INSERT INTO pm_agent_definition (id, name, configuration_json, enabled, owner_name, version, created_at, updated_at) VALUES "
                + "('agent-1', '甲', '{}', 1, 'alice', 3, '2026-12-01 00:00:00', '2026-12-01 00:00:00'), "
                + "('agent-2', '乙', '{}', 0, 'alice', 5, '2026-12-02 00:00:00', '2026-12-02 00:00:00'), "
                + "('agent-3', '丙', '{}', 1, 'bob', 7, '2026-12-03 00:00:00', '2026-12-03 00:00:00')");
        assertEquals(Boolean.FALSE, agents.findImShared("agent-1"), "存量员工默认不开放");
        assertNull(agents.findImShared("agent-none"));

        assertEquals(1, agents.updateImShared("agent-1", true, T2));
        assertEquals(1, agents.updateImShared("agent-2", true, T3));
        assertEquals(0, agents.updateImShared("agent-none", true, T3));
        assertEquals(Boolean.TRUE, agents.findImShared("agent-1"));
        assertEquals(Boolean.FALSE, agents.findImShared("agent-3"));

        // 清单只含已开放且启用的员工；这个标记不参与配置保存的乐观锁，version 不变
        assertEquals(List.of("agent-1"), agents.listSharedEnabledAgentIds());
        assertEquals(3L, jdbc.queryForObject("SELECT version FROM pm_agent_definition WHERE id = 'agent-1'", Long.class));
        assertEquals(T2, jdbc.queryForObject("SELECT updated_at FROM pm_agent_definition WHERE id = 'agent-1'", LocalDateTime.class));

        assertEquals(1, agents.updateImShared("agent-1", false, T4));
        assertEquals(List.of(), agents.listSharedEnabledAgentIds());
    }

    @Test
    void usersAreFoundByEnabledEmailIgnoringCaseAndByExactUserName() {
        jdbc.update("INSERT INTO sys_user (user_name, display_name, email, status, deleted) VALUES "
                + "('shihao', '石浩', 'ShiHao@Example.com', 'ACTIVE', 0), "
                + "('lisi', '李四', 'lisi@example.com', 'DISABLED', 0), "
                + "('wangwu', '王五', 'wangwu@example.com', 'ACTIVE', 1), "
                + "('dup2', '乙', 'SHARED@example.com', 'ACTIVE', 0), "
                + "('dup1', '甲', 'shared@example.com', 'ACTIVE', 0), "
                + "('noemail', '无邮箱', NULL, 'ACTIVE', 0)");
        UserIdentity shihao = new UserIdentity("shihao", "石浩", "ShiHao@Example.com");

        assertEquals(List.of(shihao), users.findActiveByEmail("shihao@example.com"), "邮箱忽略大小写");
        assertEquals(List.of(), users.findActiveByEmail(" shihao@example.com "), "不去首尾空白，由调用方先处理");
        assertEquals(List.of(), users.findActiveByEmail("lisi@example.com"), "停用的账号不算");
        assertEquals(List.of(), users.findActiveByEmail("wangwu@example.com"), "已删除的账号不算");
        assertEquals(List.of(), users.findActiveByEmail("nobody@example.com"));
        assertEquals(List.of(), users.findActiveByEmail(null));
        assertEquals(List.of("dup1", "dup2"), users.findActiveByEmail("shared@example.com").stream()
                .map(UserIdentity::userName).toList(), "邮箱不唯一时按账号名排序全部返回，由调用方判断是否唯一");

        assertEquals(shihao, users.findActiveByUserName("shihao"));
        assertEquals(new UserIdentity("noemail", "无邮箱", null), users.findActiveByUserName("noemail"));
        assertNull(users.findActiveByUserName("lisi"), "停用的账号不算");
        assertNull(users.findActiveByUserName("wangwu"), "已删除的账号不算");
        assertNull(users.findActiveByUserName("shihao "), "要完全相等");
    }

    private static AgentImBindingEntity binding(String agentId, String imAgentId, String runMode, LocalDateTime at) {
        AgentImBindingEntity entity = new AgentImBindingEntity();
        entity.setAgentId(agentId);
        entity.setImAgentId(imAgentId);
        entity.setImAgentName("分身" + imAgentId);
        entity.setImGateway("http://10.10.117.251:11010/agent/v1");
        entity.setImTokenEncrypted("mcp:v1:cipher");
        entity.setRunMode(runMode);
        entity.setStatus(STATUS_ACTIVE);
        entity.setImOnline(false);
        entity.setCreatedBy("system");
        entity.setCreatedAt(at);
        entity.setUpdatedAt(at);
        entity.setVersion(0L);
        return entity;
    }

    private static AgentImTaskEntity task(Long bindingId, String imTaskId, LocalDateTime at) {
        AgentImTaskEntity entity = new AgentImTaskEntity();
        entity.setBindingId(bindingId);
        entity.setImTaskId(imTaskId);
        entity.setImGroupId("grp-1");
        entity.setTriggerText("@分身 帮我查一下");
        entity.setSenderId("shihao");
        entity.setSenderDisplayName("石浩");
        entity.setStatus(STATUS_RECEIVED);
        entity.setImAcceptBefore(at.plusMinutes(5));
        entity.setReportAttempts(0);
        entity.setCreatedAt(at);
        entity.setUpdatedAt(at);
        return entity;
    }

    private static AgentImGroupSettingEntity setting(Long bindingId, String groupId, String model, String reasoningLevel,
                                                     String by, LocalDateTime at) {
        AgentImGroupSettingEntity entity = new AgentImGroupSettingEntity();
        entity.setBindingId(bindingId);
        entity.setImGroupId(groupId);
        entity.setModel(model);
        entity.setReasoningLevel(reasoningLevel);
        entity.setUpdatedBy(by);
        entity.setUpdatedAt(at);
        return entity;
    }

    private static ImIdentityEntity identity(String imUserId, String displayName, String username, String source,
                                             String by, LocalDateTime at) {
        ImIdentityEntity entity = new ImIdentityEntity();
        entity.setImUserId(imUserId);
        entity.setImDisplayName(displayName);
        entity.setUsername(username);
        entity.setSource(source);
        entity.setBoundBy(by);
        entity.setBoundAt(at);
        return entity;
    }

    private static List<Long> bindingIds(List<AgentImBindingEntity> rows) {
        return rows.stream().map(AgentImBindingEntity::getId).toList();
    }

    private static List<String> taskIds(List<AgentImTaskEntity> rows) {
        return rows.stream().map(AgentImTaskEntity::getImTaskId).toList();
    }

    private static void assertDuplicate(Runnable insert, String message) {
        Exception failure = assertThrows(Exception.class, insert::run, message);
        assertTrue(hasDuplicateKey(failure), message + "：" + failure);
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

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }
}
