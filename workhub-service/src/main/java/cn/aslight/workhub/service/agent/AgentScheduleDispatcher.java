package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentScheduleRequest;
import cn.aslight.workhub.service.ops.patrol.PatrolReconcileService;
import cn.aslight.workhub.service.ops.patrol.PatrolTaskService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.UUID;

/**
 * 员工定时的派发（REQ-c051a911）：到点时新开一个来源为 SCHEDULE 的会话，首条使用者消息 = 定时指令 + 上次定时执行时间（首次注明无基线），
 * 发起人是员工归属人。先推进“下次执行时间”再发起轮次：发起失败只记日志与审计，不在同一到期点反复重试。
 */
@Service
public class AgentScheduleDispatcher {
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.collaboration.PatrolPlans patrolPlans;
    /** REQ-8537152e：定时轮次记成巡检任务并附上应检清单与对账事实；延迟注入，未配置时不记。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private PatrolTaskService patrolTasks;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private PatrolReconcileService patrolReconcile;
    private static final Logger log = LoggerFactory.getLogger(AgentScheduleDispatcher.class);
    /** 定时指令后面附带的应检清单与对账事实的上限，给指令本身留位置（使用者消息上限 12000）。 */
    private static final int MAX_PATROL_TEXT = 4000;
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private final AgentMapper mapper;
    private final AgentConversationService conversations;
    private final ObjectMapper json;
    /** 认领到期点在类内调用（不经代理），事务边界用编程式事务保证，不能用 @Transactional。 */
    private final TransactionTemplate transaction;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public AgentScheduleDispatcher(AgentMapper mapper, AgentConversationService conversations, ObjectMapper json,
                                   TransactionTemplate transactionTemplate) {
        this(mapper, conversations, json, transactionTemplate, Clock.systemUTC());
    }

    AgentScheduleDispatcher(AgentMapper mapper, AgentConversationService conversations, ObjectMapper json,
                            TransactionTemplate transactionTemplate, Clock clock) {
        this.mapper = mapper;
        this.conversations = conversations;
        this.json = json;
        this.transaction = transactionTemplate;
        this.clock = clock;
    }

    /** 派发循环每轮调用：逐个处理到期的员工定时，单个失败不影响其余员工。 */
    public void dispatchDue() {
        for (String agentId : mapper.findDueScheduleAgentIds(now())) {
            try {
                dispatch(agentId);
            } catch (RuntimeException ex) {
                log.warn("Agent schedule was not dispatched. agentId={}, errorType={}, reason={}",
                        agentId, ex.getClass().getSimpleName(), ex.getMessage());
            }
        }
    }

    void dispatch(String agentId) {
        AgentDefinitionEntity agent = transaction.execute(status -> takeDue(agentId));
        if (agent == null) return;
        try {
            String scheduledAt = agent.nextRunAt().atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.of(agent.zoneId())).format(STAMP);
            String message = message(agent, scheduledAt);
            var turn = conversations.startSystemTurn(agentId, cn.aslight.workhub.model.agent.AgentConversationEntity.SCHEDULE, null,
                    "定时执行 " + scheduledAt, message + patrolText(agent, message.length()), agent.ownerName());
            recordPatrolTask(agent, turn.run().id());
        } catch (RuntimeException ex) {
            // 发起失败（如归属人权限变化）：下次执行时间已推进，不在同一到期点反复重试；留审计供排查。
            log.warn("Agent scheduled turn was not enqueued. agentId={}, errorType={}, reason={}",
                    agentId, ex.getClass().getSimpleName(), ex.getMessage());
            // 这个到期点没有真正执行，不算“上次执行”：下次成功发起仍以上次实际执行时间为基线，这段时间的数据不会被跳过。
            mapper.restoreScheduleBaseline(agentId, agent.scheduleVersion() + 1, agent.lastScheduledAt(), now());
            mapper.insertAudit(UUID.randomUUID().toString(), "AGENT", agentId, "SCHEDULE_TURN_FAILED", "scheduler",
                    json.writeValueAsString(Map.of("scheduledFor", String.valueOf(agent.nextRunAt()),
                            "reason", abbreviate(ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()))), now());
        }
    }

    /**
     * 认领一个到期点并推进下次执行时间：错过的触发点最多补一次（RUN_ONCE），或整个跳过（SKIP）；
     * 没有定时指令时只推进不发起。调用方拿到返回的员工即表示应发起一轮（nextRunAt 为本次计划时间，lastScheduledAt 为上次基线）。
     */
    /** 须在事务内调用（加锁读、审计与推进下次执行时间同一事务）。 */
    AgentDefinitionEntity takeDue(String agentId) {
        var agent = mapper.lockAgent(agentId);
        if (agent == null) return null;
        LocalDateTime now = now();
        if (!agent.enabled() || !agent.scheduleEnabled() || agent.nextRunAt() == null || agent.nextRunAt().isAfter(now)) return null;
        var schedule = new AgentScheduleRequest(agent.scheduleVersion(), agent.scheduleMode(), agent.cronExpression(),
                agent.zoneId(), agent.misfirePolicy(), agent.scheduleEnabled());
        LocalDateTime following = AgentSchedule.next(schedule, agent.nextRunAt().toInstant(ZoneOffset.UTC));
        boolean missedMultiple = !following.isAfter(now);
        boolean skipped = missedMultiple && "SKIP".equals(agent.misfirePolicy());
        boolean noInstruction = agent.scheduleInstruction() == null || agent.scheduleInstruction().isBlank();
        if (skipped || noInstruction) {
            mapper.insertAudit(UUID.randomUUID().toString(), "AGENT", agentId, skipped ? "MISFIRE_SKIPPED" : "SCHEDULE_NO_INSTRUCTION",
                    "scheduler", json.writeValueAsString(Map.of("scheduledFor", String.valueOf(agent.nextRunAt()))), now());
        }
        if (mapper.advanceSchedule(agentId, agent.scheduleVersion(), AgentSchedule.next(schedule, now.toInstant(ZoneOffset.UTC)), now, now) != 1) {
            throw new IllegalStateException("定时状态已变化，请重试");
        }
        if (patrolPlans != null && patrolPlans.claim(agent, skipped || noInstruction, now)) return null;
        return skipped || noInstruction ? null : agent;
    }

    /** 测试里注入巡检任务与对账服务。 */
    void wirePatrol(PatrolTaskService patrolTasks, PatrolReconcileService patrolReconcile) {
        this.patrolTasks = patrolTasks;
        this.patrolReconcile = patrolReconcile;
    }

    /**
     * 定时轮次正文后面附带的应检清单与对账事实（REQ-8537152e）：员工授权范围里每条业务线的应检清单，加上它作为巡检负责人时
     * 平台算好的对账结果。读取失败只记日志，不影响这次定时执行。
     */
    private String patrolText(AgentDefinitionEntity agent, int messageLength) {
        if (patrolTasks == null) return "";
        try {
            String text = patrolTasks.checklistText(agent.configurationJson());
            if (patrolReconcile != null) text += patrolReconcile.reconcileText(agent.id());
            int room = Math.min(MAX_PATROL_TEXT, Math.max(0, 11900 - messageLength));
            return text.length() <= room ? text : text.substring(0, room);
        } catch (RuntimeException ex) {
            log.warn("Patrol checklist was not appended to the scheduled turn. agentId={}, errorType={}, reason={}",
                    agent.id(), ex.getClass().getSimpleName(), ex.getMessage());
            return "";
        }
    }

    /** 把这次定时执行记成巡检任务（授权范围里每条业务线一条）。记录失败只记日志，不影响已经发起的轮次。 */
    private void recordPatrolTask(AgentDefinitionEntity agent, String runId) {
        if (patrolTasks == null) return;
        try {
            patrolTasks.recordScheduled(agent, runId);
        } catch (RuntimeException ex) {
            log.warn("Patrol task was not recorded for the scheduled turn. agentId={}, runId={}, errorType={}, reason={}",
                    agent.id(), runId, ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /** 定时执行的首条消息：指令在前；基线说明在后——有上次执行时间时只关注其后新增或变化的数据，首次执行注明无基线。 */
    static String message(AgentDefinitionEntity agent, String scheduledAt) {
        var text = new StringBuilder(agent.scheduleInstruction().strip()).append("\n\n")
                .append("本次为定时执行，计划时间 ").append(scheduledAt).append("（").append(agent.zoneId()).append("）。");
        if (agent.lastScheduledAt() == null) {
            text.append("\n此前没有定时执行记录：本次为首次执行，可全量分析并建立基线；之后的定时执行只分析本次之后新增或变化的数据。");
        } else {
            String baseline = agent.lastScheduledAt().atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.of(agent.zoneId())).format(STAMP);
            text.append("\n上次定时执行时间：").append(baseline)
                    .append("；本次只关注该时间之后新增或变化的数据，窗口外数据只作背景，不改变本次结论。");
        }
        return text.toString();
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }

    private static String abbreviate(String value) {
        return value.length() <= 500 ? value : value.substring(0, 500);
    }
}
