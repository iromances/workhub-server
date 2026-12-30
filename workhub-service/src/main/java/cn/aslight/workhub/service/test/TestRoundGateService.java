package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestRoundMapper;
import cn.aslight.workhub.model.intake.IntakeHistoryEntity;
import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.model.test.TestRoundModels;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;

/**
 * 「测试通过」门禁（REQ-e28a2785，Design 3.4「门禁」）。预检接口和 {@code advanceStage} 共用这一套规则：
 *
 * <ol>
 *   <li>没建过轮次：不卡。</li>
 *   <li>最近一轮没关闭：拦下，先结束这一轮——这一条不能靠填理由放行。</li>
 *   <li>这个需求下有来源是测试缺陷、严重程度 P0 或 P1、还没关闭的工单：拦下；填了理由（至少 5 个字）可以通过，
 *       理由记在最近一轮上，并写一条需求修改历史。</li>
 * </ol>
 *
 * <p>谁能点「测试通过」仍由阶段处理人的规则决定，这里只加门禁。门禁在任何写入之前执行，被拦时需求字段和附件都没有变化。</p>
 */
@Service
public class TestRoundGateService {
    /** 放行理由至少几个字。 */
    static final int MIN_WAIVER_CHARS = 5;
    static final String HISTORY_TYPE = "TEST_GATE";

    private final TestRoundMapper rounds;
    private final IntakeMapper intakes;
    private final IntakeHistoryMapper histories;

    public TestRoundGateService(TestRoundMapper rounds, IntakeMapper intakes, IntakeHistoryMapper histories) {
        this.rounds = rounds;
        this.intakes = intakes;
        this.histories = histories;
    }

    /** 预检：现在能不能点「测试通过」；不能的话卡在哪。 */
    @Transactional(readOnly = true)
    public TestRoundModels.GateResult check(Long intakeId) {
        if (intakeId == null || intakes.findById(intakeId) == null) {
            throw new IllegalArgumentException("需求不存在：" + intakeId);
        }
        List<TestRoundEntity> all = rounds.findByIntakeId(intakeId);
        if (all.isEmpty()) {
            return new TestRoundModels.GateResult(true, 0, false, List.of(), List.of(), false, false, null);
        }
        TestRoundEntity latest = all.get(0);
        boolean open = latest.open();
        List<String> blocking = rounds.findBlockingTickets(intakeId).stream().map(TestRoundModels.TicketRef::getTicketNo).toList();
        List<String> reasons = new ArrayList<>();
        if (open) reasons.add("最近一轮 " + latest.getRoundNo() + "「" + latest.getTitle() + "」还没结束，先到轮次页关闭它");
        if (!blocking.isEmpty()) reasons.add("有 " + blocking.size() + " 张 P0/P1 测试缺陷还没关闭");
        boolean allowed = reasons.isEmpty();
        // 轮次没收口不能靠填理由放行；只有被缺陷拦住时才可以
        boolean waiverAllowed = !allowed && !open;
        return new TestRoundModels.GateResult(allowed, all.size(), open, blocking, reasons, waiverAllowed,
                latest.getWaiverReason() != null, latest.getWaiverReason());
    }

    /** 推进「测试通过」时调用：被拦就拒绝；填了理由就放行并留痕。 */
    @Transactional
    public void requirePassable(Long intakeId, String waiverReason, String operator) {
        TestRoundModels.GateResult gate = check(intakeId);
        if (gate.allowed()) return;
        if (!gate.waiverAllowed()) throw new IllegalArgumentException(message(gate));
        String reason = waiverReason == null ? "" : waiverReason.strip();
        if (reason.length() < MIN_WAIVER_CHARS) {
            throw new IllegalArgumentException(message(gate) + "。带着未关闭的 P0/P1 缺陷通过，需要填理由（至少 " + MIN_WAIVER_CHARS + " 个字）");
        }
        TestRoundEntity latest = rounds.findLatest(intakeId);
        rounds.recordWaiver(latest.getId(), TestRoundService.cut(reason, 500), operator);
        IntakeHistoryEntity entry = new IntakeHistoryEntity();
        entry.setIntakeId(intakeId);
        entry.setActionType(HISTORY_TYPE);
        entry.setActionSummary("测试门禁放行：" + latest.getRoundNo());
        entry.setDetailText("带着 " + gate.blockingTickets().size() + " 张未关闭的 P0/P1 测试缺陷（"
                + String.join("、", gate.blockingTickets()) + "）通过测试，理由：" + reason);
        entry.setOperatorUserName(operator);
        histories.insert(entry);
    }

    private static String message(TestRoundModels.GateResult gate) {
        String text = String.join("；", gate.reasons());
        return gate.blockingTickets().isEmpty() ? text : text + "（" + String.join("、", gate.blockingTickets()) + "）";
    }
}
