package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundMapper;
import cn.aslight.workhub.model.attachment.AttachmentResponse;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestRoundCaseEntity;
import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.model.test.TestRoundModels;
import cn.aslight.workhub.model.ticket.IterationTicketCreateRequest;
import cn.aslight.workhub.model.ticket.IterationTicketResponse;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.ticket.IterationTicketService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

/**
 * 一键提缺陷（REQ-e28a2785，Design 3.4）：失败或阻塞的轮次用例生成一张来源是 {@code TEST_BUG} 的迭代工单。
 * AI 判失败的不自动提，由测试同学看过证据后点一下。
 */
@Service
public class TestDefectService {
    static final String TITLE_PREFIX = "[测试缺陷] ";
    private static final int MAX_TITLE = 300;

    private final TestRoundMapper rounds;
    private final TestRoundCaseMapper roundCases;
    private final TestCaseMapper caseMapper;
    private final IntakeMapper intakes;
    private final AttachmentService attachments;
    private final IterationTicketService tickets;
    private final PermissionContextService permissions;

    public TestDefectService(TestRoundMapper rounds, TestRoundCaseMapper roundCases, TestCaseMapper caseMapper,
                             IntakeMapper intakes, AttachmentService attachments, IterationTicketService tickets,
                             PermissionContextService permissions) {
        this.rounds = rounds;
        this.roundCases = roundCases;
        this.caseMapper = caseMapper;
        this.intakes = intakes;
        this.attachments = attachments;
        this.tickets = tickets;
        this.permissions = permissions;
    }

    @Transactional
    public TestRoundModels.DefectResponse report(Long roundId, Long roundCaseId, String operator) {
        permissions.requireActiveUser(operator);
        TestRoundEntity round = roundId == null ? null : rounds.findById(roundId);
        if (round == null) throw new IllegalArgumentException("测试轮次不存在：" + roundId);
        if (!round.open()) throw new IllegalArgumentException("轮次已关闭，不能再提缺陷");
        TestRoundCaseEntity row = roundCaseId == null ? null : roundCases.findById(roundCaseId);
        if (row == null || !Objects.equals(row.getRoundId(), roundId)) throw new IllegalArgumentException("这条用例不在这一轮里");
        boolean failed = TestRoundCaseEntity.FAIL.equals(row.getResult());
        if (!failed && !TestRoundCaseEntity.BLOCKED.equals(row.getResult())) {
            throw new IllegalArgumentException("只有失败或阻塞的用例能提缺陷");
        }
        if (row.getTicketId() != null) throw new IllegalArgumentException("这条用例已经提过缺陷了");

        TestCaseEntity item = caseMapper.findById(row.getCaseId());
        IntakeRecordEntity intake = intakes.findById(round.getIntakeId());
        List<AttachmentResponse> evidence = attachments.listTestRoundEvidence(row.getId());
        String caseNo = item == null ? String.valueOf(row.getCaseId()) : item.getCaseNo();
        String caseTitle = item == null ? "" : item.getTitle();

        // 标题、业务线、环境、系统、研发负责人都跟着需求和用例走；测试负责人是点按钮的人。六个自动化开关都是关。
        IterationTicketCreateRequest request = new IterationTicketCreateRequest(
                cut(TITLE_PREFIX + caseTitle, MAX_TITLE),
                severityOf(item == null ? null : item.getPriority()),
                intake.getBusinessLineCode(),
                round.getEnvironmentCode(),
                "需求「" + intake.getRequirementName() + "」" + typeLabel(round) + "测试 " + round.getRoundNo()
                        + "，用例 " + caseNo + "「" + caseTitle + "」" + (failed ? "执行失败" : "被阻塞") + "。"
                        + (row.getRemark() == null ? "" : "备注：" + row.getRemark()),
                (row.getAiReason() == null ? "" : "执行记录：" + row.getAiReason() + "\n")
                        + "截图证据 " + evidence.size() + " 张，在测试轮次页 " + round.getRoundNo() + " 查看（/demands/test-rounds/" + round.getId() + "）。",
                null, null,
                intake.getDevelopmentOwnerUserName(), operator, null, null, null, null,
                item == null ? null : item.getSystemName());
        IterationTicketResponse ticket = tickets.createTestDefect(request, intake.getId(), roundId, roundCaseId, operator);
        // 提单和回写在一个事务里：没抢到回写（别人刚提过）就把工单一起撤回
        if (roundCases.setTicket(roundCaseId, ticket.id()) != 1) {
            throw new IllegalArgumentException("这条用例已经提过缺陷了");
        }
        return new TestRoundModels.DefectResponse(ticket.id(), ticket.ticketNo());
    }

    /** 缺陷严重程度跟用例优先级走：P0、P1 原样，P2 及以下记 P2（P3 受分级开关限制，测试环境一般开不了）。 */
    static String severityOf(String priority) {
        return "P0".equals(priority) || "P1".equals(priority) ? priority : "P2";
    }

    private static String typeLabel(TestRoundEntity round) {
        String label = TestRoundEntity.TYPE_LABELS.get(round.getRoundType());
        return label == null ? "本轮" : label;
    }

    private static String cut(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }
}
