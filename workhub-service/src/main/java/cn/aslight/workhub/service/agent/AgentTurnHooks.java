package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 轮次结束钩子（REQ-c051a911 Design §3.5），按会话来源决定：
 * 任意来源——本轮提交过正式报告时，先预警（{@link AgentRunNotifier}：未解决、已核实、级别达标的发现），
 * 再摄取工单（{@link AgentIssueService}：巡检类报告里已核实的发现，按员工与签名聚合）；
 * ISSUE_FIX——按本轮交付核验结果推进工单（{@link AgentFixService#settleTurn}）；
 * INTAKE_DEV——不在此处处理，由提测的进度回写任务按会话最新轮次回写。
 * 钩子在轮次完成事务之外尽力执行，失败只记日志，重试三次；各钩子对同一轮次幂等。
 */
@Service
public class AgentTurnHooks {
    private static final Logger log = LoggerFactory.getLogger(AgentTurnHooks.class);
    private final AgentMapper mapper;
    private final AgentReportService reports;
    private final AgentRunNotifier notifier;
    private final AgentIssueService issues;
    private final AgentFixService fixes;

    public AgentTurnHooks(AgentMapper mapper, AgentReportService reports, AgentRunNotifier notifier,
                          AgentIssueService issues, AgentFixService fixes) {
        this.mapper = mapper;
        this.reports = reports;
        this.notifier = notifier;
        this.issues = issues;
        this.fixes = fixes;
    }

    public void afterTurn(String runId) {
        var run = mapper.findRun(runId);
        if (run == null) return;
        // 巡检结束瞬间连接池可能被 CLI 密集查询占满，瞬时事务异常退避重试三次。
        if ("COMPLETED".equals(run.status()) && reports.count(runId) > 0) {
            bestEffort("report notification", runId, notifier::notifyCompletion);
            bestEffort("issue ingest", runId, issues::ingest);
        }
        var conversation = mapper.findConversation(run.conversationId());
        if (conversation != null && AgentConversationEntity.ISSUE_FIX.equals(conversation.source())) {
            bestEffort("issue fix transition", runId, fixes::settleTurn);
        }
    }

    private interface Attempt { void run(String runId); }

    private void bestEffort(String what, String runId, Attempt step) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                if (attempt > 1) Thread.sleep(2000L * attempt);
                step.run(runId);
                return;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ex) {
                if (attempt == 3) {
                    log.warn("Agent turn hook failed. runId={}, hook={}, errorType={}, reason={}",
                            runId, what, ex.getClass().getSimpleName(), ex.getMessage());
                }
            }
        }
    }
}
