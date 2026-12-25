package cn.aslight.workhub.service.test;

import cn.aslight.workhub.model.test.TestRoundCaseEntity;
import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.model.test.TestRoundModels;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 测试报告（REQ-e28a2785，Design 3.4「报告」）：轮次关闭时算一遍，写进轮次的 {@code report_json}。
 * 纯计算，不碰数据库。
 *
 * <p>通过率 = 通过 ÷（通过 + 失败）；执行出错、阻塞、跳过、未执行都不进分母，分母为 0 时是 null。</p>
 */
public final class TestRoundReportBuilder {
    private TestRoundReportBuilder() {
    }

    /** 算报告要用到的每条轮次用例。 */
    public record Line(String caseNo, String title, String result, String remark, String aiReason) {
    }

    public static TestRoundModels.Report build(TestRoundEntity round, List<Line> lines, List<TestRoundModels.TicketRef> tickets) {
        int pass = 0;
        int fail = 0;
        int blocked = 0;
        int skipped = 0;
        int error = 0;
        int notRun = 0;
        List<TestRoundModels.ReportItem> failures = new ArrayList<>();
        List<TestRoundModels.ReportItem> errors = new ArrayList<>();
        for (Line line : lines) {
            switch (line.result() == null ? "" : line.result()) {
                case TestRoundCaseEntity.PASS -> pass++;
                case TestRoundCaseEntity.FAIL -> {
                    fail++;
                    failures.add(new TestRoundModels.ReportItem(line.caseNo(), line.title(), line.remark()));
                }
                case TestRoundCaseEntity.BLOCKED -> blocked++;
                case TestRoundCaseEntity.SKIPPED -> skipped++;
                case TestRoundCaseEntity.ERROR -> {
                    error++;
                    errors.add(new TestRoundModels.ReportItem(line.caseNo(), line.title(),
                            line.aiReason() == null || line.aiReason().isBlank() ? line.remark() : line.aiReason()));
                }
                default -> notRun++;
            }
        }
        Double passRate = pass + fail > 0 ? Math.round(pass * 1000.0 / (pass + fail)) / 10.0 : null;
        return new TestRoundModels.Report(round.getRoundNo(), round.getTitle(), round.getRoundType(), round.getEnvironmentCode(),
                round.getCreatedAt(), round.getClosedAt(), lines.size(), pass, fail, blocked, skipped, error, notRun, passRate,
                tickets(tickets), List.copyOf(failures), List.copyOf(errors),
                summary(lines.size(), pass, fail, blocked, error, notRun, passRate, tickets));
    }

    private static TestRoundModels.Tickets tickets(List<TestRoundModels.TicketRef> tickets) {
        Map<String, Integer> bySeverity = new LinkedHashMap<>();
        int open = 0;
        for (TestRoundModels.TicketRef ticket : tickets) {
            bySeverity.merge(ticket.getSeverity(), 1, Integer::sum);
            if (!"CLOSED".equals(ticket.getStatus())) open++;
        }
        return new TestRoundModels.Tickets(tickets.size(), open, bySeverity);
    }

    /** 和页面上的那段总结是同一个口径。 */
    private static String summary(int total, int pass, int fail, int blocked, int error, int notRun, Double passRate,
                                  List<TestRoundModels.TicketRef> tickets) {
        StringBuilder text = new StringBuilder("共 ").append(total).append(" 条用例：通过 ").append(pass).append("、失败 ").append(fail)
                .append("，").append(passRate == null ? "没有可计算的通过率" : "通过率 " + passRate + "%");
        List<String> extras = new ArrayList<>();
        if (error > 0) extras.add("执行出错 " + error + " 条");
        if (blocked > 0) extras.add("阻塞 " + blocked + " 条");
        if (notRun > 0) extras.add("未执行 " + notRun + " 条");
        if (!extras.isEmpty()) text.append("（").append(String.join("、", extras)).append("）");
        if (!tickets.isEmpty()) {
            long open = tickets.stream().filter(ticket -> !"CLOSED".equals(ticket.getStatus())).count();
            text.append("；提出缺陷 ").append(tickets.size()).append(" 张，其中 ").append(open).append(" 张未关闭");
        }
        return text.append("。").toString();
    }
}
