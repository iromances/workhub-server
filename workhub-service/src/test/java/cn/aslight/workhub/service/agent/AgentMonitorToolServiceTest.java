package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentMonitorRunMapper;
import cn.aslight.workhub.dao.ops.AccountingMonitorMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.ops.AccountingManualRunRequest;
import cn.aslight.workhub.model.ops.AccountingMonitorConfigEntity;
import cn.aslight.workhub.model.ops.AccountingResultEntity;
import cn.aslight.workhub.model.ops.AccountingRunDetailResponse;
import cn.aslight.workhub.model.ops.AccountingRunEntity;
import cn.aslight.workhub.service.ops.AccountingMonitorService;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class AgentMonitorToolServiceTest {
    @Test
    void missingResultEventIsRecoveredFromLinkedBatchWithoutResubmitting() {
        var mapper = mock(AgentMapper.class);
        var store = mock(AgentRunStore.class);
        var configs = mock(AccountingMonitorMapper.class);
        var monitors = mock(AccountingMonitorService.class);
        var links = mock(AgentMonitorRunMapper.class);
        var manager = mock(PlatformTransactionManager.class);
        when(manager.getTransaction(any())).thenAnswer(invocation -> new SimpleTransactionStatus());
        var service = new AgentMonitorToolService(mapper, store, mock(AgentAccessService.class), configs,
                monitors, links, new TransactionTemplate(manager));

        var turn = mock(AgentRunEntity.class);
        when(turn.id()).thenReturn("turn-1");
        when(mapper.listActiveRunAgentIds()).thenReturn(List.of("employee"));
        when(mapper.listActiveRunsByAgent("employee")).thenReturn(List.of(turn));
        when(store.toolContext("turn-1")).thenReturn(new AgentToolContext("turn-1", "employee", "tester", null, null));
        var config = mock(AccountingMonitorConfigEntity.class);
        when(config.businessLineCode()).thenReturn("BL000008");
        when(config.environmentCode()).thenReturn("PROD");
        when(configs.findById(7L)).thenReturn(config);
        when(configs.lockConfig(7L)).thenReturn(7L);

        var date = LocalDate.of(2026, 11, 5);
        var request = new AccountingManualRunRequest(7L, date, "turn-1");
        var batch = mock(AccountingRunEntity.class);
        when(batch.id()).thenReturn(700L);
        when(batch.status()).thenReturn("FAILED");
        when(batch.runNo()).thenReturn("AS700");
        var rule = mock(AccountingResultEntity.class);
        when(rule.status()).thenReturn("FAILED");
        when(monitors.submitAgent(request, "tester")).thenReturn(batch);
        when(links.find("turn-1", 7L)).thenReturn(null, 700L);
        when(monitors.detail(700L)).thenReturn(new AccountingRunDetailResponse(batch, List.of(rule)));

        // 关联已提交，首次记录结果事件时中断。同一轮次重试须回读原批次的实际失败状态。
        var interrupted = new IllegalStateException("记录结果事件中断");
        when(store.recordToolEvent(eq("turn-1"), eq("monitor:7:result"), eq("BUSINESS_MONITOR_RESULT"), any()))
                .thenThrow(interrupted).thenReturn(null);
        assertSame(interrupted, assertThrows(IllegalStateException.class, () -> service.runForChatTurn(7L, date)));
        var result = service.runForChatTurn(7L, date);

        assertEquals(700L, result.get("monitorRunId"));
        assertEquals(true, result.get("completed"));
        assertEquals("FAILED", result.get("status"));
        var rules = (List<?>) result.get("rules");
        assertEquals("FAILED", ((Map<?, ?>) rules.getFirst()).get("status"));
        verify(monitors).submitAgent(request, "tester");
        verify(links).insert("turn-1", 7L, 700L);
        verify(monitors, times(2)).detail(700L);
        verify(store, times(2)).recordToolEvent(eq("turn-1"), eq("monitor:7:result"), eq("BUSINESS_MONITOR_RESULT"), any());
        verifyNoMoreInteractions(monitors);
    }
}
