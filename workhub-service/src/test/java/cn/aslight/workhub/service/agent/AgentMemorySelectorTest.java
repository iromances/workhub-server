package cn.aslight.workhub.service.agent;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static cn.aslight.workhub.service.agent.AgentMemorySelector.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentMemorySelectorTest {
    private Source source(String name, String content) {
        var body = new AgentMemoryFiles.Body(name, "说明", "reference", content);
        return new Source(name + "/v1", name, false, () -> body);
    }

    @Test
    void exactMemoryAndPromptBudgetsIncludeSeparatorsAndMetadata() {
        int overhead = select(List.of(source("manual", "X")), "manual", 0).text().length() + 2 - 1;
        for (int size : List.of(15999, 16000, 16001)) {
            String value = "北区探针" + "🙂".repeat((size - overhead - 4) / 2)
                    + "a".repeat((size - overhead - 4) % 2);
            var selection = select(List.of(source("manual", value)), "北区探针", 0);
            assertEquals(size <= 16000 ? "FULL" : "SELECTED", selection.reason());
            if (size <= 16000) assertEquals(size, selection.text().length() + 2);
            assertTrue(selection.text().contains("北区探针") && selection.text().length() + 2 <= BUDGET);
            assertTrue(StandardCharsets.UTF_8.newEncoder().canEncode(selection.text()));
        }
        var small = List.of(source("a", "A"));
        for (int base : List.of(179900,179999,180000)) {
            String text = select(small, "a", base).text();
            assertTrue(base + (text.isBlank() ? 0 : 2 + text.length()) <= MAX_PROMPT);
        }
        var counter = new AtomicInteger();
        assertEquals("", select(List.of(new Source("x", "y", false, () -> {
            counter.incrementAndGet();
            throw new AssertionError();
        })), "x", 180001).text());
        assertEquals(0, counter.get());
    }

    @Test void repeatedHitsCannotCrowdOutAShortSourceAndPartialTokensAreIgnored() {
        var longText = source("a", ("release code " + "z".repeat(750) + "\n").repeat(320));
        var shortText = source("small", "release notice AZ-123");
        var result = select(List.of(longText, shortText), "release code notice", 0);
        assertTrue(result.text().contains("AZ-123"));
        assertEquals(2, result.refs().size());
        assertTrue(result.text().length() + 2 <= BUDGET);
        for (String query : List.of("data", "ease", "cod", "ice", "z", "what is the")) {
            assertEquals("NO_MATCH", select(List.of(longText, shortText), query, 0).reason(), query);
        }
        assertTrue(select(List.of(longText), "A", 0).text().contains("release code"));
    }

    @Test void oversizedIndexAndUnicodeBoundaryStillKeepExactHitsAndReferences() {
        var sources = new java.util.ArrayList<Source>();
        for (int i = 0; i < 480; i++) sources.add(source("operator_" + i, "常规检查".repeat(8)));
        sources.add(source("edge", "🙂".repeat(509) + "应急预案 GOLD-124 " + "🙂".repeat(513)));
        var selection = select(sources, "应急预案", 0);
        assertTrue(selection.text().contains("GOLD-124"));
        assertEquals(List.of("edge/v1"), selection.refs());
        assertTrue(StandardCharsets.UTF_8.newEncoder().canEncode(selection.text()));
        assertEquals("NO_ROOM", select(sources, "应急预案", 179950).reason());
    }

    @Test
    void findAnswersAcrossWindowsAndNearTailWithoutFileTools() {
        var sources = List.of(source("manual", "文".repeat(1019) + "晨班交接代号 MANGO" +
                "🙂".repeat(10000) + "北区探针复核标记 KIWI"), source("brief", "东区网络标记 LEMON"));
        for (String[] pair : List.of(new String[]{"请问晨班交接代号是什么", "MANGO"},
                new String[]{"北区探针复核标记", "KIWI"}, new String[]{"东区网络标记", "LEMON"})) {
            String result = select(sources, pair[0], 0).text();
            assertTrue(result.contains(pair[1]), pair[1]);
            assertFalse(result.contains("按文件名"));
            assertEquals(result, select(sources.reversed(), pair[0], 0).text());
        }
        assertEquals("NO_MATCH", select(sources, "未命中题目", 0).reason());
        assertEquals("EMPTY", select(List.of(), "空工位", 0).reason());
    }
}
