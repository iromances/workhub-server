package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentMessageEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentTaskEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * REQ-5e0a9e11 T-14：任务轮次回贴会话——request_key='duty' 的任务轮次进入终态后，向员工归属人最近一条会话
 * 追加一条 role=ASSISTANT 的回执消息（run_id 指向该轮次，request_key=null，内容为报告结论摘要、评定与 P0/P1 计数）。
 * 归属人无会话时新建标题为轮次日期的会话；需求自动开发（intake-dev- 前缀）与问题修复（fix- 前缀）任务及对话轮次（CHAT）不回贴。
 * 触发点在轮次完成事务之外（协调器 TASK 收尾、issueService.ingest 之后）尽力执行：失败只记日志，同 runId 幂等。
 */
@Service
public class AgentConversationPostbackService {
    private static final Logger log = LoggerFactory.getLogger(AgentConversationPostbackService.class);
    private static final DateTimeFormatter TURN_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    /** 无可读报告时的摘要回退长度（Design §3 回贴：run.resultText 前 500 字符）。 */
    private static final int FALLBACK_CHARS = 500;
    /** 终态口径与 AgentWorkbenchService 一致：COMPLETED/FAILED/CANCELLED（WAITING_INPUT/WAITING_RESOURCE 仍可恢复，不回贴）。 */
    private static final java.util.Set<String> TERMINAL = java.util.Set.of("COMPLETED", "FAILED", "CANCELLED");

    private final AgentMapper mapper;
    private final AgentReportService reports;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public AgentConversationPostbackService(AgentMapper mapper, AgentReportService reports) {
        this(mapper, reports, Clock.systemUTC());
    }

    AgentConversationPostbackService(AgentMapper mapper, AgentReportService reports, Clock clock) {
        this.mapper = mapper;
        this.reports = reports;
        this.clock = clock;
    }

    /** 回贴入口（幂等）：非职责执行任务、非终态或已回贴时静默跳过；异常上抛由调用方按"尽力执行"记日志。 */
    @Transactional
    public void postTaskRunReceipt(String runId) {
        var run = mapper.findRun(runId);
        if (run == null || !"TASK".equals(run.interaction()) || !TERMINAL.contains(run.status())) return;
        AgentTaskEntity task = mapper.findTask(run.taskId());
        if (task == null || !AgentWorkbenchService.DUTY_TASK_REQUEST_KEY.equals(task.requestKey())) return;
        if (mapper.findMessageByRun(runId) != null) return;
        var agent = mapper.findAgent(run.agentId());
        if (agent == null) return;
        String content = receiptContent(run);
        AgentConversationEntity conversation = mapper.findLatestConversationByCreator(agent.id(), agent.ownerName());
        if (conversation == null) {
            conversation = new AgentConversationEntity(UUID.randomUUID().toString(), agent.id(),
                    "巡检回执 " + turnDate(run, task), null, null, agent.version(), agent.ownerName(), 0, now(), now());
            mapper.insertConversation(conversation);
        }
        var message = new AgentMessageEntity(UUID.randomUUID().toString(), conversation.id(), agent.id(),
                mapper.nextMessageOrdinal(conversation.id()), "ASSISTANT", content, run.id(), null, "agent-runtime", now());
        mapper.insertMessage(message);
        mapper.touchConversation(conversation.id(), now());
        log.info("Agent duty run receipt posted. runId={}, conversationId={}, messageId={}", run.id(), conversation.id(), message.id());
    }

    /** 回执文本：结构化报告（结论/评定/P0、P1 计数）优先；无可读报告时回退 run.resultText 前 500 字符。 */
    private String receiptContent(AgentRunEntity run) {
        JsonNode report = readableReport(runId -> reports.read(runId), run.id());
        if (report != null && report.path("conclusion").isTextual() && !report.path("conclusion").asText().isBlank()) {
            var sb = new StringBuilder("职责执行轮次已完成");
            String title = report.path("title").asText("");
            if (!title.isBlank()) sb.append("（").append(title).append("）");
            sb.append("。\n结论：").append(report.path("conclusion").asText());
            String assessment = report.path("assessment").asText("");
            if (!assessment.isBlank()) sb.append("\n评定：").append(assessment);
            int p0 = 0;
            int p1 = 0;
            for (JsonNode finding : report.path("findings")) {
                if ("P0".equals(finding.path("severity").asText())) p0++;
                else if ("P1".equals(finding.path("severity").asText())) p1++;
            }
            sb.append("\n发现：P0 ").append(p0).append(" 项，P1 ").append(p1).append(" 项");
            return sb.toString();
        }
        if ("FAILED".equals(run.status())) {
            String error = run.errorMessage() == null ? "未知原因" : run.errorMessage();
            return "职责执行轮次失败：" + error;
        }
        if ("CANCELLED".equals(run.status())) return "职责执行轮次已被停止。";
        String text = run.resultText() == null ? "" : run.resultText();
        if (text.length() > FALLBACK_CHARS) text = text.substring(0, FALLBACK_CHARS);
        return "职责执行轮次已完成，未生成结构化报告。\n摘要：" + text;
    }

    /** 报告读取的异常按"无可读报告"降级（回贴不因报告读取失败而丢失）。 */
    private JsonNode readableReport(java.util.function.Function<String, JsonNode> reader, String runId) {
        try {
            return reader.apply(runId);
        } catch (RuntimeException ex) {
            log.warn("Agent duty receipt report read failed, fallback to result text. runId={}", runId, ex);
            return null;
        }
    }

    /** 轮次日期：按任务时区取运行创建日的日期（无时区回落 Asia/Shanghai）。 */
    private String turnDate(AgentRunEntity run, AgentTaskEntity task) {
        ZoneId zone = ZoneId.of(task.zoneId() == null || task.zoneId().isBlank() ? "Asia/Shanghai" : task.zoneId());
        return TURN_DATE.format(run.createdAt().toInstant(ZoneOffset.UTC).atZone(zone));
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
}
