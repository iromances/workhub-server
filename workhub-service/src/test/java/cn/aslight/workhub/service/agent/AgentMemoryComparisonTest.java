package cn.aslight.workhub.service.agent;

import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.function.Supplier;

import static cn.aslight.workhub.service.agent.AgentMemoryFiles.*;
import static cn.aslight.workhub.service.agent.AgentMemorySelector.*;
import static org.junit.jupiter.api.Assertions.*;

/** T30 仅比较同一份已授权合成语料的选取和格式化，不含数据库、文件系统、网络或生成时间。 */
class AgentMemoryComparisonTest {
    private record Sample(String question, Set<String> expected) {}
    private record Response(String section, Set<String> refs) {}
    private record Rendered(String name, String markdown) {}

    private static final List<Body> CORPUS = List.of(
            new Body("manual", "操作手册", null, "通".repeat(1020) + "晨班交接 OPAL-17 "
                    + "填".repeat(20_000) + "北区探针 KIWI-21"),
            new Body("incident", "应急记录", null, "开关编号 PINE-84"),
            new Body("schedule", "值班表", null, "周末轮值 PEAR-60"),
            new Body("devices", "设备台账", null, "终端映射 AGATE-88"),
            new Body("dispatch", "调拨说明", null, "EastHub MINT-33"),
            new Body("a", "标签", null, "杏色 ORANGE-41"));
    private static final Map<String,String> ANSWERS = Map.of("晨班交接", "OPAL-17", "北区探针", "KIWI-21",
            "开关编号", "PINE-84", "请问周末轮值是什么", "PEAR-60", "终端映射", "AGATE-88",
            "EASTHUB", "MINT-33", "a", "ORANGE-41");
    private static final List<Sample> DATA = List.of(
            new Sample("晨班交接", Set.of("manual/v1")),
            new Sample("北区探针", Set.of("manual/v1")),
            new Sample("开关编号", Set.of("incident/v1")),
            new Sample("请问周末轮值是什么", Set.of("schedule/v1")),
            new Sample("终端映射", Set.of("devices/v1")),
            new Sample("EASTHUB", Set.of("dispatch/v1")),
            new Sample("a", Set.of("a/v1")),
            new Sample("开关编号和北区探针", Set.of("incident/v1", "manual/v1")),
            new Sample("data", Set.of()), new Sample("不存在的颜色", Set.of()));
    private final List<Source> visible = CORPUS.stream().map(b -> new Source(b.name() + "/v1", b.name(), false, () -> b)).toList();
    private final List<Rendered> prior = CORPUS.stream().map(b -> new Rendered(b.name(), utf8(b.markdown(b.name())))).toList();
    private final String index = "# Memory Index\n" + String.join("", CORPUS.stream().map(b -> b.indexLine(b.name())).toList()) + "\n";

    /** 基线 24cba7a 的 injectionSection 分支。按正文命中判分，只有索引不记为命中。 */
    private Response baseline() {
        var bodies = new StringBuilder();
        int total = index.length();
        for (var item : prior) {
            bodies.append("\n----- ").append(item.name()).append(".md -----\n").append(item.markdown());
            total += item.markdown().length();
        }
        if (total > BUDGET) return new Response("## 长期记忆\n以下为该数字员工的长期记忆索引；条目总量超过注入预算，此处仅注入索引，"
                + "需要详情时可按文件名读取记忆目录中的对应文件。\n\n" + index, Set.of());
        return new Response("## 长期记忆\n以下为该数字员工的长期记忆（平台记忆目录，跨会话可用）。\n\n" + index + bodies,
                Set.copyOf(visible.stream().map(Source::ref).toList()));
    }

    private Response current(Sample sample, int base) {
        var selected = select(visible, sample.question(), base);
        return new Response(selected.text(), Set.copyOf(selected.refs()));
    }

    private static class Stats {
        int expected, returned, extra, missing, chars, max;
        List<Long> ns = new ArrayList<>();
        void record(Supplier<Response> supplier, Sample sample, boolean measured, boolean current) {
            long from = System.nanoTime();
            var r = supplier.get();
            long elapsed = System.nanoTime() - from;
            String prompt = AgentChatExecutionService.composePrompt("合成指引", r.section(), "", sample.question());
            if (current) {
                assertEquals(sample.expected(), r.refs(), sample.question());
                String answer = ANSWERS.get(sample.question());
                if (answer != null) assertTrue(prompt.contains(answer));
                if (r.refs().size() == 2) assertTrue(prompt.contains("KIWI-21") && prompt.contains("PINE-84"));
                assertFalse(prompt.contains("仅注入索引"));
                assertTrue(prompt.length() <= MAX_PROMPT);
            } else assertTrue(r.refs().isEmpty());
            if (!measured) return;
            chars += prompt.length();
            max = Math.max(prompt.length(), max);
            expected += sample.expected().size();
            returned += r.refs().size();
            missing += (int) sample.expected().stream().filter(ref -> !r.refs().contains(ref)).count();
            extra += (int) r.refs().stream().filter(ref -> !sample.expected().contains(ref)).count();
            ns.add(elapsed);
        }

        void report(String tag) {
            ns.sort(Comparator.naturalOrder());
            System.out.printf(Locale.ROOT, "T30_SELECTOR %s n=%d expected=%d returned=%d missing=%d extra=%d "
                            + "avgChars=%.1f maxChars=%d p50us=%.2f p95us=%.2f%n", tag, ns.size(), expected, returned,
                    missing, extra, (double) chars / ns.size(), max, ns.get((ns.size()-1)/2) / 1000.0,
                    ns.get((int) Math.ceil(ns.size() * .95) - 1) / 1000.0);
        }
    }

    @Test void fixedAuthorizedCases() {
        Stats old = new Stats(), current = new Stats();
        for (int i = -5; i < 25; i++) {
            for (Sample q : DATA) {
                int base = AgentChatExecutionService.composePrompt("合成指引", "", "", q.question()).length();
                old.record(this::baseline, q, i >= 0, false);
                current.record(() -> current(q, base), q, i >= 0, true);
            }
        }
        old.report("baseline");
        current.report("current");
        assertEquals(225, old.missing);
        assertEquals(225, current.returned);
        assertEquals(0, current.missing + current.extra);
    }
}
