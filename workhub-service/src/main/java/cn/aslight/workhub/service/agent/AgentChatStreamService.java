package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * REQ-5e0a9e11 T-05：对话轮次的 SSE 通道。
 * 事件与负载字段（前端按此消费）：snapshot→{messageId,text,status,activities:[{kind,label,detail}]}、
 * delta→{messageId,text}（整段快照）、activity→{messageId,activity:{kind,label,detail}}、done→{messageId,status}、error→{message}。
 * 连接建立即发 snapshot；每 15 秒发 SSE 注释行「: ping」；轮次终态发 done 后结束连接。
 * 鉴权与可见性照会话详情口径（agent:task:view 且为会话创建人、员工归属人或 agent:manage）。
 * 跨实例兜底：执行器在另一实例时本实例没有发布者，心跳发现运行终态即由 DB 数据合成 done 并结束。
 */
@Service
public class AgentChatStreamService {
    private static final Logger log = LoggerFactory.getLogger(AgentChatStreamService.class);
    private static final long HEARTBEAT_MILLIS = 15_000;
    private static final Set<String> TERMINAL = Set.of("COMPLETED", "FAILED", "CANCELLED", "WAITING_INPUT", "WAITING_RESOURCE");

    private final AgentMapper mapper;
    private final AgentAccessService access;
    private final AgentRunEventBroadcaster broadcaster;
    private final ScheduledExecutorService pulses = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("agent-chat-sse").factory());

    public AgentChatStreamService(AgentMapper mapper, AgentAccessService access, AgentRunEventBroadcaster broadcaster) {
        this.mapper = mapper;
        this.access = access;
        this.broadcaster = broadcaster;
    }

    /** 建立 SSE：runId 缺省时取该会话最近一个进行中的对话轮次，没有则立即结束连接。 */
    public SseEmitter stream(String agentId, String conversationId, String runId, String user) {
        var emitter = new SseEmitter(0L);
        prepare(agentId, conversationId, runId, user, new SseEmitterWire(emitter));
        return emitter;
    }

    /** 鉴权、可见性与轮次定位；通过 wire 发 snapshot 并按需订阅广播与心跳；无进行中轮次时立即结束。测试经此注入记录型 wire。 */
    boolean prepare(String agentId, String conversationId, String runId, String user, Wire wire) {
        var run = authorizedRun(agentId, conversationId, runId, user);
        if (run == null) {
            wire.complete();
            return false;
        }
        connect(wire, run, () -> authorizedRun(agentId, conversationId, run.id(), user));
        return true;
    }

    AgentRunEntity authorizedRun(String agentId, String conversationId, String runId, String user) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        AgentDefinitionEntity agent = mapper.findAgent(agentId);
        access.requireAgentUse(actor, agent);
        AgentConversationEntity conversation = mapper.findConversation(conversationId);
        if (conversation == null || !agentId.equals(conversation.agentId())) throw new IllegalArgumentException("会话不存在");
        requireConversationAccess(actor, agent, conversation);
        AgentRunEntity run = resolveRun(conversationId, runId);
        if (run != null) {
            var message = mapper.findMessage(conversationId, run.messageId());
            if (!agentId.equals(run.agentId()) || message == null || !agentId.equals(message.agentId())
                    || !"ASSISTANT".equals(message.role()) || !run.id().equals(message.runId())) {
                throw new AccessDeniedException("消息与轮次不匹配");
            }
            if (!conversation.isSystem()) access.requireProcessScope(agent, run);
        }
        return run;
    }

    private AgentRunEntity resolveRun(String conversationId, String runId) {
        if (runId != null && !runId.isBlank()) {
            var run = mapper.findRun(runId);
            if (run == null || !conversationId.equals(run.conversationId())) {
                throw new IllegalArgumentException("对话轮次不存在");
            }
            return run;
        }
        // 无 runId 时只跟进行中的轮次；没有则返回 null 让连接立即结束。
        return mapper.findActiveRunByConversation(conversationId);
    }

    Connection connect(Wire wire, AgentRunEntity run) {
        return connect(wire, run, () -> { });
    }

    private Connection connect(Wire wire, AgentRunEntity run, Runnable checkAccess) {
        Connection connection = new Connection(wire, run.id(), checkAccess);
        // snapshot 先行：终态直接 done 收尾；进行中则订阅内存广播并启心跳。
        if (!connection.sendSnapshot() || connection.sendDoneFromDatabaseIfTerminal(false)) {
            connection.close();
            wire.complete();
            return connection;
        }
        connection.subscription = broadcaster.subscribe(run.id(), connection::onEvent);
        connection.pulse = pulses.scheduleAtFixedRate(connection::heartbeat, HEARTBEAT_MILLIS, HEARTBEAT_MILLIS, TimeUnit.MILLISECONDS);
        return connection;
    }

    /** 传输抽象：生产为 SseEmitter；测试用记录型实现断言事件顺序与收尾。 */
    interface Wire {
        boolean event(String name, Object payload);

        boolean comment(String text);

        void complete();
    }

    static final class SseEmitterWire implements Wire {
        private final SseEmitter emitter;
        private final Object lock = new Object();

        SseEmitterWire(SseEmitter emitter) {
            this.emitter = emitter;
        }

        @Override public boolean event(String name, Object payload) {
            try {
                synchronized (lock) {
                    emitter.send(SseEmitter.event().name(name).data(payload, MediaType.APPLICATION_JSON));
                }
                return true;
            } catch (Exception ex) {
                return false;
            }
        }

        @Override public boolean comment(String text) {
            try {
                synchronized (lock) {
                    emitter.send(SseEmitter.event().comment(text));
                }
                return true;
            } catch (Exception ex) {
                return false;
            }
        }

        @Override public void complete() {
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
            }
        }
    }

    final class Connection {
        private final Wire wire;
        private final String runId;
        private final Runnable checkAccess;
        private volatile boolean closed;
        private volatile boolean doneSent;
        private volatile AgentRunEventBroadcaster.Subscription subscription;
        private volatile ScheduledFuture<?> pulse;

        private Connection(Wire wire, String runId, Runnable checkAccess) {
            this.wire = wire;
            this.runId = runId;
            this.checkAccess = checkAccess;
        }

        private boolean allowed() {
            if (closed) return false;
            try {
                checkAccess.run();
                return true;
            } catch (AccessDeniedException | IllegalArgumentException denied) {
                wire.event("error", Map.of("code", "ACCESS_REVOKED", "message", "当前会话不可访问"));
            } catch (RuntimeException unavailable) {
                log.warn("会话鉴权暂不可用 runId={}", runId);
            }
            close();
            wire.complete();
            return false;
        }

        /** 连接建立时的员工消息当前文本、思维链、状态与已发生的活动（执行中优先读本实例实时快照，结束后回落落库事件）。 */
        private boolean sendSnapshot() {
            var run = mapper.findRun(runId);
            if (run == null) return false;
            var live = broadcaster.liveState(runId);
            String text = live != null && !live.text().isEmpty() ? live.text() : messageText(run);
            var persistedThinking = live == null ? persistedThinking(run) : null;
            String thinking = live != null ? live.thinking() : persistedThinking.text();
            long thinkingDurationMs = live != null ? live.thinkingDurationMs() : persistedThinking.durationMs();
            var payload = new LinkedHashMap<String, Object>();
            payload.put("messageId", run.messageId());
            payload.put("text", text);
            payload.put("thinking", thinking);
            payload.put("thinkingDurationMs", thinkingDurationMs);
            payload.put("status", messageStatus(run.status()));
            payload.put("activities", activities(run));
            return wire.event("snapshot", payload);
        }

        private void onEvent(AgentRunEventBroadcaster.ChatEvent event) {
            if (closed) return;
            if ("stepReady".equals(event.name()) || "phase".equals(event.name())) return;
            if (("activity".equals(event.name()) || "thinking".equals(event.name())) && !allowed()) return;
            if ("done".equals(event.name())) doneSent = true;
            if (!wire.event(event.name(), event.payload())) {
                close();
                wire.complete();
                return;
            }
            if (doneSent) {
                // 轮次终态发 done 后结束连接（执行器侧在 finishChat 提交后才发 done）。
                close();
                wire.complete();
            }
        }

        /** 心跳：每 15 秒一条「: ping」注释行；终态且本实例无发布者时由 DB 数据合成 done 并结束（跨实例兜底）。 */
        void heartbeat() {
            if (!allowed()) return;
            if (!wire.comment("ping")) {
                close();
                return;
            }
            if (!doneSent) sendDoneFromDatabaseIfTerminal(true);
            if (doneSent && !closed) {
                close();
                wire.complete();
            }
        }

        /** 终态合成 done：本实例有发布者时等待执行器发 done，避免重复。 */
        private boolean sendDoneFromDatabaseIfTerminal(boolean onlyWithoutPublisher) {
            if (doneSent) return false;
            if (onlyWithoutPublisher && broadcaster.isExecutingLocally(runId)) return false;
            var run = mapper.findRun(runId);
            if (run == null || !TERMINAL.contains(run.status()) || run.messageId() == null) return false;
            doneSent = true;
            if (wire.event("done", Map.of("messageId", run.messageId(), "status", messageStatus(run.status())))) {
                close();
                wire.complete();
                return true;
            }
            return false;
        }

        private void close() {
            if (closed) return;
            closed = true;
            if (subscription != null) subscription.close();
            if (pulse != null) pulse.cancel(false);
        }
    }

    /** 会话可见性：仅创建人可见；员工归属人与 agent:manage 可看全部（管理需要，同会话详情口径）。 */
    private void requireConversationAccess(AgentAccessService.Actor actor, AgentDefinitionEntity agent, AgentConversationEntity conversation) {
        if (!conversation.createdBy().equals(actor.name()) && !agent.ownerName().equals(actor.name()) && !actor.has("agent:manage")) {
            throw new AccessDeniedException("无权查看该会话");
        }
    }

    /** 员工消息状态按运行合成（同 AgentConversationService 的口径）。 */
    private static String messageStatus(String runStatus) {
        return switch (runStatus == null ? "" : runStatus) {
            case "QUEUED", "RUNNING", "CANCELLING" -> "REPLYING";
            case "COMPLETED" -> "COMPLETED";
            case "FAILED" -> "FAILED";
            case "CANCELLED" -> "STOPPED";
            default -> "INTERRUPTED";
        };
    }

    /** 当前文本：轮次结束后取运行结果（finishChat 已写入员工消息与 result_text）；进行中为空（增量只经内存广播，不落库）。 */
    private String messageText(AgentRunEntity run) {
        if (run.messageId() == null || !TERMINAL.contains(run.status())) return "";
        if ("COMPLETED".equals(run.status()) && run.resultText() != null) return run.resultText();
        var message = mapper.findMessage(run.conversationId(), run.messageId());
        return message == null ? "" : message.content();
    }

    private record ThinkingSnapshot(String text, long durationMs) { }

    /** 兼容读取 CHAT_THINKING 中已明确公开的摘要，多条取最后一条。 */
    private ThinkingSnapshot persistedThinking(AgentRunEntity run) {
        String text = "";
        long durationMs = 0L;
        for (var event : mapper.listEvents(run.id())) {
            if (!"CHAT_THINKING".equals(event.kind())) continue;
            JsonNode payload = parse(event.payloadJson());
            if (!payload.path("publicSummary").asBoolean(false)) continue;
            String value = payload.path("text").asText("");
            if (!value.isBlank()) {
                text = value;
                durationMs = payload.path("durationMs").asLong(0L);
            }
        }
        return new ThinkingSnapshot(text, durationMs);
    }

    /** 已发生的活动：读该运行的 CHAT_ACTIVITY 事件（执行器每个工具活动同时广播与落库，每轮上限 200 条）。 */
    private List<Map<String, Object>> activities(AgentRunEntity run) {
        var result = new ArrayList<Map<String, Object>>();
        for (var event : mapper.listEvents(run.id())) {
            if (!"CHAT_ACTIVITY".equals(event.kind())) continue;
            JsonNode payload = parse(event.payloadJson());
            result.add(Map.of("kind", payload.path("kind").asText(""),
                    "label", payload.path("label").asText(""),
                    "detail", payload.path("detail").asText("")));
        }
        return result;
    }

    private JsonNode parse(String payload) {
        try {
            return new ObjectMapper().readTree(payload);
        } catch (RuntimeException ex) {
            return tools.jackson.databind.node.MissingNode.getInstance();
        }
    }

    @PreDestroy
    public void close() {
        pulses.shutdownNow();
    }
}
