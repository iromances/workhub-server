package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentEventEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 轮次事件的序号（REQ-8537152e v1.7，AC-38）：对话内工具留痕与对话活动并发写入时，撞上 uk_agent_event_order 的一侧
 * 改用加锁读取最新已提交的序号重取。2026-12-20 批次 #28 与保费分期的补跑里，submit_report 都因此整笔回滚。
 */
class AgentRunStoreTest {
    private static final String RUN = "run-1";
    private static final String KEY = "report:submitted";

    private final AgentMapper mapper = mock(AgentMapper.class);
    private final ObjectMapper json = new ObjectMapper();
    private final AgentRunStore store = new AgentRunStore(mapper, json, mock(AgentAccessService.class),
            new AgentToolData(json), mock(AiProviderConfigService.class), new AgentCliProcessProbe());

    /** 序号是 taken 的那一次插入被拒：模拟同一刻另一条连接已提交了同号的活动事件。 */
    private void rejectOrdinal(long taken) {
        doAnswer(call -> {
            AgentEventEntity event = call.getArgument(0);
            if (event.ordinal() == taken) throw new DuplicateKeyException("Duplicate entry '" + RUN + "-" + taken
                    + "' for key 'pm_agent_event.uk_agent_event_order'");
            return 1;
        }).when(mapper).insertEvent(any());
    }

    @Test
    void aToolEventThatHitsAConcurrentWritersOrdinalIsRetakenWithALockingRead() {
        when(mapper.findEventByKey(RUN, KEY)).thenReturn(null);
        when(mapper.nextEventOrdinal(RUN)).thenReturn(51L);
        when(mapper.nextEventOrdinalForUpdate(RUN)).thenReturn(52L);
        rejectOrdinal(51);

        AgentEventEntity event = store.recordToolEvent(RUN, KEY, "REPORT_SUBMITTED", Map.of("title", "保费分期巡检报告"));

        assertEquals(52L, event.ordinal());
        assertEquals(KEY, event.eventKey());
        verify(mapper, times(2)).insertEvent(any());
    }

    @Test
    void theRetryIsGivenUpAfterTwoMoreAttemptsAndTheErrorIsNotSwallowed() {
        when(mapper.findEventByKey(RUN, KEY)).thenReturn(null);
        when(mapper.nextEventOrdinal(RUN)).thenReturn(51L);
        when(mapper.nextEventOrdinalForUpdate(RUN)).thenReturn(52L, 53L);
        doAnswer(call -> { throw new DuplicateKeyException("Duplicate entry"); }).when(mapper).insertEvent(any());

        assertThrows(DuplicateKeyException.class, () -> store.recordToolEvent(RUN, KEY, "REPORT_SUBMITTED", Map.of()));

        verify(mapper, times(3)).insertEvent(any());
        verify(mapper, times(2)).nextEventOrdinalForUpdate(RUN);
    }

    @Test
    void anExistingEventWithTheSameKeyIsReturnedWithoutWritingAgain() {
        AgentEventEntity existing = new AgentEventEntity("e1", RUN, KEY, 7, "REPORT_SUBMITTED", "{}", "agent-runtime", LocalDateTime.now(ZoneOffset.UTC));
        when(mapper.findEventByKey(RUN, KEY)).thenReturn(existing);

        assertSame(existing, store.recordToolEvent(RUN, KEY, "REPORT_SUBMITTED", Map.of()));
        verify(mapper, never()).insertEvent(any());
    }

    /** 执行器自己的留痕（对话活动走这一条）同样会撞：对话活动先到、工具后提交时输的是这一侧。 */
    @Test
    void anExecutorEventThatHitsTheOrdinalTakenByAToolEventIsRetakenToo() {
        when(mapper.lockRun(RUN)).thenReturn(new AgentRunEntity(RUN, "agent-1", "trigger", "owner-a", "{}", "{}", "{}", "RUNNING",
                0, 0, false, "owner-a", LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5), null, null, null, 0,
                LocalDateTime.of(2026, 12, 20, 6, 0), LocalDateTime.of(2026, 12, 20, 6, 0), "conv-1", "msg-1", null));
        when(mapper.findEventByKey(RUN, "chat:a1:activity:1")).thenReturn(null);
        when(mapper.nextEventOrdinal(RUN)).thenReturn(9L);
        when(mapper.nextEventOrdinalForUpdate(RUN)).thenReturn(10L);
        rejectOrdinal(9);

        store.record(RUN, "owner-a", "chat:a1:activity:1", "CHAT_ACTIVITY", Map.of("label", "mcp__workhub_task__submit_report"));

        verify(mapper, times(2)).insertEvent(any());
    }
}
