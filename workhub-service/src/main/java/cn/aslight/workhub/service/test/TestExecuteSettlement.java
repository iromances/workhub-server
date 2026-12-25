package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestRoundCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.service.notification.NotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 测试轮次自动执行的收口（REQ-e28a2785，Design 3.5 ④）。员工运行结束后由轮次钩子调用 {@link #settle}；
 * 钩子没跑到的，由派发循环每轮调 {@link #reconcile} 补。
 *
 * <p>运行完成了但没回写的用例标成执行出错，原因写「员工运行结束但没有回写这条用例」；运行异常结束、被取消的，
 * 没回写的也标成执行出错，原因各不相同。执行出错不算失败、不生成缺陷。轮次的执行状态跟着落成
 * COMPLETED / FAILED / CANCELLED，并写一句汇总，给启动人发一条站内信。</p>
 *
 * <p>只有状态还是 RUNNING 的轮次会被收口（{@link TestRoundMapper#finishExecution} 带这个条件），所以钩子和对账
 * 同时跑到、或者对账重跑，都不会重复处理。</p>
 */
@Service
public class TestExecuteSettlement {
    static final String REASON_COMPLETED = "员工运行结束但没有回写这条用例";
    static final String REASON_FAILED = "员工运行异常结束";
    static final String REASON_CANCELLED = "员工运行被取消";
    static final String REASON_LOST = "员工运行记录已不存在";
    static final String REASON_WAITING = "员工运行停在等待人工处理，没有完成执行";
    private static final Logger log = LoggerFactory.getLogger(TestExecuteSettlement.class);

    private final TestRoundMapper rounds;
    private final TestRoundCaseMapper roundCases;
    private final AgentMapper agents;
    private final IntakeMapper intakes;
    private final NotificationService notifications;

    public TestExecuteSettlement(TestRoundMapper rounds, TestRoundCaseMapper roundCases, AgentMapper agents,
                                 IntakeMapper intakes, NotificationService notifications) {
        this.rounds = rounds;
        this.roundCases = roundCases;
        this.agents = agents;
        this.intakes = intakes;
        this.notifications = notifications;
    }

    /** 某次员工运行结束了，找到它对应的轮次并收口；不是测试执行的运行、或者已经收口过的，什么都不做。 */
    @Transactional
    public void settle(String runId) {
        TestRoundEntity round = runId == null ? null : rounds.findByExecuteRunId(runId);
        if (round == null || round.executeSettled()) return;
        Outcome outcome = outcome(runId);
        if (outcome != null) settleRound(round, outcome);
    }

    /** 执行中、而运行已经到终态（或租约已失联）的轮次，按同样的规则补收口。返回收口了几轮。 */
    @Transactional
    public int reconcile() {
        int settled = 0;
        for (TestRoundEntity round : rounds.findExecuting()) {
            Outcome outcome = outcome(round.getExecuteRunId());
            if (outcome != null && settleRound(round, outcome)) settled++;
        }
        return settled;
    }

    /**
     * 运行已到终态：轮次的执行状态、没回写的原因、要通知的人。还在排队或执行返回 null。
     * 等待人工输入、等待资源的运行对无人值守的测试执行来说就是终点（和巡检证据、组织任务的处理一致），按异常结束收口，
     * 否则轮次会一直挂着「执行中」。
     */
    private Outcome outcome(String runId) {
        if (runId == null) return new Outcome(TestRoundEntity.EXEC_FAILED, REASON_LOST, null);
        AgentRunEntity run = agents.findRun(runId);
        if (run == null) return new Outcome(TestRoundEntity.EXEC_FAILED, REASON_LOST, null);
        String status = run.status() == null ? "" : run.status();
        return switch (status) {
            case "COMPLETED" -> new Outcome(TestRoundEntity.EXEC_COMPLETED, REASON_COMPLETED, run.requestedBy());
            case "FAILED" -> new Outcome(TestRoundEntity.EXEC_FAILED, REASON_FAILED, run.requestedBy());
            case "CANCELLED" -> new Outcome(TestRoundEntity.EXEC_CANCELLED, REASON_CANCELLED, run.requestedBy());
            case "WAITING_INPUT", "WAITING_RESOURCE" -> new Outcome(TestRoundEntity.EXEC_FAILED, REASON_WAITING, run.requestedBy());
            default -> null;
        };
    }

    private boolean settleRound(TestRoundEntity round, Outcome outcome) {
        // 先认领：只有还在「执行中」的轮次会被这一次收口改到，重跑和并发都不会重复处理
        if (rounds.finishExecution(round.getId(), outcome.status(), null) != 1) return false;
        int unreported = roundCases.markUnreportedError(round.getId(), round.getExecuteRunId(), outcome.reason());
        int total = roundCases.countByRoundId(round.getId());
        String summary = "回写 " + (total - unreported) + " 条，没回写 " + unreported + " 条";
        rounds.updateExecutionSummary(round.getId(), summary);
        notify(round, outcome, summary);
        return true;
    }

    private void notify(TestRoundEntity round, Outcome outcome, String summary) {
        if (outcome.requestedBy() == null) return;
        try {
            IntakeRecordEntity intake = intakes.findById(round.getIntakeId());
            String status = TestRoundEntity.EXECUTE_LABELS.getOrDefault(outcome.status(), outcome.status());
            notifications.createSystemNotification(outcome.requestedBy(), "TEST_ROUND",
                    "测试轮次 " + round.getRoundNo() + " 自动执行" + status,
                    "需求「" + (intake == null ? "" : intake.getRequirementName()) + "」的测试轮次 " + round.getRoundNo() + "：员工运行" + status
                            + "，" + summary + "。没回写的用例已标成执行出错，请到轮次页人工处理。",
                    intake == null ? null : intake.getBusinessLineCode(), round.getEnvironmentCode(),
                    "TEST_EXECUTE:" + round.getId() + ":" + round.getExecuteRunId() + ":" + outcome.status(),
                    "/demands/test-rounds/" + round.getId());
        } catch (RuntimeException ex) {
            log.warn("测试轮次收口站内信未发出，轮次={}，原因类型={}", round.getId(), ex.getClass().getSimpleName());
        }
    }

    private record Outcome(String status, String reason, String requestedBy) {
    }
}
