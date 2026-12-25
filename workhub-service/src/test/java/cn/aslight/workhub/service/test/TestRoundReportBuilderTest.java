package cn.aslight.workhub.service.test;

import cn.aslight.workhub.model.test.TestRoundCaseEntity;
import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.model.test.TestRoundModels;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-e28a2785 T-16：报告的计数、通过率和总结（纯计算，表驱动）。 */
class TestRoundReportBuilderTest {
    private static final String P = TestRoundCaseEntity.PASS;
    private static final String F = TestRoundCaseEntity.FAIL;
    private static final String B = TestRoundCaseEntity.BLOCKED;
    private static final String S = TestRoundCaseEntity.SKIPPED;
    private static final String E = TestRoundCaseEntity.ERROR;
    private static final String N = TestRoundCaseEntity.PENDING;

    @Test
    void countsEveryResultAndKeepsErrorBlockedAndNotRunOutOfThePassRate() {
        List<TestRoundReportBuilder.Line> lines = List.of(
                line("TC1", "登录", P, null, null),
                line("TC2", "下单", F, "库存没扣", null),
                line("TC3", "退款", F, null, null),
                line("TC4", "对账", B, "依赖没就绪", null),
                line("TC5", "开票", S, "本期不做", null),
                line("TC6", "放款", E, null, "没有测试账号"),
                line("TC7", "还款", N, null, null),
                line("TC8", "核销", null, null, null));
        List<TestRoundModels.TicketRef> tickets = List.of(ticket(1L, "TK-1", "P0", "OPEN"), ticket(2L, "TK-2", "P1", "CLOSED"),
                ticket(3L, "TK-3", "P0", "FIXING"));

        TestRoundModels.Report report = TestRoundReportBuilder.build(round(), lines, tickets);

        assertEquals(8, report.total());
        assertEquals(1, report.pass());
        assertEquals(2, report.fail());
        assertEquals(1, report.blocked());
        assertEquals(1, report.skipped());
        assertEquals(1, report.error());
        assertEquals(2, report.notRun(), "待执行和没有结果的都算未执行");
        assertEquals(Double.valueOf(33.3), report.passRate(), "通过率 = 通过 ÷（通过 + 失败），保留一位");
        assertEquals(List.of("TC2", "TC3"), report.failures().stream().map(TestRoundModels.ReportItem::caseNo).toList());
        assertEquals("库存没扣", report.failures().get(0).remark());
        assertEquals("没有测试账号", report.errors().get(0).remark(), "执行出错优先记员工给的原因");
        assertEquals(3, report.tickets().total());
        assertEquals(2, report.tickets().open());
        assertEquals(Map.of("P0", 2, "P1", 1), report.tickets().bySeverity());
        assertEquals("共 8 条用例：通过 1、失败 2，通过率 33.3%（执行出错 1 条、阻塞 1 条、未执行 2 条）；提出缺陷 3 张，其中 2 张未关闭。",
                report.summary());
    }

    @Test
    void errorWithoutAgentReasonFallsBackToTheRemark() {
        List<TestRoundReportBuilder.Line> lines = List.of(line("TC9", "核额", E, "人工备注的原因", "  "));

        TestRoundModels.Report report = TestRoundReportBuilder.build(round(), lines, List.of());

        assertEquals("人工备注的原因", report.errors().get(0).remark());
        assertNull(report.passRate(), "没有通过也没有失败时不算通过率");
        assertEquals("共 1 条用例：通过 0、失败 0，没有可计算的通过率（执行出错 1 条）。", report.summary());
    }

    @Test
    void roundWithoutCasesProducesAnEmptyReport() {
        TestRoundModels.Report report = TestRoundReportBuilder.build(round(), List.of(), List.of());

        assertEquals(0, report.total());
        assertNull(report.passRate());
        assertEquals(Map.of(), report.tickets().bySeverity());
        assertEquals("共 0 条用例：通过 0、失败 0，没有可计算的通过率。", report.summary());
    }

    private static TestRoundEntity round() {
        TestRoundEntity round = new TestRoundEntity();
        round.setRoundNo("TR2026120001");
        round.setTitle("第一轮");
        round.setRoundType(TestRoundEntity.FUNCTION);
        round.setEnvironmentCode("TEST");
        round.setCreatedAt(LocalDateTime.of(2026, 12, 25, 9, 0));
        round.setClosedAt(LocalDateTime.of(2026, 12, 25, 18, 0));
        return round;
    }

    private static TestRoundReportBuilder.Line line(String caseNo, String title, String result, String remark, String aiReason) {
        return new TestRoundReportBuilder.Line(caseNo, title, result, remark, aiReason);
    }

    private static TestRoundModels.TicketRef ticket(Long id, String no, String severity, String status) {
        TestRoundModels.TicketRef ticket = new TestRoundModels.TicketRef();
        ticket.setId(id);
        ticket.setTicketNo(no);
        ticket.setSeverity(severity);
        ticket.setStatus(status);
        return ticket;
    }
}
