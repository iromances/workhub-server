package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.mcp.db.AgentQueryException;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.mcp.McpToolMetadata;
import cn.aslight.workhub.service.mcp.McpCapabilityCatalog;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** 展示记录的失败不改变业务执行结果。所有通知都在独立的写入事务返回后发送。 */
@Service
public class AgentChatProgress {
    private static final Logger log = LoggerFactory.getLogger(AgentChatProgress.class);
    private static final Pattern UNSAFE = Pattern.compile(
            "(?i)https?://|[<>\u0000-\u0008]|[A-Za-z0-9_+/=-]{32,}|(?:token|secret|password|cookie|api[ _-]?key|authorization|bearer|private key|system prompt|密码|口令|密钥|令牌|提示词)|"
            + "(?:select|insert|update|delete|alter|drop|create)\\s+|(?:/Users/|/home/|/private/|jdbc:)|[0-9]{7,}|[\\w.+-]+@[\\w.-]+");
    private static final Pattern TECHNICAL_DETAIL = Pattern.compile(
            "(?i)(?:^|[^a-z0-9_])(?:curl|wget|bash|sh|powershell|ssh|mysql|psql|kubectl|git|grep|cat)\\s+[-/\\w.]"
            + "|(?:[A-Z]:\\\\|/[\\w.-]+/|\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b|\\$\\(|\\x60\\x60\\x60)"
            + "|(?:客户姓名|身份证号|银行卡号|手机号|联系人|用户名|customerId|userId)\\s*[:：=]");
    private final AgentRunStore store;
    private final AgentMapper mapper;
    private final AgentRunEventBroadcaster broadcaster;
    private final McpCapabilityCatalog catalog;
    private final AgentToolData data;
    private final ObjectMapper json;
    private final boolean enabled;

    public AgentChatProgress(AgentRunStore store, AgentMapper mapper, AgentRunEventBroadcaster broadcaster,
                             McpCapabilityCatalog catalog, AgentToolData data, ObjectMapper json,
                             @Value("${workhub.agent.chat-progress:true}") boolean enabled) {
        this.store = store;
        this.mapper = mapper;
        this.broadcaster = broadcaster;
        this.catalog = catalog;
        this.data = data;
        this.json = json;
        this.enabled = enabled;
    }

    void begin(AgentRunEntity run, boolean waitingForModel) {
        if (enabled) write(run, null, AgentProcessEvent.note(waitingForModel ? "等待模型响应" : "正在启动执行器", false, false));
    }

    void modelStarted(AgentRunEntity run, String attempt) {
        if (enabled) write(run, attempt, AgentProcessEvent.note("已启动，等待模型回复", false, false));
    }

    /** 被补充打断的公开正文只保留经过相同安全检查的摘要，不混入最终回答。 */
    void interruptedReply(AgentRunEntity run, Instant startedAt, String text) {
        if (!enabled || text == null || text.isBlank()) return;
        String label = description(text);
        if (label == null) return;
        write(run, null, new AgentProcessEvent(AgentProcessEvent.id('s'), "SUMMARY", "MODEL", "SUCCEEDED",
                label, null, startedAt, null, null, null, label.endsWith("…"), null, 0));
    }

    boolean active(AgentRunEntity run) {
        try {
            return mapper.processThrough(run.id()) > 0;
        } catch (RuntimeException ex) {
            log.warn("读取会话过程标记失败 runId={}", run.id());
            return false;
        }
    }

    /** 只传入已明确标注可公开的完整段落。未经声明的推理增量不进入这里。 */
    String description(String text) {
        if (text == null || text.isBlank() || text.length() > 8000
                || UNSAFE.matcher(text).find() || TECHNICAL_DETAIL.matcher(text).find()) return null;
        String value = text.strip().replaceAll("\\s+", " ");
        try {
            if (!value.equals(data.sanitize(value).asText())) return null;
        } catch (RuntimeException unavailable) {
            return null;
        }
        return value.codePointCount(0, value.length()) > 300 ? value.substring(0, value.offsetByCodePoints(0, 299)) + "…" : value;
    }

    void summary(AgentRunEntity run, String attempt, String label) {
        write(run, attempt, AgentProcessEvent.note(label, true, label.endsWith("…")));
    }

    void incomplete(AgentRunEntity run, String attempt) {
        write(run, attempt, AgentProcessEvent.incomplete());
    }

    /** 入口必须是已经认证的内部 MCP 请求，绝不按“唯一活跃轮次”猜测。 */
    public boolean canReport(String token, String id) {
        if (!enabled || token == null || id == null) return false;
        var run = mapper.findActiveRunByToolToken(token);
        if (run == null || !id.equals(run.id()) || !token.equals(run.toolToken())
                || !"RUNNING".equals(run.status()) || run.cancelRequested() || run.externalHandle() == null) return false;
        var chat = mapper.findConversation(run.conversationId());
        return chat != null && !chat.isSystem() && chat.agentId().equals(run.agentId())
                && "CLI".equals(json.readTree(run.externalHandle()).path("kind").asText()) && active(run);
    }

    /** 调用方显式提交的一段用户可见说明。不记录请求内容或工具参数。 */
    public boolean report(String token, String id, String updateId, String text) {
        if (!canReport(token,id) || !updateId.matches("[a-zA-Z0-9_-]{1,64}") || text.codePointCount(0,text.length()) > 300)
            return false;
        var label = description(text);
        if (label == null) return false;
        var run = mapper.findActiveRunByToolToken(token);
        if (run == null || !id.equals(run.id()) || run.externalHandle() == null) return false;
        store.requireActive(id,run.ownerToken());
        String attempt = json.readTree(run.externalHandle()).path("key").asText("");
        if (attempt.isBlank()) return false;
        String key = "s" + java.util.UUID.nameUUIDFromBytes(updateId.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .toString().replace("-", "");
        var event = new AgentProcessEvent(key,"SUMMARY","MODEL","SUCCEEDED",label,null,Instant.now(),null,
                null,null,false,null,0);
        return write(run,attempt,event);
    }

    public Call startMcp(String name, String token) {
        return observeMcp(name, token, true);
    }

    public void deniedMcp(String name, String token) {
        Call denied = observeMcp(name, token, false);
        if (denied != null) denied.emit("DENIED", "无权执行", "DENIED", false);
    }

    private Call observeMcp(String name, String token, boolean started) {
        if (token == null || token.isBlank() || name == null) return null;
        try {
            var run = mapper.findActiveRunByToolToken(token);
            if (run == null || !token.equals(run.toolToken()) || !"RUNNING".equals(run.status())
                    || run.externalHandle() == null || !active(run)) return null;
            var handle = json.readTree(run.externalHandle());
            String attempt = handle.path("key").asText("");
            if (!"CLI".equals(handle.path("kind").asText()) || attempt.isBlank()) return null;
            var metadata = catalog.find(name);
            String tool = metadata.map(McpToolMetadata::toolName).orElse(null);
            String label = AgentToolSummary.label(name, metadata.map(McpToolMetadata::displayName).orElse("调用工具"));
            Call call = new Call(run, attempt, AgentProcessEvent.id('t'), "WORKHUB_MCP", tool, label, null, started);
            if (started) call.emit("RUNNING", null, null, false);
            return call;
        } catch (RuntimeException ex) {
            AgentProcessMetric.COLLECT_FAILURE.increment();
            log.warn("未能记录会话工具开始事件");
            return null;
        }
    }

    Call nativeCall(AgentRunEntity run, String attempt, String operation, String parent, boolean started) {
        String label = switch (operation) {
            case "command_execution", "Bash", "Shell" -> "执行命令";
            case "file_change", "Write", "Edit" -> "更新文件";
            case "Read" -> "读取文件";
            case "Glob", "Grep" -> "检索文件";
            case "web_search", "WebSearch" -> "搜索网页";
            case "collab_tool_call", "Agent" -> "协作任务";
            default -> "调用工具";
        };
        // 原生动作只使用协议内固定名称，不下发外部工具名、命令或文件路径。
        String tool = "调用工具".equals(label) ? null : operation;
        var call = new Call(run, attempt, AgentProcessEvent.id('t'), "CLI", tool, label, parent, started);
        if (started) call.emit("RUNNING", null, null, false);
        return call;
    }

    public final class Call {
        private final AgentRunEntity run;
        private final String attempt;
        private final String id;
        private final String source;
        private final String tool;
        private final String label;
        private final String parent;
        private final Instant start;
        private final long startNanos = System.nanoTime();

        private Call(AgentRunEntity run, String attempt, String id, String source, String tool, String label,
                     String parent, boolean started) {
            this.run = run;
            this.attempt = attempt;
            this.id = id;
            this.source = source;
            this.tool = tool;
            this.label = label;
            this.parent = parent;
            this.start = started ? Instant.now() : null;
        }

        String id() { return id; }

        public void completed(Object outcome) {
            try {
                var result = "run_readonly_query".equals(tool) && outcome instanceof String body
                        ? AgentToolSummary.maskedQuery(json.readTree(body)) : AgentToolSummary.result(tool, outcome);
                // 工具自身的事务通常已结束。若调用方还持有事务，只保留安全摘要，等其确认提交。
                if (TransactionSynchronizationManager.isActualTransactionActive()
                        && TransactionSynchronizationManager.isSynchronizationActive()) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override public void afterCompletion(int status) {
                            if (status == STATUS_COMMITTED) publish(result);
                            else if (status == STATUS_ROLLED_BACK) emit("FAILED", "业务事务已回滚", "ROLLED_BACK", false);
                            else emit("UNKNOWN", "提交结果未确认", "UNKNOWN", false);
                        }
                    });
                } else publish(result);
            } catch (RuntimeException ex) {
                emit("UNKNOWN", "结果未确认", "UNAVAILABLE", false);
            }
        }

        private void publish(AgentToolSummary result) {
            emit(result.status(), result.text(), result.error(), result.truncated());
        }

        public void failed(Exception cause, boolean returned) {
            if (returned) emit("UNKNOWN", "结果传递失败，执行结果待确认", "TRANSFER", false);
            else if (cause instanceof AgentQueryException query) {
                switch (query.reason()) {
                    case AGENT_ACCESS_DENIED -> emit("DENIED", "无权执行", "DENIED", false);
                    case QUERY_NOT_ALLOWED -> emit("DENIED", "未通过只读规则检查", "QUERY_NOT_ALLOWED", false);
                    case MASKED_SOURCE_REQUIRED -> emit("FAILED", "受限数据源不可用", "MASKED_SOURCE_REQUIRED", false);
                    case MASKING_FAILED -> emit("UNKNOWN", "无法安全返回查询结果", "MASKING_FAILED", false);
                    case QUERY_FAILED -> emit("FAILED", "数据库查询失败", "QUERY_FAILED", false);
                }
            } else if (cause instanceof AccessDeniedException) emit("DENIED", "无权执行", "DENIED", false);
            else if (cause instanceof java.util.concurrent.TimeoutException || cause instanceof java.net.SocketTimeoutException) {
                emit("UNKNOWN", "调用超时，结果未确认", "TIMEOUT", false);
            } else emit("FAILED", "执行失败", "FAILED", false);
        }

        void finishNative(String state) {
            switch (state) {
                case "SUCCEEDED" -> emit(state, "已完成", null, false);
                case "CANCELLED" -> emit(state, "已停止", "CANCELLED", false);
                case "FAILED" -> emit(state, "执行失败", "FAILED", false);
                default -> emit("UNKNOWN", "结果未确认", "UNKNOWN", false);
            }
        }

        private void emit(String status, String result, String error, boolean truncated) {
            Long duration = start == null || "RUNNING".equals(status) ? null :
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            write(run, attempt, new AgentProcessEvent(id, "TOOL", source, status, label, tool,
                    start, duration, result, error, truncated, parent, 0));
        }
    }

    private boolean write(AgentRunEntity run, String attempt, AgentProcessEvent event) {
        try {
            var saved = store.recordProgress(run.id(), run.ownerToken(), attempt, event);
            if (saved == null) return false;
            if (AgentProcessEvent.INCOMPLETE.equals(saved.eventKey())) AgentProcessMetric.INCOMPLETE.increment();
            else if ("SUMMARY".equals(event.kind())) AgentProcessMetric.SUMMARY.increment();
            else if ("TOOL".equals(event.kind())) {
                if ("DENIED".equals(event.status())) AgentProcessMetric.DENIED.increment();
                else if ("UNKNOWN".equals(event.status())) AgentProcessMetric.UNKNOWN.increment();
                if ("RUNNING".equals(event.status())) {
                    if ("WORKHUB_MCP".equals(event.source())) AgentProcessMetric.MCP.increment();
                    else AgentProcessMetric.CLI.increment();
                }
            }
            broadcaster.publish(run.id(), new AgentRunEventBroadcaster.ChatEvent("stepReady", Map.of()));
            if (AgentProcessEvent.INCOMPLETE.equals(saved.eventKey())) return false;
            // 旧客户端只使用已提交的公开投影，每次调用只发一条活动。
            if ("SUMMARY".equals(event.kind())) {
                broadcaster.publish(run.id(), AgentRunEventBroadcaster.ChatEvent.thinking(run.messageId(), event.label(), 0L));
            } else if ("TOOL".equals(event.kind()) && !"RUNNING".equals(event.status())) {
                broadcaster.publish(run.id(), AgentRunEventBroadcaster.ChatEvent.activity(run.messageId(),
                        "TOOL", event.label(), event.resultSummary()));
            }
            return true;
        } catch (RuntimeException failure) {
            AgentProcessMetric.WRITE_FAILURE.increment();
            log.warn("会话过程记录失败 runId={}, type={}", run.id(), failure.getClass().getSimpleName());
            try {
                store.recordProgress(run.id(), run.ownerToken(), attempt, AgentProcessEvent.incomplete());
            } catch (RuntimeException ignored) { /* 租约丢失或持久层不可用，不介入工具执行。 */ }
            return false;
        }
    }
}
