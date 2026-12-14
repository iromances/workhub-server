package cn.aslight.workhub.service.agent;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * REQ-5e0a9e11 T-05：对话轮次运行事件的内存 pub/sub，按 runId 订阅与发布。
 * 只承载在线 SSE 推送：事件不落库（工具活动经 {@code AgentRunStore.record} 的 CHAT_ACTIVITY 事件持久），
 * 发布失败不影响执行（订阅方异常被吞掉并移除失效连接）；数据库仍是运行状态的唯一真相，
 * 跨实例时本实例无发布者，SSE 侧由心跳查库合成收尾（见 {@link AgentChatStreamService}）。
 */
@Component
public class AgentRunEventBroadcaster {
    /** SSE 事件名与负载字段（前端按此消费）：delta={messageId,text}、thinking={messageId,text,durationMs}、activity={messageId,activity:{kind,label,detail}}、done={messageId,status}、error={message}。 */
    public record ChatEvent(String name, Map<String, Object> payload) {
        public static ChatEvent delta(String messageId, String text) {
            return new ChatEvent("delta", Map.of("messageId", messageId, "text", text));
        }

        public static ChatEvent thinking(String messageId, String text, long durationMs) {
            return new ChatEvent("thinking", Map.of("messageId", messageId, "text", text, "durationMs", durationMs));
        }

        public static ChatEvent activity(String messageId, String kind, String label, String detail) {
            return new ChatEvent("activity", Map.of("messageId", messageId,
                    "activity", Map.of("kind", kind, "label", label, "detail", detail == null ? "" : detail)));
        }

        public static ChatEvent done(String messageId, String status) {
            return new ChatEvent("done", Map.of("messageId", messageId, "status", status));
        }

        public static ChatEvent error(String message) {
            return new ChatEvent("error", Map.of("message", message));
        }
    }

    /** 运行中轮次的实时文本与思维链快照：供页面刷新重连 SSE 时立即补回当前进度。 */
    public record LiveState(String text, String thinking, long thinkingDurationMs) { }

    public interface Subscription extends AutoCloseable {
        @Override void close();
    }

    /** 本实例正在执行的对话轮次（发布者在线标记）：SSE 心跳据此判断“终态但等不到 done”是否需要查库兜底。 */
    private final Set<String> localPublishers = ConcurrentHashMap.newKeySet();
    private final Map<String, LiveState> liveStates = new ConcurrentHashMap<>();
    private final Map<String, List<Consumer<ChatEvent>>> subscribers = new ConcurrentHashMap<>();

    /** 标记本实例开始/结束某一对话轮次的执行（执行器在入口与 finally 调用）。 */
    public void executing(String runId, boolean started) {
        if (runId == null) return;
        if (started) {
            localPublishers.add(runId);
            liveStates.put(runId, new LiveState("", "", 0L));
        } else {
            localPublishers.remove(runId);
            liveStates.remove(runId);
        }
    }

    /** 本实例是否有该运行的活跃发布者。 */
    public boolean isExecutingLocally(String runId) {
        return localPublishers.contains(runId);
    }

    /** 运行中轮次的最新实时文本与思维链快照（未在本实例执行或已结束时为 null）。 */
    public LiveState liveState(String runId) {
        return runId == null ? null : liveStates.get(runId);
    }

    public Subscription subscribe(String runId, Consumer<ChatEvent> listener) {
        var listeners = subscribers.computeIfAbsent(runId, key -> new CopyOnWriteArrayList<>());
        listeners.add(listener);
        return () -> {
            listeners.remove(listener);
            if (listeners.isEmpty()) subscribers.remove(runId, listeners);
        };
    }

    /** 发布事件：同步更新内存实时快照，再推给订阅方；任何订阅方失败只移除该订阅方，不影响执行线程。 */
    public void publish(String runId, ChatEvent event) {
        if (runId == null || event == null) return;
        if ("delta".equals(event.name())) {
            String text = String.valueOf(event.payload().getOrDefault("text", ""));
            liveStates.compute(runId, (k, prev) -> prev == null ? new LiveState(text, "", 0L)
                    : new LiveState(text, prev.thinking(), prev.thinkingDurationMs()));
        } else if ("thinking".equals(event.name())) {
            String thinking = String.valueOf(event.payload().getOrDefault("text", ""));
            long durationMs = event.payload().get("durationMs") instanceof Number n ? n.longValue() : 0L;
            liveStates.compute(runId, (k, prev) -> prev == null ? new LiveState("", thinking, durationMs)
                    : new LiveState(prev.text(), thinking, durationMs));
        }
        var listeners = subscribers.get(runId);
        if (listeners == null) return;
        for (var listener : listeners) {
            try {
                listener.accept(event);
            } catch (RuntimeException ex) {
                listeners.remove(listener);
            }
        }
    }
}
