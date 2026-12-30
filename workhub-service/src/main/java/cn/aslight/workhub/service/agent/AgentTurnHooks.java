package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.service.ticket.IterationTicketAutomationService;
import cn.aslight.workhub.service.ticket.IterationTicketService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 轮次结束钩子（REQ-c051a911，REQ-2c66af44 简化并接迭代工单）：
 * 1. 任意来源——本轮提交过正式报告时按巡检通报策略通报（{@link AgentRunNotifier}），并把巡检报告里已核实、未解决的 P0–P2 监测域问题
 *    自动建成迭代工单（v2.2，{@link IterationTicketService#ingestReport}）；
 * 2. TICKET_DEV——迭代工单开启自动 AI 开发后，按本轮交付核验结果自动回写分支/Commit/MR 并推进至「开发完成」；
 * 3. INTAKE_DEV——仍由需求提测的进度回写任务处理；
 * 4. AGENT_TASK（REQ-f28567e3）——把最终文本交回会话（{@link cn.aslight.workhub.service.im.ImTaskService#settle}）；
 * 5. TEST_EXECUTE（REQ-e28a2785）——测试轮次自动执行结束后收口轮次（{@link cn.aslight.workhub.service.test.TestExecuteSettlement#settle}）。
 * 钩子在轮次完成事务之外尽力执行，失败只记日志，重试三次；各钩子对同一轮次幂等。
 */
@Service
public class AgentTurnHooks {
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.collaboration.PatrolEvidence patrolEvidence;
    /** REQ-2f35ccc2：组织任务的轮次结束后落结果并回报；延迟注入，未配置时跳过（对账另由派发循环兜底）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private AgentOrgTasks orgTasks;
    /** REQ-79894896：A2A 任务的轮次结束后收尾；延迟注入，未配置时跳过（对账另由派发循环兜底）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private A2aTasks a2aTasks;
    /** REQ-8537152e：信号核实批次的收口；延迟注入，未配置时跳过（对账另由归并任务兜底）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.ops.signal.SignalBatchService signalBatches;
    /** REQ-8537152e：巡检任务按报告算缺项并收口；延迟注入，未配置时跳过（对账另由归并任务兜底）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.ops.patrol.PatrolTaskService patrolTasks;
    /** REQ-8537152e：工单复查的结论回写；延迟注入，未配置时跳过（对账另由派发循环兜底）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.ticket.TicketRecheckService ticketRecheck;
    /** REQ-f28567e3：平台任务的轮次结束后把结果交回会话；延迟注入，未配置时跳过（对账另由 Agent 接入连接器兜底）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.im.ImTaskService imTasks;
    /** REQ-e28a2785：测试轮次自动执行的运行结束后收口轮次；延迟注入，未配置时跳过（对账另由派发循环兜底）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.test.TestExecuteSettlement testExecution;
    private static final Logger log = LoggerFactory.getLogger(AgentTurnHooks.class);
    private final AgentMapper mapper;
    private final AgentReportService reports;
    private final AgentRunNotifier notifier;
    private final IterationTicketService tickets;
    private final IterationTicketAutomationService ticketAutomation;

    @Autowired
    public AgentTurnHooks(AgentMapper mapper, AgentReportService reports, AgentRunNotifier notifier,
                          IterationTicketService tickets, IterationTicketAutomationService ticketAutomation) {
        this.mapper = mapper;
        this.reports = reports;
        this.notifier = notifier;
        this.tickets = tickets;
        this.ticketAutomation = ticketAutomation;
    }

    public void afterTurn(String runId) {
        var run = mapper.findRun(runId);
        if (run == null) return;
        if (patrolEvidence != null) patrolEvidence.finish(run);
        if (orgTasks != null) bestEffort("org task settlement", runId, orgTasks::afterTurn);
        if (a2aTasks != null) bestEffort("a2a task settlement", runId, a2aTasks::afterTurn);
        var conversation = mapper.findConversation(run.conversationId());
        boolean recheck = conversation != null && AgentConversationEntity.TICKET_RECHECK.equals(conversation.source());
        // 测试执行只认用例结果回写，不走巡检式的报告建单与通报
        boolean testExecute = conversation != null && AgentConversationEntity.TEST_EXECUTE.equals(conversation.source());
        if (!recheck && !testExecute && "COMPLETED".equals(run.status()) && reports.count(runId) > 0
                && bestEffort("inspection ticket ingest", runId, tickets::ingestReport)) {
            bestEffort("report notification", runId, notifier::notifyCompletion);
        }
        if (conversation != null && AgentConversationEntity.TICKET_DEV.equals(conversation.source())) {
            bestEffort("iteration ticket dev transition", runId, ticketAutomation::settleDevTurn);
        }
        // REQ-8537152e：信号核实的轮次完成后把报告结论写回事件；在预警与建单之后，这时工单已经存在
        if (conversation != null && AgentConversationEntity.SIGNAL.equals(conversation.source()) && signalBatches != null) {
            bestEffort("signal batch settlement", runId, signalBatches::afterTurn);
        }
        // REQ-8537152e：定时、即时派发、信号核实的轮次结束后，按报告对照应检清单算缺项并收口任务；没有任务的轮次什么都不做
        if (patrolTasks != null) bestEffort("patrol task settlement", runId, patrolTasks::settle);
        // 复查结果只回写原工单。测试环境的发现不能给生产建单或发送恢复通知。
        if (recheck && ticketRecheck != null) {
            bestEffort("ticket recheck settlement", runId, ticketRecheck::afterTurn);
        }
        // REQ-f28567e3：会话里 @ 数字分身的轮次结束后，取最终文本交回接入平台；不是平台任务的轮次什么都不做
        if (conversation != null && AgentConversationEntity.AGENT_TASK.equals(conversation.source()) && imTasks != null) {
            bestEffort("platform task settlement", runId, imTasks::settle);
        }
        // REQ-e28a2785：测试轮次自动执行的运行结束后，把没回写的用例标成执行出错并收口轮次；不是测试执行的轮次什么都不做
        if (conversation != null && AgentConversationEntity.TEST_EXECUTE.equals(conversation.source()) && testExecution != null) {
            bestEffort("test execute settlement", runId, testExecution::settle);
        }
    }

    private interface Attempt { void run(String runId); }

    private boolean bestEffort(String what, String runId, Attempt step) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                if (attempt > 1) Thread.sleep(2000L * attempt);
                step.run(runId);
                return true;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                log.warn("Agent turn hook interrupted. runId={}, hook={}", runId, what);
                return false;
            } catch (RuntimeException ex) {
                if (attempt == 3) {
                    log.warn("Agent turn hook failed. runId={}, hook={}, errorType={}, reason={}",
                            runId, what, ex.getClass().getSimpleName(), ex.getMessage());
                }
            }
        }
        return false;
    }
}
