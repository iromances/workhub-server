package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentChatProcess;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** v2 会话过程。订阅先于快照，内存通知只负责唤醒读取，数据库的 ordinal 决定顺序。 */
@Service
public class AgentProcessStream {
    private static final Logger log = LoggerFactory.getLogger(AgentProcessStream.class);
    private static final Set<String> ACTIVE = Set.of("QUEUED", "RUNNING", "CANCELLING");
    @org.springframework.beans.factory.annotation.Autowired
    private AgentChatControl control;
    private final AgentMapper mapper;
    private final AgentChatStreamService streams;
    private final AgentRunEventBroadcaster broadcaster;
    private final ObjectMapper json;
    private final boolean enabled;
    private final Map<String, Set<Connection>> connections = new ConcurrentHashMap<>();
    private final Set<String> checking = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("agent-progress-check").factory());

    public AgentProcessStream(AgentMapper mapper, AgentChatStreamService streams,
                              AgentRunEventBroadcaster broadcaster, ObjectMapper json,
                              @Value("${workhub.agent.chat-progress:true}") boolean enabled) {
        this.mapper = mapper;
        this.streams = streams;
        this.broadcaster = broadcaster;
        this.json = json;
        this.enabled = enabled;
        timer.scheduleWithFixedDelay(this::poll, 2, 2, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(AgentProcessMetric::report, 1, 1, TimeUnit.MINUTES);
    }

    private AgentRunEntity authorize(String agent, String conversation, String id, String user) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("缺少对话轮次");
        return streams.authorizedRun(agent, conversation, id, user);
    }

    public AgentChatProcess.Page page(String agent, String conversation, String id, String user,
                                      long after, int limit, Long through) {
        return read(authorize(agent, conversation, id, user), after, limit, through);
    }

    private AgentChatProcess.Page read(AgentRunEntity run, long after, int limit, Long through) {
        long latest = mapper.processThrough(run.id());
        long upper = through == null ? latest : through;
        if (limit < 1 || limit > 100 || after < 0 || after > upper || upper > latest) {
            throw new IllegalArgumentException("无效的过程游标或页大小，请重新加载该轮过程");
        }
        var events = mapper.listProcessSteps(run.id(), after, upper, limit + 1);
        var steps = new ArrayList<AgentChatProcess.Step>();
        boolean incomplete = mapper.findEventByKey(run.id(), AgentProcessEvent.INCOMPLETE) != null;
        boolean more = events.size() > limit;
        long next = upper;
        for (int i = 0; i < Math.min(events.size(), limit); i++) {
            var event = events.get(i);
            if (more) next = event.ordinal();
            try {
                steps.add(json.readValue(event.payloadJson(), AgentProcessEvent.class).view(run, event));
            } catch (RuntimeException ex) {
                incomplete = true;
                AgentProcessMetric.READ_FAILURE.increment();
                log.warn("无法读取会话步骤 runId={}, ordinal={}", run.id(), event.ordinal());
            }
        }
        return new AgentChatProcess.Page(run.id(), run.messageId(), steps, next, upper, more, incomplete,
                run.status(), run.elapsedMillis());
    }

    public SseEmitter stream(String agent, String conversation, String id, String user, long after) {
        var run = authorize(agent, conversation, id, user);
        long latest = mapper.processThrough(id);
        if (mapper.findConversation(conversation).isSystem() || (latest == 0 && (!enabled
                || run.externalHandle() != null || !ACTIVE.contains(run.status())))) {
            return streams.stream(agent, conversation, id, user);
        }
        if (after < 0 || after > latest) throw new IllegalArgumentException("无效的过程游标");
        var emitter = new SseEmitter(0L);
        var connection = new Connection(run, user, after, new AgentChatStreamService.SseEmitterWire(emitter));
        emitter.onCompletion(connection::close);
        emitter.onTimeout(connection::close);
        emitter.onError(ex -> connection.close());
        connection.open();
        return emitter;
    }

    /** 只为有订阅者的轮次查一次水位。即使执行和 MCP 在不同实例，也能补齐中间步骤。 */
    void poll() {
        connections.forEach((id, listeners) -> {
            if (!checking.add(id)) return;
            Thread.startVirtualThread(() -> {
                try {
                    var run = mapper.findRun(id);
                    long latest = mapper.processThrough(id);
                    long revision = control == null ? 0 : mapper.feedbackRevision(id);
                    for (var connection : listeners) {
                        if (!connection.lastStatus.isEmpty() && latest > connection.after && !connection.sending.get()) {
                            AgentProcessMetric.POLL_RECOVERY.increment();
                        }
                        if (run == null || latest > connection.after || !ACTIVE.contains(run.status())
                                || !run.status().equals(connection.lastStatus) || revision != connection.feedbackRevision || connection.needsHeartbeat()) {
                            connection.signal();
                        }
                    }
                } catch (RuntimeException ex) {
                    log.warn("会话过程检查失败 runId={}", id);
                    listeners.forEach(Connection::signal);
                } finally {
                    checking.remove(id);
                }
            });
        });
    }

    /** 一个客户端只有一个发送者、一个脏标记和一份最新正文。慢客户端不能占住 CLI / MCP 工作线程。 */
    final class Connection {
        private final String agent;
        private final String conversation;
        private final String id;
        private final String user;
        private final String message;
        private final AgentChatStreamService.Wire wire;
        private final AtomicBoolean dirty = new AtomicBoolean();
        private final AtomicBoolean checkSteps = new AtomicBoolean(true);
        private final AtomicBoolean sending = new AtomicBoolean();
        private final AtomicReference<String> delta = new AtomicReference<>();
        private final AtomicReference<String> phase = new AtomicReference<>();
        private volatile long after;
        private volatile long feedbackRevision;
        private boolean incomplete;
        private volatile cn.aslight.workhub.model.agent.AgentChatFeedback lastFeedback;
        private volatile String lastStatus = "";
        private volatile long heartbeat = System.nanoTime();
        private volatile boolean closed;
        private volatile AgentRunEventBroadcaster.Subscription subscription;

        Connection(AgentRunEntity run, String user, long after, AgentChatStreamService.Wire wire) {
            this.agent = run.agentId();
            this.conversation = run.conversationId();
            this.id = run.id();
            this.message = run.messageId();
            this.user = user;
            this.after = after;
            this.wire = wire;
        }

        synchronized void open() {
            if (closed) return;
            subscription = broadcaster.subscribe(id, event -> {
                if (closed) return;
                switch (event.name()) {
                    case "delta" -> {
                        if (message.equals(event.payload().get("messageId"))
                                && delta.getAndSet((String) event.payload().get("text")) == null) {
                            timer.schedule(() -> wake(false), 100, TimeUnit.MILLISECONDS);
                        }
                    }
                    case "phase" -> {
                        phase.set((String) event.payload().get("label"));
                        wake(false);
                    }
                    case "feedback", "stepReady", "done" -> {
                        phase.set(null);
                        signal();
                    }
                    default -> { }
                }
            });
            connections.compute(id, (key, group) -> {
                if (group == null) group = ConcurrentHashMap.newKeySet();
                group.add(this);
                return group;
            });
            signal();
        }

        private boolean needsHeartbeat() {
            return System.nanoTime() - heartbeat >= TimeUnit.SECONDS.toNanos(12);
        }

        void signal() {
            wake(true);
        }

        private void wake(boolean refresh) {
            if (closed) return;
            if (refresh) checkSteps.set(true);
            dirty.set(true);
            if (!sending.compareAndSet(false, true)) return;
            Thread.startVirtualThread(() -> {
                try {
                    while (!closed && dirty.getAndSet(false)) drain();
                } catch (AccessDeniedException | IllegalArgumentException denied) {
                    AgentProcessMetric.DENIED.increment();
                    send("error", Map.of("code", "ACCESS_REVOKED", "message", "当前会话不可访问"));
                    complete();
                } catch (RuntimeException failure) {
                    AgentProcessMetric.READ_FAILURE.increment();
                    log.warn("会话过程连接中断 runId={}, type={}", id, failure.getClass().getSimpleName());
                    complete();
                } finally {
                    sending.set(false);
                    if (dirty.get() && !closed) wake(false);
                }
            });
        }

        private void drain() {
            boolean refresh = checkSteps.getAndSet(false);
            var run = authorize(agent, conversation, id, user);
            boolean terminal = !ACTIVE.contains(run.status());
            String text = delta.getAndSet(null);
            String hint = phase.getAndSet(null);
            // 仅有正文或临时阶段变化仍要重新鉴权，但不必每次查询事件水位和分页。
            if (!refresh && !terminal && run.status().equals(lastStatus) && !needsHeartbeat()) {
                sendTransient(hint, text);
                return;
            }
            var page = read(run, after, 100, null);
            boolean changed = !incomplete && page.incomplete();
            incomplete |= page.incomplete();
            if (lastStatus.isEmpty() || !lastStatus.equals(run.status()) || changed) {
                var live = broadcaster.liveState(id);
                if (live != null) text = live.text();
                if (terminal) text = run.resultText();
                if (!send("snapshot", Map.of("processVersion", 2, "runId", id, "messageId", message,
                        "status", AgentConversationService.messageStatus(run.status()), "runStatus", run.status(),
                        "text", text == null ? "" : text, "through", page.through(),
                        "incomplete", incomplete, "elapsedMillis", run.elapsedMillis()))) return;
                lastStatus = run.status();
                text = null;
            }
            if (control != null && (refresh || terminal)) {
                // 先读版本再读正文，期间提交的变化由下一次轮询兜底。
                long revision = mapper.feedbackRevision(id);
                var feedback = terminal || revision != feedbackRevision ? control.feedback(id, run.status()) : null;
                feedbackRevision = revision;
                if (feedback != null && !feedback.equals(lastFeedback)) {
                    if (!send("feedback", Map.of("messageId", message,"runId",id,"feedback",feedback))) return;
                    lastFeedback = feedback;
                }
            }
            for (;;) {
                for (var step : page.steps()) if (!send("step", step)) return;
                after = page.nextAfter();
                if (!page.hasMore() || closed) break;
                page = read(authorize(agent, conversation, id, user), after, 100, page.through());
                incomplete |= page.incomplete();
            }
            if (!terminal && !sendTransient(hint, text)) return;
            if (terminal) {
                send("done", Map.of("runId", id, "messageId", message, "status", AgentConversationService.messageStatus(run.status()),
                        "through", after, "incomplete", incomplete, "elapsedMillis", run.elapsedMillis()));
                complete();
            } else if (needsHeartbeat()) {
                heartbeat = System.nanoTime();
                if (!send("heartbeat", Map.of("runId", id, "through", after))) complete();
            }
        }

        private boolean sendTransient(String hint, String text) {
            if (hint != null && !send("phase", Map.of("runId", id, "messageId", message, "label", hint))) return false;
            return text == null || send("delta", Map.of("runId", id, "messageId", message, "text", text));
        }

        private boolean send(String name, Object payload) {
            if (closed) return false;
            if (wire.event(name, payload)) return true;
            AgentProcessMetric.NOTIFY_FAILURE.increment();
            complete();
            return false;
        }

        private void complete() {
            close();
            wire.complete();
        }

        synchronized void close() {
            if (closed) return;
            closed = true;
            if (subscription != null) subscription.close();
            connections.computeIfPresent(id, (key, group) -> {
                group.remove(this);
                return group.isEmpty() ? null : group;
            });
        }
    }

    @PreDestroy
    public void close() {
        timer.shutdownNow();
        connections.values().forEach(group -> group.forEach(Connection::complete));
    }
}
