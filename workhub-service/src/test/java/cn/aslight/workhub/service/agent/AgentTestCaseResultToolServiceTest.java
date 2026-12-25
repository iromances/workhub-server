package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-20：平台工具 report_test_case_results——只在测试执行的轮次可用，坏条目逐条拒绝，其余交给测试领域落库。 */
class AgentTestCaseResultToolServiceTest {
    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 12, 25, 9, 0);

    private final AgentMapper mapper = mock(AgentMapper.class);
    private final AgentMemoryRuntime memory = mock(AgentMemoryRuntime.class);
    private final AgentRunStore store = mock(AgentRunStore.class);
    private final TestCaseResultPort port = mock(TestCaseResultPort.class);
    private final AgentMemoryRuntime.Output output = mock(AgentMemoryRuntime.Output.class);
    private final AgentRunEntity run = new AgentRunEntity("run-1", "agent-1", "trigger", "tester", "{}", "{}", "{}", "RUNNING",
            1, 0, false, null, null, null, null, null, 0, CREATED, CREATED, "conversation-1", "message-1", null);
    private final AgentTestCaseResultToolService service =
            new AgentTestCaseResultToolService(mapper, memory, store, new ObjectMapper());

    @BeforeEach
    void setUp() {
        service.setTestCaseResultPort(port);
        when(memory.requireTool(AgentTestCaseResultToolService.TOOL)).thenReturn(output);
        when(output.run()).thenReturn(run);
        turn(AgentConversationEntity.TEST_EXECUTE);
    }

    @Test
    void onlyATestExecuteTurnMayReportResults() {
        turn(AgentConversationEntity.USER);

        AccessDeniedException ex = assertThrows(AccessDeniedException.class,
                () -> service.reportForChatTurn("[{\"caseId\":11,\"result\":\"PASS\"}]"));

        assertTrue(ex.getMessage().contains("只在测试轮次"));
        verifyNoInteractions(port, store);
    }

    @Test
    void malformedBatchesAreRefusedAsAWhole() {
        assertThrows(IllegalArgumentException.class, () -> service.reportForChatTurn(null));
        assertThrows(IllegalArgumentException.class, () -> service.reportForChatTurn("{}"));
        assertThrows(IllegalArgumentException.class, () -> service.reportForChatTurn("  "));

        StringBuilder tooMany = new StringBuilder("[");
        for (int i = 0; i < 501; i++) tooMany.append(i > 0 ? "," : "").append("{\"caseId\":").append(i).append(",\"result\":\"PASS\"}");
        IllegalArgumentException limit = assertThrows(IllegalArgumentException.class, () -> service.reportForChatTurn(tooMany.append("]").toString()));
        assertTrue(limit.getMessage().contains("最多回写 500 条"));

        verifyNoInteractions(port, store);
    }

    @Test
    void badItemsAreRefusedOneByOneAndTheRestAreHandedToTheTestDomain() {
        Path png = Path.of("attempt", "work", "shots", "a.png");
        Path txt = Path.of("attempt", "work", "notes.txt");
        when(output.resolve("shots/a.png")).thenReturn(png);
        when(output.resolve("notes.txt")).thenReturn(txt);
        when(output.read(any(), anyInt(), anyString())).thenReturn(new byte[]{1, 2, 3});
        when(port.report(eq(run), anyList())).thenReturn(Map.of("roundNo", "TR2026120001", "accepted", 3));

        Map<String, Object> outcome = service.reportForChatTurn("""
                [
                  {"caseId":"11","result":"pass"},
                  {"caseId":"12","result":"FAIL","reason":"按钮没反应"},
                  {"caseId":"abc","result":"PASS"},
                  {"caseId":"13","result":"FAIL"},
                  {"caseId":"14","result":"MAYBE","reason":"x"},
                  {"caseId":"15","result":"ERROR","reason":"没有账号","evidencePath":"notes.txt"},
                  {"caseId":"16","result":"FAIL","reason":"x","evidencePath":"shots/a.png"}
                ]
                """);

        assertEquals(7, outcome.get("submitted"));
        assertEquals(3, outcome.get("accepted"));
        assertEquals("TR2026120001", outcome.get("roundNo"));
        String refused = ((List<?>) outcome.get("rejected")).toString();
        assertTrue(refused.contains("caseId=abc") && refused.contains("caseId 必须是"), refused);
        assertTrue(refused.contains("caseId=13") && refused.contains("FAIL 必须写明原因"), refused);
        assertTrue(refused.contains("caseId=14") && refused.contains("result 只能是"), refused);
        assertTrue(refused.contains("caseId=15") && refused.contains("截图只支持"), refused);
        assertTrue(String.valueOf(outcome.get("note")).contains("不生成缺陷"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TestCaseResultPort.Result>> sent = ArgumentCaptor.forClass(List.class);
        verify(port).report(eq(run), sent.capture());
        assertEquals(List.of(11L, 12L, 16L), sent.getValue().stream().map(TestCaseResultPort.Result::caseId).toList());
        TestCaseResultPort.Result passed = sent.getValue().get(0);
        assertEquals("PASS", passed.result(), "结果大小写不敏感");
        assertEquals("", passed.reason());
        assertNull(passed.evidence());
        assertEquals("按钮没反应", sent.getValue().get(1).reason());
        TestCaseResultPort.Result withShot = sent.getValue().get(2);
        assertEquals("a.png", withShot.evidenceFileName());
        assertEquals("image/png", withShot.evidenceContentType());
        assertArrayEquals(new byte[]{1, 2, 3}, withShot.evidence());

        verify(store).recordToolEvent(eq("run-1"), eq("test-results:reported"), eq("TEST_RESULTS_REPORTED"), any());
    }

    @Test
    void unreadableScreenshotsAndOverlongReasonsDoNotSinkTheResult() {
        when(output.resolve("missing.png")).thenThrow(AgentMemoryException.denied());
        when(output.read(any(), anyInt(), anyString()))
                .thenThrow(AgentMemoryException.bad("文件超过 20MB 上限"))
                .thenReturn(new byte[]{9});
        when(port.report(eq(run), anyList())).thenReturn(Map.of("accepted", 1));

        Map<String, Object> first = service.reportForChatTurn(
                "[{\"caseId\":11,\"result\":\"FAIL\",\"reason\":\"x\",\"evidencePath\":\"missing.png\"},"
                        + "{\"caseId\":10,\"result\":\"PASS\"}]");
        assertEquals(2, first.get("submitted"));
        assertEquals(1, ((List<?>) first.get("rejected")).size(), "读不到的截图只拒这一条，同批其他结果照收");

        // 超过大小上限的截图同样只拒自己那一条；长理由截断后照收
        service.reportForChatTurn("[{\"caseId\":12,\"result\":\"FAIL\",\"reason\":\"x\",\"evidencePath\":\"shots/big.png\"},"
                + "{\"caseId\":13,\"result\":\"ERROR\",\"reason\":\"" + "因".repeat(3000) + "\"}]");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<TestCaseResultPort.Result>> sent = ArgumentCaptor.forClass(List.class);
        verify(port, times(2)).report(eq(run), sent.capture());
        assertEquals(List.of(10L), sent.getAllValues().get(0).stream().map(TestCaseResultPort.Result::caseId).toList());
        assertEquals(List.of(13L), sent.getAllValues().get(1).stream().map(TestCaseResultPort.Result::caseId).toList(),
                "截图超限的那条被拒，另一条照收");
        assertEquals(1000, sent.getAllValues().get(1).get(0).reason().length(), "员工给的理由按 1000 字截断");
    }

    private void turn(String source) {
        when(mapper.findConversation("conversation-1")).thenReturn(
                new AgentConversationEntity("conversation-1", "agent-1", "标题", null, null, 0, "tester", 0, CREATED, CREATED,
                        source, "TR2026120001"));
    }
}
