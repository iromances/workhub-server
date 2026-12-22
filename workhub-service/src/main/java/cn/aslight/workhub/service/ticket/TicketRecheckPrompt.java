package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.model.ticket.IterationTicketEntity;

/**
 * 工单复查的任务文本（REQ-8537152e，T-12）：写明工单、复查签名、原发现与修复进展，要求巡检员工只读核查，
 * 并提交一份恰好一条发现的正式报告，签名照抄。平台据这条发现的结论回写工单：已解决记复查通过，未解决通知责任人。
 */
final class TicketRecheckPrompt {
    /** 与发起会话的使用者消息上限一致。 */
    static final int MAX_CONTENT = 12000;
    private static final int FIELD_BUDGET = 2000;

    private TicketRecheckPrompt() {
    }

    static String title(IterationTicketEntity ticket) {
        return "工单复查 " + ticket.getTicketNo() + " · " + cut(ticket.getTitle(), 70);
    }

    /**
     * @param triggerStatus 触发点：待上线时修复还在测试环境里，先在测试环境复核；已上线时到工单所在环境确认线上已消除
     * @param environment   本轮复查的环境
     */
    static String build(IterationTicketEntity ticket, String triggerStatus, String environment) {
        return build(ticket, triggerStatus, environment, ticket.getBusinessLineCode());
    }

    /** @param businessLine 业务线写给人看的文字（名称（编码）），由调用方按编码取好 */
    static String build(IterationTicketEntity ticket, String triggerStatus, String environment, String businessLine) {
        String trigger = IterationTicketStateRules.label(triggerStatus);
        StringBuilder text = new StringBuilder();
        text.append("【工单复查任务】工单 ").append(ticket.getTicketNo()).append("「").append(ticket.getTitle()).append("」已进入「")
                .append(trigger).append("」，请复查原问题是否已经解决。\n");
        text.append("业务线：").append(businessLine).append(" / 环境：").append(environment)
                .append(" ｜ 级别：").append(ticket.getSeverity()).append('\n');
        text.append("复查签名：").append(ticket.getSignature()).append('\n');
        text.append("\n原发现：\n");
        field(text, "问题现象", ticket.getProblemSummary());
        field(text, "关键证据", ticket.getEvidenceSummary());
        field(text, "初步根因", ticket.getRootCause());
        field(text, "修复建议", ticket.getFixSuggestion());
        String[][] progress = {
                {"开发说明", ticket.getDevSummary()}, {"测试说明", ticket.getTestSummary()},
                {"验收说明", ticket.getAcceptanceSummary()}, {"上线版本", ticket.getReleaseVersion()},
                {"上线说明", ticket.getReleaseSummary()},
        };
        boolean first = true;
        for (String[] item : progress) {
            if (item[1] == null || item[1].isBlank()) continue;
            if (first) text.append("\n修复进展：\n");
            first = false;
            text.append("- ").append(item[0]).append("：").append(cut(item[1].strip(), 600)).append('\n');
        }
        text.append("\n处理要求：\n");
        text.append("1. 只读核查：只查日志、监测结果与代码，不修改任何数据。");
        if (IterationTicketStateRules.PENDING_RELEASE.equals(triggerStatus)) {
            text.append("修复还没上线，请在 ").append(environment)
                    .append(" 环境确认修复后原问题不再出现、相关功能回归正常。\n");
        } else {
            text.append("修复已上线，请确认线上原报错已经收敛、没有引入新的异常。\n");
        }
        text.append("2. 核查后按 .workhub/report-schema.json 提交一份正式报告：reportType=INSPECTION，domain=SYSTEM_ALERT，")
                .append("恰好一条发现，key 用 r1，signature 原样照抄上面的复查签名（不要改写、不要截断）。\n");
        text.append("3. 结论口径：确认原问题已不再出现或已修复 → disposition=RESOLVED 且 verificationStatus=VERIFIED；")
                .append("问题仍在 → disposition=OPEN 或 PARTIAL；无法确认 → verificationStatus=UNVERIFIED 并说明缺什么。\n");
        text.append("4. 附 targetType=FINDING、targetKey=r1 的本次复查证据，注明环境、来源、结果和带时区的 observedAt。缺少有效证据不能通过。");
        return cut(text.toString(), MAX_CONTENT);
    }

    private static void field(StringBuilder text, String label, String value) {
        if (value == null || value.isBlank()) return;
        text.append("- ").append(label).append("：").append(cut(value.strip(), FIELD_BUDGET)).append('\n');
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? String.valueOf(value) : value.substring(0, max) + "…（已截断）";
    }
}
