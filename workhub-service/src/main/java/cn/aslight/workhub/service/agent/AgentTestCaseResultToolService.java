package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 平台工具 {@code report_test_case_results}（REQ-e28a2785，Design 3.5 ④）：数字员工在测试轮次的自动执行里回写用例结果。
 *
 * <p>只有本次运行的来源是 {@code TEST_EXECUTE} 时可用，别的会话调用直接拒绝。这里只做和员工工作目录有关的事：
 * 定位本轮、读参数、取工作目录里的截图；哪条用例属于哪一轮、一条只能回写一次，由 {@link TestCaseResultPort} 的实现把关。</p>
 */
@Service
public class AgentTestCaseResultToolService {
    static final String TOOL = "report_test_case_results";
    private static final int MAX_ITEMS = 500;
    private static final int MAX_REASON_CHARS = 1000;
    private static final String EVIDENCE_LIMIT = "20MB";
    private static final long MAX_EVIDENCE_BYTES = 20L * 1024 * 1024;
    private static final Set<String> RESULTS = Set.of("PASS", "FAIL", "SKIPPED", "ERROR");
    private static final Map<String, String> IMAGE_TYPES = Map.of("png", "image/png", "jpg", "image/jpeg", "jpeg", "image/jpeg",
            "gif", "image/gif", "webp", "image/webp", "bmp", "image/bmp");

    private final AgentMapper mapper;
    private final AgentMemoryRuntime memory;
    private final AgentRunStore store;
    private final ObjectMapper json;
    private TestCaseResultPort port;

    @Autowired
    public AgentTestCaseResultToolService(AgentMapper mapper, AgentMemoryRuntime memory, AgentRunStore store, ObjectMapper json) {
        this.mapper = mapper;
        this.memory = memory;
        this.store = store;
        this.json = json;
    }

    /** 回写入口由测试领域提供；没提供时这个工具不装配。 */
    @Autowired(required = false)
    public void setTestCaseResultPort(TestCaseResultPort port) {
        this.port = port;
    }

    /** 回写和留痕在同一个事务里：测试领域没落库，就不会留下「已回写」的事件。 */
    @Transactional
    public Map<String, Object> reportForChatTurn(String resultsJson) {
        var output = memory.requireTool(TOOL);
        AgentRunEntity run = output.run();
        var conversation = mapper.findConversation(run.conversationId());
        if (conversation == null || !AgentConversationEntity.TEST_EXECUTE.equals(conversation.source())) {
            throw new AccessDeniedException("回写测试用例结果只在测试轮次的自动执行里可用");
        }
        JsonNode items = json.readTree(resultsJson == null || resultsJson.isBlank() ? "[]" : resultsJson);
        if (!items.isArray() || items.isEmpty()) throw new IllegalArgumentException("results 不能为空");
        if (items.size() > MAX_ITEMS) throw new IllegalArgumentException("一次最多回写 " + MAX_ITEMS + " 条");

        List<TestCaseResultPort.Result> results = new ArrayList<>();
        List<Map<String, Object>> rejected = new ArrayList<>();
        for (JsonNode item : items) {
            try {
                results.add(toResult(output, item));
            } catch (IllegalArgumentException ex) {
                rejected.add(Map.of("caseId", item.path("caseId").asText(), "reason", ex.getMessage()));
            }
        }
        Map<String, Object> outcome = new LinkedHashMap<>();
        if (!results.isEmpty()) outcome.putAll(port.report(run, results));
        List<Map<String, Object>> refused = new ArrayList<>();
        if (outcome.get("rejected") instanceof List<?> handled) {
            for (Object entry : handled) refused.add(castMap(entry));
        }
        refused.addAll(rejected);
        outcome.put("submitted", items.size());
        outcome.put("rejected", refused);
        outcome.put("note", "执行出错的用例交回人工处理，不算失败、不生成缺陷；需要提缺陷的由测试同学看过结果后再提");
        store.recordToolEvent(run.id(), "test-results:reported", "TEST_RESULTS_REPORTED",
                Map.of("submitted", items.size(), "rejected", refused.size()));
        return outcome;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object entry) {
        return entry instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of("reason", String.valueOf(entry));
    }

    private TestCaseResultPort.Result toResult(AgentMemoryRuntime.Output output, JsonNode item) {
        if (!item.isObject()) throw new IllegalArgumentException("每条结果是一个对象");
        String caseText = item.path("caseId").asText("");
        if (!caseText.matches("\\d{1,18}")) throw new IllegalArgumentException("caseId 必须是任务里给出的用例编号");
        String result = item.path("result").asText("").trim().toUpperCase(Locale.ROOT);
        if (!RESULTS.contains(result)) throw new IllegalArgumentException("result 只能是 PASS、FAIL、SKIPPED、ERROR");
        String reason = cut(item.path("reason").asText("").trim(), MAX_REASON_CHARS);
        if (!"PASS".equals(result) && reason.isEmpty()) throw new IllegalArgumentException(result + " 必须写明原因");
        String path = item.path("evidencePath").asText("").trim();
        if (path.isEmpty()) return new TestCaseResultPort.Result(Long.parseLong(caseText), result, reason, null, null, null);
        Path file = output.resolve(path);
        byte[] content = output.read(file, (int) MAX_EVIDENCE_BYTES, EVIDENCE_LIMIT);
        String type = IMAGE_TYPES.get(extension(file.getFileName().toString()));
        if (type == null) throw new IllegalArgumentException("截图只支持 png、jpg、gif、webp、bmp");
        return new TestCaseResultPort.Result(Long.parseLong(caseText), result, reason, file.getFileName().toString(), type, content);
    }

    private static String extension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** AI 给的文本是不可信文本：入库前按长度截断。 */
    static String cut(String text, int max) {
        String normalized = text.replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "").strip();
        return normalized.length() <= max ? normalized : normalized.substring(0, max);
    }
}
