package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.dao.im.ImAgentIntegrationSchema;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentSubordinateRequest;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.service.system.PermissionTestSchema;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static cn.aslight.workhub.model.agent.AgentConversationEntity.AGENT_TASK;
import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-f28567e3 T-06 回归：平台任务的准入装上以后，组织任务（REQ-2f35ccc2）按组织关系准入的那条路径不变。
 * 基座里组织任务是真实实现，这里把平台任务表和它的 Mapper 一并装上，两边同时在场。
 */
class AgentImTurnOrgRegressionTest extends AgentOrgTestBase {
    /** 一期迁移（已执行过，文件不改）：这里的平台任务表从它建出来，再走改名迁移。 */
    private static final String PHASE_ONE_MIGRATION =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261224_093500__im_agent_integration.sql";
    private AgentImTaskMapper imTasks;

    @BeforeEach
    void imTasks() throws Exception {
        PermissionTestSchema.statements(PHASE_ONE_MIGRATION).stream()
                .filter(statement -> statement.startsWith("CREATE TABLE IF NOT EXISTS pm_agent_im_task"))
                .forEach(jdbc::execute);
        ImAgentIntegrationSchema.applyNamingMigrationFor(jdbc, "pm_agent_im_task");
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentImTaskMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(jdbc.getDataSource());
        factory.setConfiguration(configuration);
        imTasks = new SqlSessionTemplate(factory.getObject()).getMapper(AgentImTaskMapper.class);
        ReflectionTestUtils.setField(access, "imTasks", imTasks);
    }

    /** ORG_TASK：上级派给下属的任务，发起人不是目标员工的归属人，照旧按组织关系准入，并且照旧要求 agent:task:operate。 */
    @Test
    void orgTasksAreStillAdmittedByRelationAndStillRequireTaskOperate() {
        var lead = agent("巡检负责人", "alice", List.of());
        var worker = agent("保费巡检员", "bob", List.of(test, prod));
        clock.advance(1);
        organization.addSubordinate(lead.id(), new AgentSubordinateRequest(worker.id(), null, null), "admin");
        var leadTurn = useToken(startTurn(lead, "alice"));

        var taskId = orgTasks.assignForChatTurn(worker.id(), "BL000012", "TEST", "复查昨夜对账差异", "复查对账差异", 30, null)
                .get("taskId").toString();
        var run = mapper.findRun(task(taskId).runId());
        assertEquals("QUEUED", run.status());
        assertEquals("alice", run.requestedBy());
        assertEquals(AgentConversationEntity.ORG_TASK, mapper.findConversation(run.conversationId()).source());
        // alice 不是 worker 的归属人（归属人是 bob），也没有 agent:manage：放行靠的是组织关系
        assertEquals("bob", mapper.findAgent(worker.id()).ownerName());
        assertDoesNotThrow(() -> access.requireRunAuthorization(store.context(run)));
        // 组织任务的轮次仍要求发起人持 agent:task:operate，平台任务的那条放宽没有外溢到别的来源
        grants.put(2L, List.of("agent:view", "agent:task:view"));
        assertEquals("缺少权限: agent:task:operate", assertThrows(AccessDeniedException.class,
                () -> access.requireRunAuthorization(store.context(run))).getMessage());
        grants.put(2L, USER_GRANTS);
        // 派发方的轮次（人工会话）也照旧
        assertDoesNotThrow(() -> access.requireRunAuthorization(store.context(mapper.findRun(leadTurn.id()))));
    }

    /** AGENT_TASK 来源不会借组织任务或普通系统发起的路：即使有一条真实的平台任务，也只能经 startImTurn 发起。 */
    @Test
    void imTaskSourceIsOnlyAdmittedThroughItsOwnTask() {
        var worker = agent("保费巡检员", "bob", List.of(test, prod));
        var rejected = "平台任务的会话只能由对应的平台任务发起轮次";
        assertEquals(rejected, assertThrows(AccessDeniedException.class, () -> conversations.startPatrolTurn(worker.id(),
                AGENT_TASK, "im_none", "群", "内容", "carol", test)).getMessage());
        assertEquals(rejected, assertThrows(AccessDeniedException.class, () -> conversations.startPatrolTurn(worker.id(),
                AGENT_TASK, "im_none", "群", "内容", "carol", null)).getMessage());
        assertEquals(rejected, assertThrows(AccessDeniedException.class, () -> conversations.startSystemTurn(worker.id(),
                AGENT_TASK, "im_none", "群", "内容", "bob")).getMessage(), "归属人自己也不能凭空造一个 AGENT_TASK 会话");

        // 真有一条已接单的平台任务：任务还没登记会话，普通系统发起照样不认
        var task = new AgentImTaskEntity();
        task.setBindingId(1L);
        task.setImTaskId("im_org");
        task.setRequesterUsername("carol");
        task.setStatus(AgentImTaskEntity.STATUS_ACCEPTED);
        task.setReportAttempts(0);
        task.setCreatedAt(utc());
        task.setUpdatedAt(utc());
        imTasks.insert(task);
        assertEquals(rejected, assertThrows(AccessDeniedException.class, () -> conversations.startSystemTurn(worker.id(),
                AGENT_TASK, "im_org", "群", "内容", "carol")).getMessage());
        assertEquals(rejected, assertThrows(AccessDeniedException.class, () -> conversations.startSystemTurn(worker.id(),
                AGENT_TASK, "im_org", "群", "内容", "bob")).getMessage());
        assertEquals(0L, mapper.countRunsByAgent(worker.id()));
        assertEquals(0L, mapper.countConversationsByAgent(worker.id()), "被拒绝的发起不留会话");
        assertNull(imTasks.findByImTaskId("im_org").getConversationId());
    }
}
